package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.*
import org.junit.Test

class LiveConversationEndpointPolicyTest {
    @Test fun completeCommandsAndQuestionsDoNotWaitForTheFormerFiveSecondFloor() {
        for (text in listOf("エアコンを25度にして。", "これは何ですか？", "こんにちは。", "こんばんは", "ラミィ、こんにちは", "うん", "なんで？", "どこ", "ラミィ、照明を消して")) {
            assertEquals(text, 650L, LiveConversationEndpointPolicy.silenceMs(text))
        }
    }

    @Test fun thinkingAndIncompleteClausesHaveABoundedLongerPause() {
        for (text in listOf("えーと……", "それで", "あと、", "ちょっと待って。")) {
            assertEquals(text, 2_400L, LiveConversationEndpointPolicy.silenceMs(text))
        }
        for (text in listOf("エアコンの", "暖房を", "京都について", "予算は5000", "欲しいんだけど")) {
            assertEquals(text, 1_800L, LiveConversationEndpointPolicy.silenceMs(text))
        }
        assertEquals(1_600L, LiveConversationEndpointPolicy.silenceMs(""))
    }

    @Test fun continuedQuietSpeechMovesTheDeadlineAndRepeatedHypothesesDoNot() {
        val endpoint = LiveConversationEndpointTracker()
        endpoint.onTranscript("こんにちは", 100)
        assertEquals(50L, endpoint.remainingSilenceMs(700))
        endpoint.onTranscript("こんにちはラミィ", 700)
        assertEquals(650L, endpoint.remainingSilenceMs(700))
        endpoint.onTranscript("こんにちはラミィ", 900)
        assertEquals(450L, endpoint.remainingSilenceMs(900))
    }

    @Test fun renewedVoiceActivityRevokesTheSilenceDeadline() {
        val endpoint = LiveConversationEndpointTracker()
        endpoint.onSpeechActivity(true, 0)
        endpoint.onTranscript("エアコンを", 100)
        assertNull(endpoint.remainingSilenceMs(200))
        endpoint.onSpeechActivity(false, 300)
        assertEquals(1_800L, endpoint.remainingSilenceMs(300))
        endpoint.onSpeechActivity(true, 900)
        assertNull(endpoint.remainingSilenceMs(3_000))
        endpoint.onTranscript("エアコンを25度にして", 3_100)
        endpoint.onSpeechActivity(false, 3_200)
        assertEquals(650L, endpoint.remainingSilenceMs(3_200))
    }

    @Test fun acousticHesitationExtendsAnAmbiguousPauseAndClearsWhenSpeechResumes() {
        val endpoint = LiveConversationEndpointTracker()
        endpoint.onSpeechActivity(true, 100)
        endpoint.onTranscript("朝の支度を早めたい", 200)
        endpoint.onSpeechActivity(false, 500, heldVowel = true)
        assertEquals(450L, endpoint.remainingSilenceMs(1_150))
        assertEquals(500L, endpoint.microphonePauseAt)
        endpoint.onSpeechActivity(true, 1_400)
        assertNull(endpoint.microphonePauseAt)
        assertNull(endpoint.remainingSilenceMs(1_600))
        endpoint.onTranscript("朝の支度を早めたいのでコツを教えて", 1_800)
        endpoint.onSpeechActivity(false, 2_000)
        assertEquals(650L, endpoint.remainingSilenceMs(2_000))
    }

    @Test fun clearTextAndAlreadyConservativeWaitsKeepTheirDeadlineDespiteASteadyTail() {
        for (text in listOf("ラミィ、京都について教えて", "これは何ですか", "うん", "こんにちは", "あと", "エアコンの", "")) {
            assertEquals(text, LiveConversationEndpointPolicy.silenceMs(text),
                LiveConversationEndpointPolicy.silenceMs(text, heldVowel = true))
        }
    }
}
