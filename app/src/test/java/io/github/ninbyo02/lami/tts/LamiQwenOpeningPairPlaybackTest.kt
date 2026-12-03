package io.github.ninbyo02.lami.tts

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LamiQwenOpeningPairPlaybackTest {
    @Test
    fun releasesFirstSegmentWhenSecondBecomesReady() = runBlocking {
        val modes = mutableListOf<Pair<String, Boolean>>()
        val output = mutableListOf<Float>()

        streamQwenOpeningPair(
            "first", "second",
            checkActive = {},
            stream = { text, partial, playbackLeadSamples, receive ->
                modes += text to partial
                if (text == "first") {
                    assertEquals(0, playbackLeadSamples)
                    receive(floatArrayOf(0.1f))
                    receive(floatArrayOf(0.2f))
                } else {
                    assertEquals(2, playbackLeadSamples)
                    assertTrue(output.isEmpty())
                    receive(floatArrayOf())
                    assertTrue(output.isEmpty())
                    receive(floatArrayOf(0.3f))
                    assertEquals(listOf(0.1f, 0.2f, 0.3f), output)
                    receive(floatArrayOf(0.4f))
                }
            },
            emit = { output += it.single() },
        )

        assertEquals(listOf("first" to false, "second" to true), modes)
        assertEquals(listOf(0.1f, 0.2f, 0.3f, 0.4f), output)
    }

    @Test
    fun propagatesPlaybackFailureWithoutReplayingTheFirstSegment() = runBlocking {
        val output = mutableListOf<Float>()
        val failure = IllegalStateException("Playback failed")

        val result = runCatching {
            streamQwenOpeningPair(
                "first", "second",
                checkActive = {},
                stream = { text, _, _, receive ->
                    if (text == "first") {
                        receive(floatArrayOf(0.1f))
                        receive(floatArrayOf(0.2f))
                    } else {
                        receive(floatArrayOf(0.3f))
                    }
                },
                emit = {
                    output += it.single()
                    if (it.single() == 0.2f) throw failure
                },
            )
        }

        assertSame(failure, result.exceptionOrNull())
        assertEquals(listOf(0.1f, 0.2f), output)
    }

    @Test
    fun cancellingBeforeSecondIsReadyDiscardsTheFirstSegment() = runBlocking {
        val output = mutableListOf<Float>()
        val cancellation = CancellationException("Playback stopped")
        var cancelled = false

        val result = runCatching {
            streamQwenOpeningPair(
                "first", "second",
                checkActive = { if (cancelled) throw cancellation },
                stream = { text, _, _, receive ->
                    if (text == "first") {
                        receive(floatArrayOf(0.1f))
                    } else {
                        cancelled = true
                        receive(floatArrayOf(0.2f))
                    }
                },
                emit = { output += it.single() },
            )
        }

        assertSame(cancellation, result.exceptionOrNull())
        assertTrue(output.isEmpty())
    }

    @Test
    fun precedingAudioCoversRemainingDecodeWithoutReducingTheSafetyMargin() {
        val secondSamples = LamiPcmContract.SAMPLE_RATE * 3
        val bufferedSamples = LamiPcmContract.SAMPLE_RATE * 2
        val firstSamples = LamiPcmContract.SAMPLE_RATE

        assertFalse(qwenPcmReadyForPlayback(secondSamples, bufferedSamples, true))
        assertFalse(qwenPcmReadyForPlayback(secondSamples, bufferedSamples, true, firstSamples - 1))
        assertTrue(qwenPcmReadyForPlayback(secondSamples, bufferedSamples, true, firstSamples))
        assertFalse(qwenPcmReadyForPlayback(secondSamples, bufferedSamples, false, firstSamples))
        assertTrue(qwenPcmReadyForPlayback(secondSamples, secondSamples, false))
    }
}
