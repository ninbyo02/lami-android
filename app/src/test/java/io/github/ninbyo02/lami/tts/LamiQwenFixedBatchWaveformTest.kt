package io.github.ninbyo02.lami.tts

import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LamiQwenFixedBatchWaveformTest {
    @Test
    fun fullEightFrameBatchPreservesBookMajorCodesAndEveryPcmBit() {
        val source = codes(8)
        val before = source.copyOf()
        val expected = FloatArray(8 * 1920) {
            when (it % 5) {
                0 -> -0.0f
                1 -> Float.fromBits(1)
                2 -> -1f
                3 -> 1f
                else -> 0.125f
            }
        }
        var resets = 0
        var decodes = 0
        val decoder = LamiQwenFixedBatchWaveform(
            hardwareEvidence = "test-only",
            resetDecoder = { resets++ },
            decode = { received, final ->
                decodes++
                assertSame(source, received)
                assertArrayEquals(before, received)
                assertFalse(final)
                expected
            },
            finishDecoder = {},
            closeDecoder = {},
        )
        decoder.reset()
        val actual = decoder.append(source)
        assertSame(expected, actual)
        assertArrayEquals(expected.map { it.toRawBits() }.toIntArray(), actual.map { it.toRawBits() }.toIntArray())
        assertArrayEquals(before, source)
        assertEquals(1, resets)
        assertEquals(1, decodes)
        assertEquals(8, decoder.firstBatchFrames)
        assertEquals("fp32", decoder.precision)
        assertEquals("litert_gpu", decoder.backend)
    }

    @Test
    fun shortFinalBatchIsUntouchedAndCannotContinueUntilReset() {
        val received = mutableListOf<LongArray>()
        val finalFlags = mutableListOf<Boolean>()
        var finishes = 0
        var resets = 0
        val decoder = LamiQwenFixedBatchWaveform(
            hardwareEvidence = "test-only",
            resetDecoder = { resets++ },
            decode = { codes, final ->
                received += codes.copyOf()
                finalFlags += final
                FloatArray(codes.size / 16 * 1920)
            },
            finishDecoder = { finishes++ },
            closeDecoder = {},
        )
        val short = codes(3)
        decoder.reset()
        assertEquals(3 * 1920, decoder.append(short).size)
        assertArrayEquals(short, received.single())
        assertEquals(listOf(true), finalFlags)
        decoder.finish()
        assertEquals(0, finishes)
        assertThrows(IllegalStateException::class.java) { decoder.append(codes(8)) }
        assertEquals(1, received.size)

        decoder.reset()
        decoder.append(codes(8))
        assertEquals(listOf(true, false), finalFlags)
        assertEquals(2, resets)
    }

    @Test
    fun exactly128FramesAreAcceptedAndLaterOrMalformedBatchesNeverReachDecode() {
        val finalFlags = mutableListOf<Boolean>()
        val decoder = LamiQwenFixedBatchWaveform(
            hardwareEvidence = "test-only",
            resetDecoder = {},
            decode = { codes, final ->
                finalFlags += final
                FloatArray(codes.size / 16 * 1920)
            },
            finishDecoder = {},
            closeDecoder = {},
        )
        decoder.reset()
        repeat(16) { assertEquals(8 * 1920, decoder.append(codes(8)).size) }
        assertEquals(List(15) { false } + true, finalFlags)
        assertThrows(IllegalStateException::class.java) { decoder.append(codes(1)) }
        assertEquals(16, finalFlags.size)

        decoder.reset()
        for (bad in listOf(longArrayOf(), LongArray(17), codes(9), LongArray(16) { -1 }, LongArray(16) { 2048 })) {
            assertThrows(IllegalArgumentException::class.java) { decoder.append(bad) }
        }
        assertEquals(16, finalFlags.size)
        decoder.append(codes(8))
        assertEquals(17, finalFlags.size)
        assertFalse(finalFlags.last())
    }

    @Test
    fun decoderOrPcmValidationFailureNeverRetriesUntilExplicitReset() {
        for (mode in listOf("throw", "length", "nonfinite", "range")) {
            val expected = IOException("decode failed")
            var bad = true
            var decodes = 0
            var finishes = 0
            val decoder = LamiQwenFixedBatchWaveform(
                hardwareEvidence = "test-only",
                resetDecoder = {},
                decode = { _, _ ->
                    decodes++
                    if (!bad) FloatArray(8 * 1920)
                    else when (mode) {
                        "throw" -> throw expected
                        "length" -> FloatArray(7 * 1920)
                        "nonfinite" -> FloatArray(8 * 1920).also { it[0] = Float.NaN }
                        else -> FloatArray(8 * 1920).also { it[0] = 1.01f }
                    }
                },
                finishDecoder = { finishes++ },
                closeDecoder = {},
            )
            decoder.reset()
            val failure = runCatching { decoder.append(codes(8)) }.exceptionOrNull()
            if (mode == "throw") assertSame(expected, failure)
            else assertTrue(failure is IllegalArgumentException)
            assertThrows(IllegalStateException::class.java) { decoder.append(codes(8)) }
            assertThrows(IllegalStateException::class.java) { decoder.finish() }
            assertEquals(1, decodes)
            assertEquals(0, finishes)

            bad = false
            decoder.reset()
            assertEquals(8 * 1920, decoder.append(codes(8)).size)
            assertEquals(2, decodes)
        }
    }

    @Test
    fun closeIsIdempotentEvenWhenTheNativeCloseFailsAndBlocksAllFurtherWork() {
        val expected = IOException("close failed")
        var closes = 0
        var otherCallbacks = 0
        val decoder = LamiQwenFixedBatchWaveform(
            hardwareEvidence = "test-only",
            resetDecoder = { otherCallbacks++ },
            decode = { _, _ -> otherCallbacks++; FloatArray(8 * 1920) },
            finishDecoder = { otherCallbacks++ },
            closeDecoder = { closes++; throw expected },
        )
        assertSame(expected, runCatching { decoder.close() }.exceptionOrNull())
        decoder.close()
        assertThrows(IllegalStateException::class.java) { decoder.reset() }
        assertThrows(IllegalStateException::class.java) { decoder.append(codes(8)) }
        assertThrows(IllegalStateException::class.java) { decoder.finish() }
        assertEquals(1, closes)
        assertEquals(0, otherCallbacks)
    }

    @Test
    fun eosFinishRunsOnceWithoutDecodingOrEmittingExtraPcm() {
        var decodes = 0
        var finishes = 0
        var producedSamples = 0
        val decoder = LamiQwenFixedBatchWaveform(
            hardwareEvidence = "test-only",
            resetDecoder = {},
            decode = { codes, _ ->
                decodes++
                FloatArray(codes.size / 16 * 1920).also { producedSamples += it.size }
            },
            finishDecoder = { finishes++ },
            closeDecoder = {},
        )
        decoder.reset()
        decoder.append(codes(8))
        decoder.finish()
        decoder.finish()
        assertEquals(1, decodes)
        assertEquals(1, finishes)
        assertEquals(8 * 1920, producedSamples)
        assertThrows(IllegalStateException::class.java) { decoder.append(codes(8)) }

        decoder.reset()
        decoder.append(codes(8))
        decoder.finish()
        assertEquals(2, decodes)
        assertEquals(2, finishes)
        assertEquals(16 * 1920, producedSamples)
    }

    private fun codes(frames: Int) =
        LongArray(16 * frames) { index -> (index / frames) * 100L + index % frames }
}
