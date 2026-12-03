package io.github.ninbyo02.lami.infrared.atv

import org.junit.Assert.*
import org.junit.Test

/** Pure PCM endpoint tests. No microphone, recognizer, TV, socket, or Android API is used. */
class AtvUtteranceEndpointTest {
    @Test
    fun aWordIsConfirmedOnceAndOneSecondOfFollowingSilenceEndsTheUtterance() {
        AtvUtteranceEndpoint().use { endpoint ->
            repeat(9) { assertEquals(AtvUtteranceDecision(), endpoint.accept(frame(1_200))) }
            assertEquals(AtvUtteranceDecision(speechStarted = true), endpoint.accept(frame(1_200)))
            assertTrue(endpoint.isSpeechConfirmed)
            repeat(49) {
                val decision = endpoint.accept(frame(0))
                assertFalse(decision.speechStarted)
                assertNull(decision.endReason)
            }
            assertEquals(AtvUtteranceEnd.END_SILENCE, endpoint.accept(frame(0)).endReason)
            assertEquals(1_200, endpoint.observedMillis)
        }
    }

    @Test
    fun aShortNoiseBurstDoesNotBecomeSpeechAndTheCandidateMustRestartAfterSilence() {
        AtvUtteranceEndpoint().use { endpoint ->
            repeat(9) { endpoint.accept(frame(1_000)) }
            endpoint.accept(frame(0))
            assertFalse(endpoint.isSpeechConfirmed)
            repeat(9) { assertFalse(endpoint.accept(frame(1_000)).speechStarted) }
            assertFalse(endpoint.isSpeechConfirmed)
            assertTrue(endpoint.accept(frame(1_000)).speechStarted)
            assertTrue(endpoint.isSpeechConfirmed)
            assertEquals(400, endpoint.observedMillis)
        }
    }

    @Test
    fun quietSpeechContinuesAfterALoudOnsetAndAShortPauseDoesNotCutOffTheNextWord() {
        AtvUtteranceEndpoint().use { endpoint ->
            repeat(10) { endpoint.accept(frame(500)) } // Below the start threshold.
            assertFalse(endpoint.isSpeechConfirmed)
            endpoint.accept(frame(1_000))
            repeat(8) { assertFalse(endpoint.accept(frame(500)).speechStarted) }
            assertTrue(endpoint.accept(frame(500)).speechStarted) // Above the continue threshold.
            repeat(49) { assertNull(endpoint.accept(frame(0)).endReason) }
            assertNull(endpoint.accept(frame(1_000)).endReason) // A second word resets the pause.
            repeat(49) { assertNull(endpoint.accept(frame(0)).endReason) }
            assertEquals(AtvUtteranceEnd.END_SILENCE, endpoint.accept(frame(0)).endReason)
        }
    }

    @Test
    fun tenSecondsWithoutSpeechStopsAndTerminalInputCannotRestartOrExtendTheSession() {
        AtvUtteranceEndpoint().use { endpoint ->
            val silence = frame(0)
            repeat(499) { assertNull(endpoint.accept(silence).endReason) }
            val terminal = endpoint.accept(silence)
            assertEquals(AtvUtteranceEnd.NO_SPEECH, terminal.endReason)
            assertFalse(endpoint.isSpeechConfirmed)
            assertEquals(10_000, endpoint.observedMillis)
            repeat(20) {
                assertEquals(terminal, endpoint.accept(frame(20_000)))
                assertEquals(10_000, endpoint.observedMillis)
            }
        }
    }

    @Test
    fun continuousSpeechHasAHardThirtySecondLimitEvenWithoutAnEndingPause() {
        AtvUtteranceEndpoint().use { endpoint ->
            val speech = frame(2_000)
            repeat(1_499) { assertNull(endpoint.accept(speech).endReason) }
            assertTrue(endpoint.isSpeechConfirmed)
            assertEquals(AtvUtteranceEnd.HARD_LIMIT, endpoint.accept(speech).endReason)
            assertEquals(30_000, endpoint.observedMillis)
            assertEquals(AtvUtteranceEnd.HARD_LIMIT, endpoint.accept(frame(0)).endReason)
            assertEquals(30_000, endpoint.observedMillis)
        }
    }

    @Test
    fun byteAndHalfSampleFragmentsProduceTheSameEndpointWithoutMutatingThePcm() {
        val pcm = frames(1_400, 10) + frames(0, 50)
        val original = pcm.copyOf()
        AtvUtteranceEndpoint().use { whole ->
            val expected = whole.accept(pcm)
            AtvUtteranceEndpoint().use { fragmented ->
                val splits = intArrayOf(1, 31, 117, 319, 2, 511, 23)
                var offset = 0
                var split = 0
                var speechStarted = false
                var last = AtvUtteranceDecision()
                while (offset < pcm.size) {
                    val count = minOf(splits[split++ % splits.size], pcm.size - offset)
                    val fragment = pcm.copyOfRange(offset, offset + count)
                    val before = fragment.copyOf()
                    last = fragmented.accept(fragment)
                    speechStarted = speechStarted || last.speechStarted
                    assertArrayEquals(before, fragment)
                    offset += count
                }
                assertTrue(speechStarted)
                assertEquals(expected.endReason, last.endReason)
                assertEquals(whole.observedMillis, fragmented.observedMillis)
                assertEquals(1_200, fragmented.observedMillis)
            }
        }
        assertArrayEquals(original, pcm)
    }

    @Test
    fun signedPcmExtremesStayFiniteAndOnlyTheRequestedBufferPrefixIsAnalyzed() {
        val extremes = ByteArray(320).also { bytes ->
            repeat(160) { sample ->
                val value = if (sample % 2 == 0) Short.MIN_VALUE.toInt() else Short.MAX_VALUE.toInt()
                bytes[sample * 2] = value.toByte()
                bytes[sample * 2 + 1] = (value shr 8).toByte()
            }
        }
        val original = extremes.copyOf()
        AtvUtteranceEndpoint().use { endpoint ->
            repeat(9) { assertFalse(endpoint.accept(extremes).speechStarted) }
            assertTrue(endpoint.accept(extremes).speechStarted)
            assertTrue(endpoint.isSpeechConfirmed)
        }
        assertArrayEquals(original, extremes)
        AtvUtteranceEndpoint().use { endpoint ->
            val buffer = frame(0) + extremes
            endpoint.accept(buffer, 320)
            assertEquals(20, endpoint.observedMillis)
            assertFalse(endpoint.isSpeechConfirmed)
            endpoint.accept(buffer, 0)
            assertEquals(20, endpoint.observedMillis)
            assertThrows(IllegalArgumentException::class.java) { endpoint.accept(buffer, -1) }
            assertThrows(IllegalArgumentException::class.java) { endpoint.accept(buffer, buffer.size + 1) }
            assertEquals(20, endpoint.observedMillis)
        }
    }

    @Test
    fun configurationRejectsUnboundedOrNonFrameAlignedPoliciesAndClosedEndpointsRejectInput() {
        val invalid = listOf<() -> AtvUtteranceConfig>(
            { AtvUtteranceConfig(startThresholdRms = Double.NaN) },
            { AtvUtteranceConfig(continueThresholdRms = Double.POSITIVE_INFINITY) },
            { AtvUtteranceConfig(startThresholdRms = 0.0) },
            { AtvUtteranceConfig(continueThresholdRms = 0.0) },
            { AtvUtteranceConfig(startThresholdRms = 100.0, continueThresholdRms = 200.0) },
            { AtvUtteranceConfig(minimumSpeechMillis = 210) },
            { AtvUtteranceConfig(endSilenceMillis = 0) },
            { AtvUtteranceConfig(endSilenceMillis = 5_020) },
            { AtvUtteranceConfig(noSpeechTimeoutMillis = 180) },
            { AtvUtteranceConfig(noSpeechTimeoutMillis = 10_020) },
            { AtvUtteranceConfig(hardLimitMillis = 9_000) },
            { AtvUtteranceConfig(hardLimitMillis = 30_020) },
        )
        invalid.forEach { make -> assertThrows(IllegalArgumentException::class.java) { make() } }
        val endpoint = AtvUtteranceEndpoint()
        endpoint.accept(byteArrayOf(1))
        endpoint.close(); endpoint.close()
        assertThrows(IllegalStateException::class.java) { endpoint.accept(frame(1_000)) }
        assertEquals(0, endpoint.observedMillis)
    }

    private fun frame(sample: Int): ByteArray = ByteArray(320).also { bytes ->
        require(sample in Short.MIN_VALUE..Short.MAX_VALUE)
        repeat(160) {
            bytes[it * 2] = sample.toByte()
            bytes[it * 2 + 1] = (sample shr 8).toByte()
        }
    }

    private fun frames(sample: Int, count: Int): ByteArray {
        val value = frame(sample)
        return ByteArray(320 * count).also { result ->
            repeat(count) { value.copyInto(result, it * 320) }
        }
    }
}
