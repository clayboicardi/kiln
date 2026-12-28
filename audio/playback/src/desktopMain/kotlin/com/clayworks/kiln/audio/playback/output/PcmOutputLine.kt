// PcmOutputLine: the only thing the desktop player actor writes audio into (#37). Kiln owns
// this contract instead of javax.sound's SourceDataLine, so the engine behind it can change
// (WASAPI shared now, Java Sound as the fallback, exclusive mode later) without touching the actor.
//
// Threading: every member except interrupt() is called ONLY from the actor thread. interrupt()
// is the #28 write-interrupt seam and may be called from any thread.
//
// Byte-rate math lives here, not in the actor. The actor writes source-format bytes and only
// ever sees durations, so a line whose device layout differs from the source (e.g. a 24-in-32
// repack) can't mis-time the EOF tail.

package com.clayworks.kiln.audio.playback.output

import com.clayworks.kiln.audio.dsp.DecodedAudioFormat
import com.clayworks.kiln.audio.playback.OutputRoute

internal interface PcmOutputLine : AutoCloseable {
    /** What the actor writes: decoded PCM, after the DSP chain. */
    val sourceFormat: DecodedAudioFormat

    /** Device-side buffer duration. The actor caps the EOF tail at twice this. */
    val bufferNanos: Long

    /**
     * Must not throw: pure data computed at open (no device calls). The actor reads it outside
     * its error guards.
     */
    val isRunning: Boolean

    fun start()

    /** Stop playback, KEEPING buffered audio (gapless pause/resume). Actor thread only. */
    fun stop()

    /**
     * Discard buffered audio. On success the line keeps its running/stopped state. A FAILED flush
     * may leave the line stopped (WASAPI stops the stream to reset it). Actor thread only.
     */
    fun flush()

    /**
     * Write whole frames of [sourceFormat] PCM; returns the bytes written. It MAY block while the
     * device buffer is full (engine-dependent), and it returns early, with the bytes written so
     * far, once interrupt() is called. An output that stays full for seconds without reporting an
     * error is a DeviceProblem.
     *
     * On a STOPPED line with a full buffer, WASAPI blocks (until interrupt() or that error) while
     * Java Sound returns at once, so callers must only write while running.
     */
    fun write(bytes: ByteArray, off: Int, len: Int): Int

    /** Duration of audio written but not yet played. */
    fun queuedNanos(): Long

    /** Kiln's own volume, 0.0..1.0; implementations clamp. A freshly opened line is at 1.0. */
    fun setVolume(linear: Float)

    /**
     * The negotiated output, for PlaybackDiagnostics.
     *
     * Must not throw: pure data computed at open (no device calls). The actor reads it outside
     * its error guards.
     */
    fun route(): OutputRoute

    /**
     * Cross-thread: make a blocked [write] return promptly. Writes may take nothing after it, until
     * start() or flush(). It KEEPS the buffered audio: the caller can't know whether its command
     * will change the song (Next on the last one doesn't), so dropping audio is the actor's call,
     * through flush() or close(). It can land after the actor has handled the command it came with,
     * so the actor writes the rest of a short write itself, calling start() first.
     */
    fun interrupt()

    /** Idempotent. */
    override fun close()
}

internal fun interface PcmOutputLineFactory {
    fun open(format: DecodedAudioFormat): PcmOutputLine
}

internal fun framesToNanos(frames: Long, sampleRateHz: Int): Long = frames * 1_000_000_000L / sampleRateHz
