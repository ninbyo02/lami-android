package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.*
import org.junit.Test

class LiveConversationEndpointPolicyTest {
    @Test fun haasOnlyShortensPausesAfterASpokenEnding() {
        for (text in listOf("これは何ですか？", "電気を消してください。", "恐竜に似ています", "そうでしたね。")) {
            assertEquals(text, 650L, LiveConversationEndpointPolicy.haasShortSilenceMs(text))
        }
        for (text in listOf("", "えーと。", "京都について？", "スパイスをベースに。", "聞こえましたが。", "わかりますから。")) {
            assertNull(text, LiveConversationEndpointPolicy.haasShortSilenceMs(text))
        }
    }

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

    @Test fun stableAddressedQuestionsCanEndEvenWhenBackgroundAudioKeepsTheMicrophoneActive() {
        val endpoint = LiveConversationEndpointTracker(preferAddressedSpeech = true)
        endpoint.onSpeechActivity(true, 100)
        endpoint.onTranscript("ラミィ、聞こえますか", 200)
        assertNull(endpoint.remainingSilenceMs(400))
        assertEquals(1_000L, endpoint.remainingInputEndMs(400))
        endpoint.onTranscript("ラミィ、聞こえますか", 700)
        assertEquals(1L, endpoint.remainingInputEndMs(1_399))
        assertEquals(0L, endpoint.remainingInputEndMs(1_400))
        assertNull(endpoint.microphonePauseAt)
    }

    @Test fun revisedOrResumedQuestionsHaveToSettleAgainWhileTheMicrophoneIsActive() {
        val endpoint = LiveConversationEndpointTracker(preferAddressedSpeech = true)
        endpoint.onSpeechActivity(true, 100)
        endpoint.onTranscript("ラミィ、具体例を教えて", 200)
        endpoint.onTranscript("ラミィ、具体例を", 1_000)
        assertNull(endpoint.remainingInputEndMs(1_400))
        endpoint.onTranscript("ラミィ、具体例を二つ教えて", 1_500)
        assertEquals(1_200L, endpoint.remainingInputEndMs(1_500))
        endpoint.onSpeechActivity(false, 1_700)
        assertEquals(650L, endpoint.remainingInputEndMs(1_700))
        endpoint.onSpeechActivity(true, 2_000)
        assertEquals(1_200L, endpoint.remainingInputEndMs(2_000))
        assertEquals(0L, endpoint.remainingInputEndMs(3_200))
    }

    @Test fun backgroundSpeechAndApplianceCommandsDoNotUseTheTextOnlyDeadline() {
        for (text in listOf("聞こえますか", "ニュースです。ラミィ、聞こえますか", "ラミィ", "ラミィ、うん",
            "ラミィ、エアコンをつけて", "ラミィ、カメラをオフにして")) {
            val endpoint = LiveConversationEndpointTracker(preferAddressedSpeech = true)
            endpoint.onSpeechActivity(true, 100)
            endpoint.onTranscript(text, 200)
            assertNull(text, endpoint.remainingInputEndMs(2_000))
        }
        val open = LiveConversationEndpointTracker()
        open.onSpeechActivity(true, 100)
        open.onTranscript("ラミィ、聞こえますか", 200)
        assertNull(open.remainingInputEndMs(2_000))
    }

    @Test fun anEligibleFollowUpCanReachFinalRecognitionWhileTheMicrophoneIsActive() {
        val endpoint = LiveConversationEndpointTracker(preferAddressedSpeech = true)
        endpoint.onSpeechActivity(true, 100)
        endpoint.onTranscript("もう少し短く", 200, stableFollowUp = true)
        assertEquals(0L, endpoint.remainingInputEndMs(1_400))
        endpoint.onTranscript("もう少し短く、テレビをつけて", 1_400)
        assertNull(endpoint.remainingInputEndMs(2_600))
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

    @Test fun aTimelyContinuationPredictionOnlyExtendsTheAmbiguousPauseToTheAcousticCap() {
        val endpoint = quietAfter("朝の支度を早めたい")
        val prediction = LiveTurnPrediction(0.1f, 1_100)
        assertEquals(650L, endpoint.remainingSilenceMs(1_000))
        assertEquals(0L, endpoint.remainingSmartTurnWaitMs(1_649, prediction))
        assertEquals(850L, endpoint.remainingSmartTurnWaitMs(1_650, prediction))
        assertEquals(550L, endpoint.remainingSmartTurnWaitMs(1_950, prediction))
        assertEquals(0L, endpoint.remainingSmartTurnWaitMs(2_500, prediction))

        // The recognizer delivers a late transcript while the acoustic pause continues.
        val withRevision = quietAfter("朝の支度を早めたい")
        withRevision.onTranscript("朝の支度を早めたいと思う", 1_400)
        assertEquals(450L, withRevision.remainingSmartTurnWaitMs(2_050, prediction))
        withRevision.onSpeechActivity(true, 2_100)
        assertEquals(0L, withRevision.remainingSmartTurnWaitMs(2_101, prediction))
        withRevision.onSpeechActivity(false, 2_400)
        assertEquals(0L, withRevision.remainingSmartTurnWaitMs(3_050, prediction))
    }

    @Test fun clearCompletionsAndAlreadyLongWaitsNeverInheritTheExtraDelay() {
        val prediction = LiveTurnPrediction(0.09f, 1_090)
        for (text in listOf("明日の天気はどうですか？", "京都の宿を探してください", "ラミィ、照明を消して",
            "こんにちは", "ラミィ、うん", "やめて！", "それで", "エアコンの", "")) {
            val endpoint = quietAfter(text)
            assertEquals(text, 0L, endpoint.remainingSmartTurnWaitMs(1_000 + LiveConversationEndpointPolicy.silenceMs(text), prediction))
        }

        val lengthened = quietAfter("京都の宿を探して", heldVowel = true)
        assertEquals(850L, lengthened.remainingSmartTurnWaitMs(1_650, prediction))
        lengthened.onTranscript("京都の宿を探してください。", 1_200)
        assertEquals(0L, lengthened.remainingSmartTurnWaitMs(1_850, prediction))
    }

    @Test fun missingInvalidLateOrEndPredictionsKeepTheUsualCutoff() {
        val endpoint = quietAfter("駅の近くがいい")
        for (prediction in listOf(null, LiveTurnPrediction(0.8f, 1_100), LiveTurnPrediction(0.5f, 1_100),
            LiveTurnPrediction(Float.NaN, 1_100), LiveTurnPrediction(-1f, 1_100),
            LiveTurnPrediction(0.1f, 999), LiveTurnPrediction(0.1f, 1_651))) {
            assertEquals(0L, endpoint.remainingSmartTurnWaitMs(1_750, prediction))
        }
    }

    @Test fun aStrongEndPredictionShortensOnlyTheStablePauseBeforeTheUsualCutoff() {
        val endpoint = quietAfter("これはどういう意味ですか？")
        assertEquals(1_400L, endpoint.smartTurnEarlyEndAtMs(LiveTurnPrediction(0.95f, 1_120)))
        assertEquals(1_530L, endpoint.smartTurnEarlyEndAtMs(LiveTurnPrediction(0.98f, 1_530)))
        assertEquals(650L, endpoint.remainingInputEndMs(1_000))
        for (prediction in listOf(null, LiveTurnPrediction(0.94f, 1_120), LiveTurnPrediction(0.1f, 1_120),
            LiveTurnPrediction(Float.NaN, 1_120), LiveTurnPrediction(1.01f, 1_120),
            LiveTurnPrediction(0.98f, 999), LiveTurnPrediction(0.98f, 1_650))) {
            assertNull(endpoint.smartTurnEarlyEndAtMs(prediction))
        }
    }

    @Test fun aChangedTranscriptRestartsTheShortWaitAndAResumedVoiceRevokesIt() {
        val endpoint = quietAfter("これはどういう意味ですか？")
        val prediction = LiveTurnPrediction(0.98f, 1_150)
        endpoint.onTranscript("これの違いは何ですか？", 1_300)
        assertEquals(1_700L, endpoint.smartTurnEarlyEndAtMs(prediction))
        endpoint.onTranscript("これの違いは何ですか？", 1_360)
        assertEquals(1_700L, endpoint.smartTurnEarlyEndAtMs(prediction))
        endpoint.onTranscript("これの違いなんですが", 1_390)
        assertNull(endpoint.smartTurnEarlyEndAtMs(prediction))
        endpoint.onSpeechActivity(true, 1_410)
        endpoint.onTranscript("これはどういう意味ですか？", 1_420)
        assertNull(endpoint.smartTurnEarlyEndAtMs(prediction))
        endpoint.onSpeechActivity(false, 1_900)
        assertNull(endpoint.smartTurnEarlyEndAtMs(prediction))
        assertEquals(2_300L, endpoint.smartTurnEarlyEndAtMs(LiveTurnPrediction(0.98f, 1_950)))
    }

    @Test fun earlyEndingExcludesHesitationSideEffectsAndUnaddressedSpeechInAddressedMode() {
        val prediction = LiveTurnPrediction(0.98f, 1_120)
        for (text in listOf("", "うん", "えーと", "結論から言うと", "待って、何ですか？", "これは何ですか？それで",
            "「ばら」って何ですか？", "エアコンをつけてもらえますか？", "予定は何ですか？", "ネット検索できますか？")) {
            assertNull(text, quietAfter(text).smartTurnEarlyEndAtMs(prediction))
        }
        assertNull(quietAfter("なぜですか？", heldVowel = true).smartTurnEarlyEndAtMs(prediction))

        val addressed = LiveConversationEndpointTracker(preferAddressedSpeech = true)
        addressed.onSpeechActivity(true, 100)
        addressed.onTranscript("これはどういう意味ですか？", 700)
        assertNull(addressed.smartTurnEarlyEndAtMs(prediction))
        addressed.onSpeechActivity(false, 1_000)
        assertNull(addressed.smartTurnEarlyEndAtMs(prediction))
        addressed.onTranscript("ラミィ、これはどういう意味ですか？", 1_100)
        assertEquals(1_500L, addressed.smartTurnEarlyEndAtMs(prediction))
    }

    private fun quietAfter(text: String, heldVowel: Boolean = false) = LiveConversationEndpointTracker().apply {
        onSpeechActivity(true, 100)
        onTranscript(text, 700)
        onSpeechActivity(false, 1_000, heldVowel)
    }
}
