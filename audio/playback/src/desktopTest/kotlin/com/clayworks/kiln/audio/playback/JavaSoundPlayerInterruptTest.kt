// Commands that arrive while the actor is blocked in a write (#37). Unlike JavaSoundPlayerActorTest,
// these run on real single threads with the real WasapiOutputLine over a fake port, because what's
// under test is what happens to a frame that is half written when the write is interrupted.

package com.clayworks.kiln.audio.playback

import arrow.core.Either
import com.clayworks.kiln.audio.dsp.AudioFrame
import com.clayworks.kiln.audio.dsp.DecodedAudioFormat
import com.clayworks.kiln.audio.dsp.SampleFormat
import com.clayworks.kiln.audio.dsp.replaygain.ReplayGainProcessor
import com.clayworks.kiln.audio.playback.output.FakeRenderPort
import com.clayworks.kiln.audio.playback.output.PcmOutputLine
import com.clayworks.kiln.audio.playback.output.WasapiOutputLine
import com.clayworks.kiln.library.source.ItemId
import com.clayworks.kiln.library.source.MediaItem
import com.clayworks.kiln.library.source.SourceId
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

class JavaSoundPlayerInterruptTest {

    private val fmt = DecodedAudioFormat(44_100, 16, 2, SampleFormat.PCM_S16_LE) // 4-byte frames
    private val audio = Executors.newSingleThreadExecutor { Thread(it, "test-audio").apply { isDaemon = true } }.asCoroutineDispatcher()
    private val decode = Executors.newSingleThreadExecutor { Thread(it, "test-decode").apply { isDaemon = true } }.asCoroutineDispatcher()

    /** Room for 100 frames, and each decoded frame holds 400: every write blocks a quarter of the way in. */
    private val port = FakeRenderPort(bufferFrames = 100)
    private val stream = FakeDecodedStream(fmt)

    @AfterTest fun tearDown() {
        port.padding = 0
        audio.close(); decode.close()
    }

    private fun item(id: String) = MediaItem(
        itemId = ItemId(id), sourceId = SourceId("test"), kind = MediaItem.Kind.Track,
        title = "Track $id", subtitle = null, durationMs = null, artUri = null, metadata = emptyMap(),
    )

    private fun player(line: PcmOutputLine = WasapiOutputLine(port, fmt)) = JavaSoundPlayerImpl(
        audioDispatcher = audio,
        decodeDispatcher = decode,
        decoder = FakeDecoder(mapOf("a" to stream)),
        source = ResolvingSource(setOf("a")),
        settings = StubSettings(),
        rgProcessor = ReplayGainProcessor(),
        lineFactory = { line },
    )

    /** Frame [n]: 1600 bytes that no other frame or offset repeats closely. */
    private fun frame(n: Int) = AudioFrame(
        bytes = ByteArray(1_600) { ((it * 7 + n * 31) % 251).toByte() }, byteCount = 1_600, sampleCount = 400, timestampMs = n * 9L,
    )

    private suspend fun until(what: String, condition: () -> Boolean) =
        checkNotNull(withTimeoutOrNull(5_000) { while (!condition()) delay(1); true }) { "timed out waiting until $what" }

    /** Play the buffer out as fast as it fills. */
    private suspend fun playOut(frames: Int) = until("$frames frames are written (got ${port.framesWritten.get()})") {
        port.padding = 0
        port.framesWritten.get() >= frames
    }

    private suspend fun JavaSoundPlayerImpl.startAndBlockInFirstFrame(frames: Int = 3) {
        loadQueue(listOf(item("a")), startIndex = 0, autoPlay = true)
        withTimeout(5_000) { state.first { it == PlayerState.Ready(isPlaying = true) } }
        repeat(frames) { stream.emit(frame(it)) }
        until("the first write fills the buffer") { port.framesWritten.get() == 100 }
    }

    private fun assertNothingLost() =
        assertContentEquals(frame(0).bytes + frame(1).bytes + frame(2).bytes, port.written, "every sample, once, in order")

    @Test
    fun `pause and play lose no audio`() = runBlocking {
        val player = player()
        player.startAndBlockInFirstFrame()
        player.pause()
        withTimeout(5_000) { player.state.first { it == PlayerState.Ready(isPlaying = false) } }
        player.play()
        withTimeout(5_000) { player.state.first { it == PlayerState.Ready(isPlaying = true) } }
        playOut(1_200)
        assertNothingLost()
    }

    @Test
    fun `Next on the last song and Previous on the first lose no audio`() = runBlocking {
        val player = player()
        player.startAndBlockInFirstFrame()
        player.skipToNext()
        player.skipToPrevious()
        playOut(1_200)
        assertNothingLost()
        assertEquals(PlayerState.Ready(isPlaying = true), player.state.value)
    }

    @Test
    fun `an interrupt that lands after its command was handled loses no audio`() = runBlocking {
        val line = WasapiOutputLine(port, fmt)
        val player = player(line)
        player.startAndBlockInFirstFrame()
        line.interrupt() // no command waiting: it was handled already
        playOut(1_200)
        assertNothingLost()
    }

    @Test
    fun `the command is waiting by the time the write is interrupted`() = runBlocking {
        // Interrupting first wakes the audio thread with nothing to do, so it carries on playing.
        lateinit var player: JavaSoundPlayerImpl
        var handledDuringInterrupt = false
        val real = WasapiOutputLine(port, fmt)
        val line = object : PcmOutputLine by real {
            override fun interrupt() {
                real.interrupt()
                val deadline = System.nanoTime() + 2_000_000_000L
                while (player.state.value != PlayerState.Ready(isPlaying = false) && System.nanoTime() < deadline) Thread.onSpinWait()
                handledDuringInterrupt = player.state.value == PlayerState.Ready(isPlaying = false)
            }
        }
        player = player(line)
        player.startAndBlockInFirstFrame()
        player.pause()
        assertTrue(handledDuringInterrupt, "pause must be queued before the audio thread is woken")
    }

    @Test
    fun `a command that arrives as the line is re-armed is not left waiting`() = runBlocking {
        // start() clears the interrupt. If that interrupt was Stop's, only a second look at the queue
        // finds it before the next write blocks. The port stays full here, so that write would never end.
        val real = WasapiOutputLine(port, fmt)
        var onRearm: (() -> Unit)? = null
        val line = object : PcmOutputLine by real {
            override fun start() {
                onRearm?.let { onRearm = null; it() }
                real.start()
            }
        }
        val player = player(line)
        player.startAndBlockInFirstFrame()
        onRearm = { runBlocking { player.stop() } }
        real.interrupt() // cuts the write short, so the actor re-arms for the rest
        withTimeout(2_000) { player.state.first { it == PlayerState.Idle } }
        assertEquals(1, port.calls.count { it == "close" })
    }

    /** Plays its buffer in real time and holds it while stopped, as Java Sound does. Takes no writes. */
    private class PlayingOutLine(queuedMs: Long, private val real: PcmOutputLine) : PcmOutputLine by real {
        private var queued = queuedMs * 1_000_000
        private var startedAt: Long? = null
        @Volatile var lostNanos: Long? = null
            private set
        var beforeInterrupt: () -> Unit = {}

        override val bufferNanos = 100_000_000L
        override val isRunning: Boolean @Synchronized get() = startedAt != null
        @Synchronized override fun queuedNanos() = (queued - (startedAt?.let { System.nanoTime() - it } ?: 0L)).coerceAtLeast(0L)
        @Synchronized override fun start() { if (startedAt == null) startedAt = System.nanoTime() }
        @Synchronized override fun stop() { queued = queuedNanos(); startedAt = null }
        override fun interrupt() { beforeInterrupt(); stop() }
        override fun close() { if (lostNanos == null) lostNanos = queuedNanos() }
    }

    @Test
    fun `an interrupt that lands late in a song's ending doesn't cut it off`() = runBlocking {
        // Next on the last song changes nothing, so the actor re-arms the line and plays on. If the
        // interrupt that came with it lands after that, the line is stopped with the ending still in it.
        val line = PlayingOutLine(queuedMs = 90, WasapiOutputLine(port, fmt))
        val player = player(line)
        player.loadQueue(listOf(item("a")), startIndex = 0, autoPlay = true)
        withTimeout(5_000) { player.state.first { it == PlayerState.Ready(isPlaying = true) } }
        stream.signalEof()
        line.beforeInterrupt = { runBlocking { player.awaitDrained() } }
        player.skipToNext()
        withTimeout(5_000) { player.state.first { it == PlayerState.Idle } }
        assertEquals(0L, line.lostNanos, "ns of the ending never played")
    }

    @Test
    fun `a seek drops what was left of the old frame`() = runBlocking {
        val player = player()
        player.startAndBlockInFirstFrame(frames = 1)
        player.pause()
        withTimeout(5_000) { player.state.first { it == PlayerState.Ready(isPlaying = false) } }
        player.seekTo(60_000)
        withTimeout(5_000) { player.awaitDrained() }
        player.play()
        stream.emit(frame(9))
        playOut(500)
        assertContentEquals(frame(0).bytes.copyOf(400) + frame(9).bytes, port.written)
    }

    @Test
    fun `an output that stops taking audio is an error, not an endless loop`() = runBlocking {
        val line = FakeOutputLine().apply { acceptsAudio = false }
        val player = player(line)
        player.loadQueue(listOf(item("a")), startIndex = 0, autoPlay = true)
        withTimeout(5_000) { player.state.first { it == PlayerState.Ready(isPlaying = true) } }
        stream.emit(frame(0))
        withTimeout(5_000) { player.state.first { it is PlayerState.Error } }
        assertTrue((player.state.value as PlayerState.Error).cause is PlayerError.DeviceUnavailable)
    }
}
