// End-to-end smoke for JvmFlacDecoderImpl: construct a Playable from the
// bundled fixture, open(), collect all frames via the Flow, verify total
// bytes match expected. Exercises the public-facing Decoder/DecodedStream
// contract from commonMain (Either<DecoderError, DecodedStream>, format
// metadata, frames Flow, AutoCloseable close).

package com.clayworks.kiln.audio.playback

import arrow.core.Either
import com.clayworks.kiln.audio.dsp.SampleFormat
import com.clayworks.kiln.audio.playback.nativeio.LibFlacLoader
import com.clayworks.kiln.library.source.AudioCodec
import com.clayworks.kiln.library.source.ItemId
import com.clayworks.kiln.library.source.Playable
import com.clayworks.kiln.library.source.SourceId
import java.io.File
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

class JvmFlacDecoderImplTest {

    private fun fixturePlayable(name: String, sampleRate: Int, bitDepth: Int, channels: Int, durationMs: Long): Playable {
        val url = JvmFlacDecoderImplTest::class.java.getResource("/fixtures/$name")
            ?: error("Missing test fixture: /fixtures/$name")
        // URL.toURI() emits a properly-formed file: URI (RFC 8089). Avoid the
        // "file://$path" string concat that produces malformed URIs on Windows
        // (D:\... gets prefix-only, breaking java.net.URI parsing in the
        // consumer per Session 10 ultrareview U14 + Gemini G3).
        return Playable(
            itemId = ItemId("test-$name"),
            sourceId = SourceId("test"),
            uri = url.toURI().toString(),
            codec = AudioCodec.FLAC,
            sampleRateHz = sampleRate,
            bitDepth = bitDepth,
            channels = channels,
            bitrateKbps = null,
            durationMs = durationMs,
            replayGain = null,
        )
    }

    @Test
    fun `open 16-44 fixture, drain frames, total bytes match interleaved expected`() = runBlocking {
        val decoder = JvmFlacDecoderImpl(LibFlacLoader.load())
        val playable = fixturePlayable(
            name = "sine_440_stereo_16_44.flac",
            sampleRate = 44100,
            bitDepth = 16,
            channels = 2,
            durationMs = 500,
        )
        when (val result = decoder.open(playable)) {
            is Either.Left -> fail("open() returned Left: ${result.value}")
            is Either.Right -> result.value.use { stream ->
                // Format metadata reflects STREAMINFO.
                assertEquals(44100, stream.format.sampleRateHz)
                assertEquals(16, stream.format.bitDepth)
                assertEquals(2, stream.format.channels)
                assertEquals(SampleFormat.PCM_S16_LE, stream.format.sampleFormat)

                // STREAMINFO totalSamples drives durationMs (22050 / 44100 = 500 ms).
                assertEquals(500L, stream.durationMs, "durationMs computed from STREAMINFO")

                // Drain the frame flow and sum the byte total.
                val frames = stream.frames.toList()
                val totalBytes = frames.sumOf { it.byteCount.toLong() }
                val totalSamples = frames.sumOf { it.sampleCount.toLong() }
                assertEquals(22050L, totalSamples, "total sample frames")
                assertEquals(88200L, totalBytes, "interleaved bytes (22050 × 2ch × 2B)")
                assertTrue(frames.isNotEmpty(), "expected ≥1 frame")
                // First-frame timestamp is 0.
                assertEquals(0L, frames.first().timestampMs, "first frame begins at sample 0")
                // positionMs reflects the last frame's timestamp after drain.
                assertTrue(
                    stream.positionMs >= frames.last().timestampMs,
                    "positionMs (${stream.positionMs}) should be ≥ last frame timestampMs (${frames.last().timestampMs})",
                )
            }
        }
    }

    /** What is left to play: the first frame's time, and all the audio. */
    private suspend fun DecodedStream.rest(): Pair<Long, ByteArray> {
        val frames = frames.toList()
        return frames.first().timestampMs to frames.fold(ByteArray(0)) { all, f -> all + f.bytes.copyOf(f.byteCount) }
    }

    @Test
    fun `a seek plays from exactly the asked sample, to the end`() = runBlocking {
        // libFLAC hands over the rest of the target's block during the seek itself. Dropping it lost up
        // to a block (~100 ms), and everything when the target was in the last block.
        val playable = fixturePlayable("sine_440_stereo_16_44.flac", sampleRate = 44100, bitDepth = 16, channels = 2, durationMs = 500)
        when (val result = JvmFlacDecoderImpl(LibFlacLoader.load()).open(playable)) {
            is Either.Left -> fail("open() returned Left: ${result.value}")
            is Either.Right -> result.value.use { stream ->
                val whole = stream.rest().second
                // The first seek is from the end: a song paused in its last moment, then dragged back.
                for (ms in listOf(100L, 0L, 490L, 250L)) {
                    stream.seekTo(ms)
                    val (start, audio) = stream.rest()
                    assertEquals(ms, start, "first frame after a seek to $ms ms")
                    assertContentEquals(whole.copyOfRange((ms * 44_100 / 1_000).toInt() * 4, whole.size), audio, "audio after a seek to $ms ms")
                }
            }
        }
    }

    @Test
    fun `a seek to the very end finishes the song instead of failing`() = runBlocking {
        val playable = fixturePlayable("sine_440_stereo_16_44.flac", sampleRate = 44100, bitDepth = 16, channels = 2, durationMs = 500)
        when (val result = JvmFlacDecoderImpl(LibFlacLoader.load()).open(playable)) {
            is Either.Left -> fail("open() returned Left: ${result.value}")
            is Either.Right -> result.value.use { stream ->
                for (ms in listOf(500L, 60_000L)) {
                    stream.seekTo(ms)
                    assertEquals(4, stream.rest().second.size, "only the last sample is left")
                }
            }
        }
    }

    @Test
    fun `open 24-96 fixture, drain frames, 24-bit packing produces expected byte count`() = runBlocking {
        val decoder = JvmFlacDecoderImpl(LibFlacLoader.load())
        val playable = fixturePlayable(
            name = "sine_440_stereo_24_96.flac",
            sampleRate = 96000,
            bitDepth = 24,
            channels = 2,
            durationMs = 500,
        )
        when (val result = decoder.open(playable)) {
            is Either.Left -> fail("open() returned Left: ${result.value}")
            is Either.Right -> result.value.use { stream ->
                assertEquals(96000, stream.format.sampleRateHz)
                assertEquals(24, stream.format.bitDepth)
                assertEquals(SampleFormat.PCM_S24_LE, stream.format.sampleFormat)
                val totalBytes = stream.frames.toList().sumOf { it.byteCount.toLong() }
                assertEquals(288000L, totalBytes, "48000 × 2ch × 3B (24-bit packed)")
            }
        }
    }

    /**
     * Final review I2(a): a bit depth the PCM packer can't represent is rejected at open, not by a
     * later throw from the stream's format getter. The fixture is 20-bit (FLAC allows 4-32 bits;
     * DVD-A/HDCD rips use 20). It was encoded with flac 1.5.0 from a WAVE_FORMAT_EXTENSIBLE file
     * (24-bit container, wValidBitsPerSample = 20). `ffprobe -select_streams a:0` reports
     * bits_per_raw_sample=20.
     */
    @Test
    fun `open of a 20-bit FLAC returns CorruptStream`() = runBlocking {
        val decoder = JvmFlacDecoderImpl(LibFlacLoader.load())
        val playable = fixturePlayable("sine_440_stereo_20_44.flac", 44100, 20, 2, 500)
        val result = decoder.open(playable)
        if (result is Either.Right) {
            result.value.close()
            fail("a 20-bit FLAC must be rejected at open, got a stream")
        }
        val error = (result as Either.Left).value
        val corrupt = error as? DecoderError.CorruptStream ?: fail("expected CorruptStream; got $error")
        assertTrue("20" in corrupt.message, "the message names the bit depth: ${corrupt.message}")
    }

    @Test
    fun `open of non-FLAC codec returns UnsupportedCodec error`() = runBlocking {
        val decoder = JvmFlacDecoderImpl(LibFlacLoader.load())
        val playable = fixturePlayable("sine_440_stereo_16_44.flac", 44100, 16, 2, 500)
            .copy(codec = AudioCodec.MP3)
        val result = decoder.open(playable)
        assertTrue(result is Either.Left, "non-FLAC codec should return Left")
        assertTrue(
            result.value is DecoderError.UnsupportedCodec,
            "expected UnsupportedCodec; got ${result.value}",
        )
    }

    @Test
    fun `open of non-existent file returns IoError`() = runBlocking {
        val decoder = JvmFlacDecoderImpl(LibFlacLoader.load())
        val playable = Playable(
            itemId = ItemId("test-missing"),
            sourceId = SourceId("test"),
            // Properly-formed file URI for a non-existent path on Windows; the
            // consumer should parse OK but libFLAC's init_file should report
            // INIT_STATUS_ERROR_OPENING_FILE → DecoderError.IoError.
            uri = "file:///C:/nope/does-not-exist.flac",
            codec = AudioCodec.FLAC,
            sampleRateHz = 44100,
            bitDepth = 16,
            channels = 2,
            bitrateKbps = null,
            durationMs = 0,
            replayGain = null,
        )
        val result = decoder.open(playable)
        assertTrue(result is Either.Left, "non-existent file should return Left")
        assertTrue(
            result.value is DecoderError.IoError,
            "expected IoError; got ${result.value}",
        )
    }
}
