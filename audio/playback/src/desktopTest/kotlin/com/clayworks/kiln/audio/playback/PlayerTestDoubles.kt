// Test doubles for the JavaSoundPlayerImpl actor (#28). A controllable DecodedStream/Decoder
// (feed frames, signal EOF, signal decode error) + a no-hardware PcmOutputLine, so the
// behavioural tests in JavaSoundPlayerActorTest exercise switch/skip/pause/EOF/error/release
// without an audio device.

package com.clayworks.kiln.audio.playback

import arrow.core.Either
import com.clayworks.kiln.audio.dsp.AudioFrame
import com.clayworks.kiln.audio.dsp.DecodedAudioFormat
import com.clayworks.kiln.audio.dsp.SampleFormat
import com.clayworks.kiln.audio.playback.output.PcmOutputLine
import com.clayworks.kiln.library.settings.ReplayGainMode
import com.clayworks.kiln.library.settings.SettingsRepository
import com.clayworks.kiln.library.settings.ThemeMode
import com.clayworks.kiln.library.source.AudioCodec
import com.clayworks.kiln.library.source.BrowseScope
import com.clayworks.kiln.library.source.ItemId
import com.clayworks.kiln.library.source.LocalSourceCapabilities
import com.clayworks.kiln.library.source.MediaItem
import com.clayworks.kiln.library.source.MusicSource
import com.clayworks.kiln.library.source.Playable
import com.clayworks.kiln.library.source.SearchResult
import com.clayworks.kiln.library.source.SourceCapabilities
import com.clayworks.kiln.library.source.SourceError
import com.clayworks.kiln.library.source.SourceId
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * A controllable [DecodedStream]. The test feeds frames via [emit], ends the stream
 * normally via [signalEof], or fails it via [signalError]. [closed] records that the
 * actor tore the stream down (so tests can assert old-stream teardown on switch/skip).
 * [frames] is re-collectable, like the real cold decode flow: the actor re-collects it after
 * a seek (a one-shot consumeAsFlow would throw there and kill the actor).
 * [formatFailure], when set, is thrown by the [format] getter, the way JvmFlacDecodedStream's
 * getter throws for a bit depth it can't pack (e.g. 20-bit FLAC).
 */
internal class FakeDecodedStream(
    private val streamFormat: DecodedAudioFormat = DecodedAudioFormat(44_100, 16, 2, SampleFormat.PCM_S16_LE),
    private val channel: Channel<AudioFrame> = Channel(Channel.UNLIMITED),
    private val formatFailure: Exception? = null,
) : DecodedStream {
    override val format: DecodedAudioFormat
        get() {
            formatFailure?.let { throw it }
            return streamFormat
        }
    @Volatile var closed: Boolean = false
        private set
    override val frames: Flow<AudioFrame> = channel.receiveAsFlow()
    override val positionMs: Long = 0L
    override val durationMs: Long = 0L
    /** Every seekTo() target, in order. */
    val seeks = java.util.concurrent.CopyOnWriteArrayList<Long>()
    override suspend fun seekTo(positionMs: Long) { seeks += positionMs }
    override fun close() {
        closed = true
        channel.close()
    }

    fun emit(frame: AudioFrame) { channel.trySend(frame) }
    fun signalEof() { channel.close() }
    fun signalError(cause: Throwable) { channel.close(cause) }
}

/** Resolves each [Playable] (by itemId) to a pre-built [FakeDecodedStream]. */
internal class FakeDecoder(private val streams: Map<String, FakeDecodedStream>) : Decoder {
    @Volatile var openCount: Int = 0
        private set

    override fun supports(codec: AudioCodec): Boolean = true

    override suspend fun open(playable: Playable): Either<DecoderError, DecodedStream> {
        openCount++
        val s = streams[playable.itemId.value]
            ?: return Either.Left(DecoderError.Internal("no fake stream for ${playable.itemId.value}"))
        // A torn-down stream can't be replayed (its frame channel is consumed). Model that as an
        // unreadable file, so RepeatMode.One / RepeatMode.All replays exercise the skip path.
        if (s.closed) return Either.Left(DecoderError.IoError(IllegalStateException("stream ${playable.itemId.value} already consumed")))
        return Either.Right(s)
    }
}

/** Hands out a fresh [FakeDecodedStream] per open, like the real decoder, so a song can be opened again. */
internal class FreshStreamDecoder : Decoder {
    val opened = java.util.concurrent.CopyOnWriteArrayList<Pair<String, FakeDecodedStream>>()

    override fun supports(codec: AudioCodec): Boolean = true

    override suspend fun open(playable: Playable): Either<DecoderError, DecodedStream> =
        Either.Right(FakeDecodedStream().also { opened += playable.itemId.value to it })
}

/**
 * No-hardware [PcmOutputLine]. Records writes, start/stop, interrupts, volume, and closes.
 * [queued] and [bufferNanos] drive the actor's EOF-tail park. [writeFailure], when set, is
 * thrown from write() (a device dying mid-stream). [startFailure], [queuedFailure],
 * [volumeFailure], and [flushFailure] likewise make start(), queuedNanos(), setVolume(), and
 * flush() throw (WASAPI's Start / GetCurrentPadding / SetAllVolumes / Stop+Reset on an
 * invalidated device).
 *
 * Writes follow WasapiOutputLine: after interrupt() they take nothing until start() or flush(), and
 * writing to a stopped line fails here (the real one would block). [acceptsAudio] = false is a dead
 * output that takes nothing and reports no error.
 */
internal class FakeOutputLine(
    override val sourceFormat: DecodedAudioFormat = DecodedAudioFormat(44_100, 16, 2, SampleFormat.PCM_S16_LE),
    override val bufferNanos: Long = 100_000_000L,
    @Volatile var queued: Long = 0L,
) : PcmOutputLine {
    @Volatile var running: Boolean = false
        private set
    @Volatile var closedCount: Int = 0
        private set
    @Volatile var interrupts: Int = 0
        private set
    @Volatile var lastVolume: Float? = null
        private set
    /** Every successful setVolume() call, in order (I1: pins when the actor touches the volume). */
    val volumeCalls = java.util.concurrent.CopyOnWriteArrayList<Float>()
    @Volatile var writeFailure: Exception? = null
    @Volatile var startFailure: Exception? = null
    @Volatile var queuedFailure: Exception? = null
    @Volatile var volumeFailure: Exception? = null
    @Volatile var flushFailure: Exception? = null
    @Volatile var acceptsAudio: Boolean = true
    @Volatile private var interrupted: Boolean = false
    val written = ArrayList<Byte>()

    override val isRunning: Boolean get() = running
    override fun start() {
        startFailure?.let { throw it }
        interrupted = false
        running = true
    }
    override fun stop() { running = false }
    override fun flush() {
        flushFailure?.let { throw it }
        interrupted = false
    }
    override fun write(bytes: ByteArray, off: Int, len: Int): Int {
        writeFailure?.let { throw it }
        check(running) { "wrote to a stopped line" }
        if (interrupted || !acceptsAudio) return 0
        for (i in off until off + len) written.add(bytes[i])
        return len
    }
    /** How often queuedNanos() was asked for: the actor reads it as the tail starts. */
    @Volatile var queuedReads: Int = 0
        private set
    override fun queuedNanos(): Long {
        queuedReads++
        queuedFailure?.let { throw it }
        return queued
    }
    override fun setVolume(linear: Float) {
        volumeFailure?.let { throw it }
        lastVolume = linear
        volumeCalls += linear
    }
    override fun route(): OutputRoute = OutputRoute(
        engine = OutputEngine.WasapiShared,
        deviceRateHz = 48_000,
        deviceFormat = "32-bit float mix",
        sourceRateHz = sourceFormat.sampleRateHz,
        sourceBitDepth = sourceFormat.bitDepth,
    )
    override fun interrupt(discard: Boolean) {
        interrupts++
        interrupted = true
    }
    override fun close() { closedCount++; running = false }
}

/** Default settings: ReplayGain off. */
internal class StubSettings : SettingsRepository {
    override val themeMode: Flow<ThemeMode> = flowOf(ThemeMode.System)
    override suspend fun setThemeMode(mode: ThemeMode) = Unit
    override val scanOnLaunch: Flow<Boolean> = flowOf(false)
    override suspend fun setScanOnLaunch(enabled: Boolean) = Unit
    override val autoScanOnFolderAdd: Flow<Boolean> = flowOf(true)
    override suspend fun setAutoScanOnFolderAdd(enabled: Boolean) = Unit
    override val scanFolders: Flow<List<String>> = flowOf(emptyList())
    override suspend fun setScanFolders(folders: List<String>) = Unit
    override val replayGainMode: Flow<ReplayGainMode> = flowOf(ReplayGainMode.Off)
    override suspend fun setReplayGainMode(mode: ReplayGainMode) = Unit
    override val replayGainPreAmpDb: Flow<Double> = flowOf(0.0)
    override suspend fun setReplayGainPreAmpDb(db: Double) = Unit
}

/** Resolves the given ids to 16-bit FLACs, and nothing else. */
internal class ResolvingSource(private val ids: Set<String>) : MusicSource {
    override val id = SourceId("test")
    override val displayName = "test"
    override val capabilities: SourceCapabilities = LocalSourceCapabilities
    override suspend fun search(query: String, limit: Int): Flow<SearchResult> = emptyFlow()
    override suspend fun browse(scope: BrowseScope): Flow<MediaItem> = emptyFlow()
    override suspend fun getPlayable(itemId: ItemId): Either<SourceError, Playable> =
        if (itemId.value in ids) {
            Either.Right(
                Playable(
                    itemId = itemId, sourceId = id, uri = "file:///${itemId.value}.flac",
                    codec = AudioCodec.FLAC, sampleRateHz = 44_100, bitDepth = 16, channels = 2,
                    bitrateKbps = null, durationMs = 0L, replayGain = null,
                ),
            )
        } else {
            Either.Left(SourceError.ItemNotFound(itemId))
        }
}
