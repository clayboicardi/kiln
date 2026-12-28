// The device side of WasapiOutputLine, without a device. Tests set [padding] to say how full the
// buffer is: nothing plays it out on its own.

package com.clayworks.kiln.audio.playback.output

import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** After close() every method throws, like a port whose device was invalidated. */
internal class FakeRenderPort(
    override val bufferFrames: Int = 1_000,
    override val clientRateHz: Int = 44_100,
    override val mix: MixFormat = MixFormat(48_000, 32, isFloat = true),
    private val frameBytes: Int = 4,
) : RenderPort {
    @Volatile var padding = 0
    @Volatile var closed = false
    @Volatile var failReset = false
    @Volatile var failStop = false
    val calls = CopyOnWriteArrayList<String>()
    val framesWritten = AtomicInteger()
    private val audio = ByteArrayOutputStream()

    /** Everything written so far, in order. */
    val written: ByteArray get() = synchronized(audio) { audio.toByteArray() }

    private fun live() = check(!closed) { "port closed" }
    override fun paddingFrames(): Int { live(); return padding }
    override fun writeFrames(src: ByteArray, off: Int, frames: Int) {
        live()
        synchronized(audio) { audio.write(src, off, frames * frameBytes) }
        padding += frames
        framesWritten.addAndGet(frames)
    }
    override fun start() { live(); calls += "start" }
    override fun stop() { live(); if (failStop) error("stop failed"); calls += "stop" }
    override fun reset() { live(); if (failReset) error("reset failed"); calls += "reset"; padding = 0 }
    override fun setVolume(level: Float) { live(); calls += "volume:$level" }
    override fun close() { calls += "close"; closed = true }
}
