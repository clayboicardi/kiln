// JavaSoundOutputLine: the Java Sound fallback line. Durations come from the line's own frame
// size and rate, and interrupt() keeps what's buffered.

package com.clayworks.kiln.audio.playback.output

import com.clayworks.kiln.audio.dsp.DecodedAudioFormat
import com.clayworks.kiln.audio.dsp.SampleFormat
import com.clayworks.kiln.audio.playback.OutputEngine
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.Control
import javax.sound.sampled.FloatControl
import javax.sound.sampled.Line
import javax.sound.sampled.LineListener
import javax.sound.sampled.SourceDataLine
import kotlin.test.Test
import kotlin.test.assertEquals

class JavaSoundOutputLineTest {

    private val fmt = DecodedAudioFormat(44_100, 16, 2, SampleFormat.PCM_S16_LE)

    @Test
    fun `open sizes the line buffer to 100 ms of the source format`() {
        val sdl = FakeSourceDataLine()
        JavaSoundOutputLine.open(fmt) { sdl }
        assertEquals(17_640, sdl.openedBufferSize) // 44100 * 2 ch * 2 B / 10
    }

    @Test
    fun `bufferNanos and queuedNanos are durations in the line's own frames`() {
        val sdl = FakeSourceDataLine(bufferSize = 17_640, available = 8_820)
        val line = JavaSoundOutputLine(sdl, fmt)
        assertEquals(100_000_000L, line.bufferNanos)
        assertEquals(50_000_000L, line.queuedNanos()) // 8820 queued bytes = 2205 frames = 50 ms
    }

    @Test
    fun `interrupt stops the line and keeps its buffered audio`() {
        // Next on the last song interrupts too, and that song plays on (codex, PR #42).
        val sdl = FakeSourceDataLine()
        JavaSoundOutputLine(sdl, fmt).interrupt()
        assertEquals(listOf("stop"), sdl.calls)
    }

    @Test
    fun `isRunning follows start, stop and interrupt`() {
        // Java Sound's own flag says no after a start() until the next write (here: always).
        val line = JavaSoundOutputLine(FakeSourceDataLine(), fmt)
        val seen = mutableListOf(line.isRunning)
        line.start(); seen += line.isRunning
        line.interrupt(); seen += line.isRunning
        line.start(); seen += line.isRunning
        line.stop(); seen += line.isRunning
        assertEquals(listOf(false, true, false, true, false), seen)
    }

    @Test
    fun `setVolume without a gain control is a no-op`() {
        JavaSoundOutputLine(FakeSourceDataLine(), fmt).setVolume(0.5f) // must not throw
    }

    @Test
    fun `setVolume turns 0-1 into decibels within the control's range`() {
        val gain = FakeGain(minimum = -80f, maximum = 6f)
        val line = JavaSoundOutputLine(FakeSourceDataLine(gain = gain), fmt)
        for ((linear, db) in listOf(1f to 0f, 0.5f to -6.02f, 0.1f to -20f, 0f to -80f, 0.00001f to -80f)) {
            line.setVolume(linear)
            assertEquals(db, gain.value, 0.01f, "$linear")
        }
    }

    @Test
    fun `the fallback route reports an unknown device rate`() {
        // Java Sound can't observe the Windows mix rate, so it must not claim one (or "not resampled").
        val route = JavaSoundOutputLine(FakeSourceDataLine(), fmt).route()
        assertEquals(OutputEngine.JavaSoundFallback, route.engine)
        assertEquals(null, route.deviceRateHz)
        assertEquals(false, route.resampled)
        assertEquals("16-bit PCM", route.deviceFormat)
    }

    @Test
    fun `a format Java Sound can't open becomes FormatRejected`() {
        val e = kotlin.runCatching {
            JavaSoundOutputLine.open(DecodedAudioFormat(44_100, 24, 2, SampleFormat.PCM_S24_LE)) {
                throw IllegalArgumentException("No line matching interface SourceDataLine supporting format PCM_SIGNED 44100.0 Hz, 24 bit")
            }
        }.exceptionOrNull()
        kotlin.test.assertIs<OutputLineException.FormatRejected>(e)
    }

    @Test
    fun `an unavailable line becomes DeviceProblem`() {
        val e = kotlin.runCatching {
            JavaSoundOutputLine.open(fmt) { throw javax.sound.sampled.LineUnavailableException("in use") }
        }.exceptionOrNull()
        kotlin.test.assertIs<OutputLineException.DeviceProblem>(e)
    }

    private class FakeGain(minimum: Float, maximum: Float) :
        FloatControl(Type.MASTER_GAIN, minimum, maximum, 0.01f, -1, 0f, "dB")

    /** No-hardware SourceDataLine. Records calls. Without a [gain] control, setVolume short-circuits. */
    private class FakeSourceDataLine(
        private val bufferSize: Int = 4096,
        private val available: Int = 0,
        private val gain: FloatControl? = null,
    ) : SourceDataLine {
        val calls = mutableListOf<String>()
        var openedBufferSize: Int = -1
        override fun open(format: AudioFormat, bufferSize: Int) { openedBufferSize = bufferSize }
        override fun open(format: AudioFormat) = Unit
        override fun write(b: ByteArray, off: Int, len: Int): Int = len
        override fun open() = Unit
        override fun drain() = Unit
        override fun flush() { calls += "flush" }
        override fun start() { calls += "start" }
        override fun stop() { calls += "stop" }
        override fun available(): Int = available
        override fun isRunning(): Boolean = false
        override fun isActive(): Boolean = false
        override fun getFormat(): AudioFormat = AudioFormat(44_100f, 16, 2, true, false)
        override fun getBufferSize(): Int = bufferSize
        override fun getFramePosition(): Int = 0
        override fun getLongFramePosition(): Long = 0L
        override fun getMicrosecondPosition(): Long = 0L
        override fun getLevel(): Float = -1.0f
        override fun close() { calls += "close" }
        override fun isOpen(): Boolean = true
        override fun getLineInfo(): Line.Info = Line.Info(SourceDataLine::class.java)
        override fun getControls(): Array<Control> = arrayOf()
        override fun isControlSupported(control: Control.Type): Boolean = gain != null && control == gain.type
        override fun getControl(control: Control.Type): Control =
            gain?.takeIf { it.type == control } ?: throw IllegalArgumentException("no $control")
        override fun addLineListener(listener: LineListener) = Unit
        override fun removeLineListener(listener: LineListener) = Unit
    }
}
