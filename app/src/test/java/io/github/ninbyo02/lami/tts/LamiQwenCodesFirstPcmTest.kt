package io.github.ninbyo02.lami.tts

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LamiQwenCodesFirstPcmTest {
    private val config = QwenCodesFirstPcmConfig()

    @Test fun fastDecodeStartsAfterTwoFullObservationsAndPreservesEveryPcmBit() = runBlocking {
        val result = capture(totalFrames = 64, decodeMillis = { 100L })
        assertEquals(16, result.report.firstEmitAfterDecodedFrames)
        assertEquals(2, result.report.observedFullBatchesAtRelease)
        assertTrue(result.firstEmitNs < result.finishedNs)
        assertEquals(1, result.resets)
        assertEquals(64, result.report.totalFrames)
        assertPcmIdentity(result, 64)
    }

    @Test fun consistentlySlowDecodeBuildsEnoughLeadBeforeStartingPlayback() = runBlocking {
        val result = capture(totalFrames = 64, decodeMillis = { 1_000L })
        assertTrue(result.report.firstEmitAfterDecodedFrames > 16)
        assertTrue(result.report.firstEmitAfterDecodedFrames < 64)
        assertTrue(result.report.observedFullBatchesAtRelease > 2)
        assertPcmIdentity(result, 64)
        // capture independently checks every later arrival against audio already delivered.
    }

    @Test fun anObservedStallRemainsInTheEstimateAfterSubsequentFastBatches() = runBlocking {
        val fast = capture(totalFrames = 64, decodeMillis = { 80L })
        val stalled = capture(totalFrames = 64, decodeMillis = { if (it == 1) 1_600L else 80L })
        assertTrue(stalled.report.firstEmitAfterDecodedFrames > fast.report.firstEmitAfterDecodedFrames)
        assertEquals(1_600_000_000.0 / 8, stalled.report.worstNanosPerFrameAtRelease, 0.0)
        assertPcmIdentity(stalled, 64)
    }

    @Test fun disabledPartialPlaybackWaitsForTheFinalShortBatch() = runBlocking {
        val result = capture(totalFrames = 23, decodeMillis = { 100L }, allowPartial = false)
        assertEquals(23, result.report.firstEmitAfterDecodedFrames)
        assertEquals(result.finishedNs, result.firstEmitNs)
        assertEquals(2, result.report.observedFullBatchesAtRelease)
        assertPcmIdentity(result, 23)
    }

    @Test fun anUtteranceShorterThanOneFullBatchStillCompletes() = runBlocking {
        val result = capture(totalFrames = 7, decodeMillis = { 50L })
        assertEquals(7, result.report.firstEmitAfterDecodedFrames)
        assertEquals(0, result.report.observedFullBatchesAtRelease)
        assertEquals(result.finishedNs, result.firstEmitNs)
        assertPcmIdentity(result, 7)
    }

    @Test fun overflowIsRejectedBeforeResetDecodeOrPlayback() = runBlocking {
        var resets = 0
        var decodes = 0
        var emits = 0
        val failure = caught {
            streamQwenCodesFirstPcm(
                checkActive = {},
                generate = { send -> send(codes(0, 128)); send(codes(128, 1)) },
                resetDecoder = { resets++ },
                decodeBatch = { decodes++; FloatArray(0) },
                emit = { emits++ },
            )
        }
        assertTrue(failure is IllegalArgumentException)
        assertEquals(0, resets)
        assertEquals(0, decodes)
        assertEquals(0, emits)
    }

    @Test fun generationFailureDoesNotBeginDecodingAnIncompleteUtterance() = runBlocking {
        val expected = IllegalStateException("codec generation failed")
        var resets = 0
        var decodes = 0
        var emits = 0
        val failure = caught {
            streamQwenCodesFirstPcm(
                checkActive = {},
                generate = { send -> send(codes(0, 8)); throw expected },
                resetDecoder = { resets++ },
                decodeBatch = { decodes++; FloatArray(0) },
                emit = { emits++ },
            )
        }
        assertSame(expected, failure)
        assertEquals(0, resets)
        assertEquals(0, decodes)
        assertEquals(0, emits)
    }

    @Test fun cancellationAfterDecodePropagatesBeforeBufferedPcmIsEmitted() = runBlocking {
        val expected = CancellationException("cancelled after first decode")
        var decodes = 0
        var emits = 0
        val failure = caught {
            streamQwenCodesFirstPcm(
                checkActive = { if (decodes > 0) throw expected },
                generate = { send -> send(codes(0, 32)) },
                resetDecoder = {},
                decodeBatch = { decodes++; pcm(0, 8) },
                emit = { emits++ },
            )
        }
        assertSame(expected, failure)
        assertEquals(1, decodes)
        assertEquals(0, emits)
    }

    @Test fun sinkFailureAfterFirstDeliveredBufferDoesNotRetryOrDecodeFurther() = runBlocking {
        val expected = IllegalStateException("sink rejected the second buffer")
        var now = 0L
        var decodes = 0
        var emits = 0
        val delivered = mutableListOf<FloatArray>()
        val failure = caught {
            streamQwenCodesFirstPcm(
                checkActive = {},
                generate = { send -> send(codes(0, 32)) },
                resetDecoder = {},
                decodeBatch = {
                    val output = pcm(decodes * 8, 8)
                    decodes++
                    now += 100_000_000L
                    output
                },
                emit = { samples ->
                    emits++
                    if (emits == 2) throw expected
                    delivered += samples.copyOf()
                },
                nowNanos = { now },
            )
        }
        assertSame(expected, failure)
        assertEquals(2, decodes)
        assertEquals(2, emits)
        assertEquals(1, delivered.size)
        assertTrue(pcm(0, 8).map(Float::toRawBits) == delivered.single().map(Float::toRawBits))
    }

    @Test fun decoderFailureAfterPlaybackBeginsDoesNotReplayDeliveredPcm() = runBlocking {
        val expected = IllegalStateException("third decoder batch failed")
        var now = 0L
        var decodes = 0
        var emits = 0
        val failure = caught {
            streamQwenCodesFirstPcm(
                checkActive = {},
                generate = { send -> send(codes(0, 32)) },
                resetDecoder = {},
                decodeBatch = {
                    decodes++
                    if (decodes == 3) throw expected
                    now += 100_000_000L
                    pcm((decodes - 1) * 8, 8)
                },
                emit = { emits++ },
                nowNanos = { now },
            )
        }
        assertSame(expected, failure)
        assertEquals(3, decodes)
        assertEquals(2, emits)
    }

    @Test fun incorrectDecoderPcmLengthFailsBeforeAnyEmission() = runBlocking {
        var emits = 0
        val failure = caught {
            streamQwenCodesFirstPcm(
                checkActive = {},
                generate = { send -> send(codes(0, 8)) },
                resetDecoder = {},
                decodeBatch = { FloatArray(8 * config.samplesPerFrame - 1) },
                emit = { emits++ },
            )
        }
        assertTrue(failure is IllegalArgumentException)
        assertEquals(0, emits)
    }

    @Test fun entirelySilentOrNonFinitePcmNeverReachesTheSink() = runBlocking {
        for (value in listOf(0f, Float.NaN)) {
            var emits = 0
            var decodes = 0
            val failure = caught {
                streamQwenCodesFirstPcm(
                    checkActive = {},
                    generate = { send -> send(codes(0, 16)) },
                    resetDecoder = {},
                    decodeBatch = {
                        decodes++
                        FloatArray(8 * config.samplesPerFrame) { value }
                    },
                    emit = { emits++ },
                )
            }
            assertNotNull("Invalid PCM must fail instead of silently completing", failure)
            assertEquals(0, emits)
            assertEquals(if (value.isFinite()) 2 else 1, decodes)
        }
    }

    private data class Capture(
        val report: QwenCodesFirstPcmReport,
        val samples: List<FloatArray>,
        val resets: Int,
        val firstEmitNs: Long,
        val finishedNs: Long,
    )

    private suspend fun capture(
        totalFrames: Int,
        decodeMillis: (Int) -> Long,
        allowPartial: Boolean = true,
    ): Capture {
        var now = 0L
        var generated = false
        var resets = 0
        var decoded = 0
        var decodeIndex = 0
        var firstEmit: Long? = null
        var deliveredSamples = 0
        val output = mutableListOf<FloatArray>()
        val report = streamQwenCodesFirstPcm(
            config = config,
            checkActive = {},
            generate = { send ->
                var offset = 0
                val sizes = intArrayOf(3, 13, 5, 11)
                var index = 0
                while (offset < totalFrames) {
                    val count = minOf(sizes[index++ % sizes.size], totalFrames - offset)
                    val batch = codes(offset, count)
                    send(batch)
                    // Simulate a producer that reuses its buffer after the callback returns.
                    batch.fill(-1)
                    offset += count
                }
                generated = true
            },
            resetDecoder = { assertTrue("Generation must finish before reset", generated); resets++ },
            decodeBatch = { batch ->
                assertTrue("Generation must finish before waveform work", generated)
                val count = batch.size / config.codeGroups
                assertEquals(minOf(8, totalFrames - decoded), count)
                assertArrayEquals("Codebook-major frames were reordered", codes(decoded, count), batch)
                now += decodeMillis(decodeIndex++) * 1_000_000L
                pcm(decoded, count).also { decoded += count }
            },
            emit = { samples ->
                val start = firstEmit
                if (start == null) firstEmit = now
                else assertTrue("PCM arrived after prior playback would have drained",
                    now - start <= deliveredSamples.toLong() * 1_000_000_000L / config.sampleRate)
                output += samples.copyOf()
                deliveredSamples += samples.size
            },
            allowPartialPlayback = allowPartial,
            nowNanos = { now },
        )
        return Capture(report, output, resets, requireNotNull(firstEmit), now)
    }

    private fun codes(startFrame: Int, frames: Int): LongArray =
        LongArray(frames * config.codeGroups) { index ->
            (index / frames * config.maxFrames + startFrame + index % frames).toLong()
        }

    private fun pcm(startFrame: Int, frames: Int): FloatArray =
        FloatArray(frames * config.samplesPerFrame) { local ->
            val index = startFrame * config.samplesPerFrame + local
            if (index % 257 == 0) Float.fromBits(Int.MIN_VALUE)
            else ((index % 1024) - 512) / 1024f
        }

    private fun assertPcmIdentity(result: Capture, frames: Int) {
        val expected = pcm(0, frames)
        assertEquals(expected.size, result.report.emittedSamples)
        var offset = 0
        for (chunk in result.samples) for (sample in chunk) {
            assertEquals("PCM differs at sample $offset", expected[offset++].toRawBits(), sample.toRawBits())
        }
        assertEquals(expected.size, offset)
    }

    private suspend fun caught(work: suspend () -> Unit): Throwable? = try {
        work()
        null
    } catch (failure: Throwable) {
        failure
    }
}
