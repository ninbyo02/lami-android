package io.github.ninbyo02.lami.ui.screens.home

import android.speech.SpeechRecognizer
import org.junit.Assert.*
import org.junit.Test

class LiveSpeechRecoveryTest {
    @Test fun transientFailuresHaveTwoSpacedRetriesAndThenStop() {
        val recovery = LiveSpeechRecovery()
        val failure = ChatLiveSpeechResult.Failed("busy", retryable = true)
        assertEquals(300L, recovery.nextDelay(failure))
        assertEquals(900L, recovery.nextDelay(failure))
        repeat(5) { assertNull(recovery.nextDelay(failure)) }
    }
    @Test fun permanentFailuresAreNeverRetried() {
        assertNull(LiveSpeechRecovery().nextDelay(ChatLiveSpeechResult.Failed("permission")))
    }
    @Test fun aHealthyRecognitionResetsTheFailureBudget() {
        val recovery = LiveSpeechRecovery()
        val failure = ChatLiveSpeechResult.Failed("busy", true)
        recovery.nextDelay(failure); recovery.nextDelay(failure)
        recovery.recovered()
        assertEquals(300L, recovery.nextDelay(failure))
    }

    @Test fun requestThrottlingUsesACooldownWithinTheRetryBudget() {
        val recovery = LiveSpeechRecovery()
        val throttled = ChatLiveSpeechRecognizer.errorResult(SpeechRecognizer.ERROR_TOO_MANY_REQUESTS) as ChatLiveSpeechResult.Failed
        assertEquals(3_000L, recovery.nextDelay(throttled))
        assertEquals(3_000L, recovery.nextDelay(throttled))
        assertNull(recovery.nextDelay(throttled))
    }

    @Test fun onlyKnownServiceAndAudioErrorsAreTransient() {
        for (error in listOf(SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_CLIENT,
            SpeechRecognizer.ERROR_SERVER, SpeechRecognizer.ERROR_SERVER_DISCONNECTED, SpeechRecognizer.ERROR_AUDIO)) {
            assertTrue((ChatLiveSpeechRecognizer.errorResult(error) as ChatLiveSpeechResult.Failed).retryable)
        }
        for (error in listOf(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS, 123456)) {
            assertFalse((ChatLiveSpeechRecognizer.errorResult(error) as ChatLiveSpeechResult.Failed).retryable)
        }
        assertEquals(ChatLiveSpeechResult.Unavailable, ChatLiveSpeechRecognizer.errorResult(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE))
        assertEquals(ChatLiveSpeechResult.NoSpeech, ChatLiveSpeechRecognizer.errorResult(SpeechRecognizer.ERROR_NO_MATCH))
    }
}
