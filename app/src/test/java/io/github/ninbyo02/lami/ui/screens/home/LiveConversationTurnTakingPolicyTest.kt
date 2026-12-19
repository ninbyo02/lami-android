package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.*
import org.junit.Test

class LiveConversationTurnTakingPolicyTest {
    @Test fun calendarCancellationTargetsTheReadAndRecognizesAddressedSpeech() {
        for (text in listOf("予定の確認をやめて。", "ラミィ、予定の確認をやめてください", "Google カレンダーの読み取りを中止して")) {
            assertTrue(text, liveCalendarReadStopCommand(text))
        }
        for (text in listOf("予定をキャンセルして", "予定の確認をやめないで", "「予定の確認をやめて」と言った",
            "予定の確認をやめて、検索して", "検索をやめて")) {
            assertFalse(text, liveCalendarReadStopCommand(text))
        }
    }

    @Test fun earlyQuestionsRequireAClearPromptAndIgnoreQuotationOrAssistantEcho() {
        val policy = LiveConversationTurnTakingPolicy()
        policy.observe(true, true, true, "練習として『その理由は何ですか』と聞いてみましょう。")
        for (text in listOf("具体例を一つ教えて", "それはどういう意味", "どこにありますか", "もう少し短く説明して")) {
            assertEquals(text, policy.interimQuestion(text, requireAddress = false))
        }
        for (text in listOf("うん", "なるほど", "具体例を一つ", "その理由は何ですか", "うん、その理由は何ですか",
            "『具体例を一つ教えて』", "具体例を一つ教えてと言われた", "エアコンをつけて")) {
            assertNull(text, policy.interimQuestion(text, requireAddress = false))
        }
        assertNull(policy.interimQuestion("具体例を一つ教えて", requireAddress = true))
    }

    @Test fun continuationIsAnExplicitReadingCommand() {
        for (text in listOf("ラミィ、続き読んで。", "ねえ、ラミィ、つづきから よんで", "読み上げを再開してください")) {
            assertTrue(text, liveReadingResumeCommand(text))
        }
        for (text in listOf("続けて", "続きをお願い", "「続き読んで」", "続き読んでくれる？",
            "続き読んでと言った", "ラミィ、続き読んで、テレビを消して")
        ) {
            assertFalse(text, liveReadingResumeCommand(text))
        }
    }

    private fun answering(text: String = "京都なら嵐山がおすすめです。", safe: Boolean = true) =
        LiveConversationTurnTakingPolicy().apply { observe(true, true, safe, text) }

    @Test fun shortBackchannelsKeepTheCurrentAnswerEvenWhenPlaybackEndsBeforeRecognition() {
        for (text in listOf("うん", "うん、うん。", "ウン。", "ううん", "ウーン", "いや。", "はい", "へえ！", "なるほどね", "そうですね", "そっか。")) {
            val policy = answering()
            policy.observe(false, false, false, null)
            val decision = policy.decide(text, final = true, requireAddress = false)
            assertEquals(text, LiveSpeechIntent.BACKCHANNEL, decision.intent)
            assertFalse(text, decision.interrupt)
        }
    }

    @Test fun aStandaloneUnIsABackchannelAfterTheReplyHasFinished() {
        val policy = LiveConversationTurnTakingPolicy()
        for (text in listOf("うん。", "ウン。", "ラミィ、うん。")) {
            val decision = policy.decide(text, final = true, requireAddress = false)
            assertEquals(text, LiveSpeechIntent.BACKCHANNEL, decision.intent)
            assertFalse(text, decision.interrupt)
        }
        assertEquals(LiveSpeechIntent.REQUEST, policy.decide("うん、次のニュースは？", true, false).intent)
        assertEquals(LiveSpeechIntent.REQUEST, policy.decide("うん？", true, false).intent)
        assertEquals(LiveSpeechIntent.IGNORE, policy.decide("うん。", true, true).intent)
    }

    @Test fun anAcknowledgmentWithPlaybackEchoOrAnUnclearShortRevisionKeepsListening() {
        val policy = answering("京都なら嵐山がおすすめです。\nカメラはオフです。")
        assertFalse(policy.decide("うん、嵐山がおすすめです", final = true, requireAddress = false).interrupt)
        assertEquals(LiveSpeechIntent.IGNORE, policy.decide("オン。", final = true, requireAddress = false).intent)
        assertTrue(policy.decide("なぜ？", final = true, requireAddress = false).interrupt)
        assertTrue(policy.decide("消して", final = true, requireAddress = false).interrupt)
        val followUp = policy.decide("うん、予算は五千円で探して", final = true, requireAddress = false)
        assertTrue(followUp.interrupt)
        assertEquals(LiveSpeechIntent.REQUEST, followUp.intent)
    }

    @Test fun aStopHypothesisReplacingAnAcknowledgmentWaitsForAnotherBurstOrAFinalResult() {
        val policy = answering()
        assertEquals(LiveSpeechIntent.BACKCHANNEL, policy.decide("ウン", final = false, requireAddress = false).intent)
        assertFalse(policy.decide("待って", final = false, requireAddress = false).interrupt)
        assertEquals(LiveSpeechIntent.STOP, policy.decide("待って", final = true, requireAddress = false).intent)
        assertEquals(LiveSpeechIntent.STOP, policy.decide("うん、待って", final = true, requireAddress = false).intent)
        policy.onMicrophoneSpeechStart()
        assertTrue(policy.decide("待って", final = false, requireAddress = false).interrupt)
    }

    @Test fun audioPlaybackCanBeActiveBeforeTheBusyFlagHasBeenUpdated() {
        val policy = LiveConversationTurnTakingPolicy().apply {
            observe(replyActive = false, speaking = true, duplexSafe = true, playbackText = "嵐山がおすすめです。")
        }
        assertEquals(LiveSpeechIntent.BACKCHANNEL, policy.decide("うん", final = true, requireAddress = false).intent)
    }

    @Test fun waitStopsOnThePartialAndDoesNotBecomeANewQuestion() {
        val policy = answering()
        assertTrue(policy.decide("ちょっと待って", false, false).interrupt)
        assertEquals(LiveSpeechIntent.STOP, policy.decide("ちょっと待って。", true, false).intent)
    }

    @Test fun anIncompleteAddressedAcknowledgementDoesNotStopTheReply() {
        val policy = answering()
        for (text in listOf("ラミィ、そ", "ラミィ、そう", "ラミィ、そうなん", "ラミィ、なるほ")) {
            assertFalse(text, policy.decide(text, final = false, requireAddress = true).interrupt)
        }
        assertTrue(policy.decide("ラミィ、そうじゃなくて", final = false, requireAddress = true).interrupt)
        assertTrue(policy.decide("ラミィ、待って", final = false, requireAddress = true).interrupt)
    }

    @Test fun aCorrectionInterruptsEarlyAndPreservesTheFullInstruction() {
        val policy = answering()
        assertTrue(policy.decide("違う", false, false).interrupt)
        val decision = policy.decide("待って、違う、25度にして。", true, false)
        assertEquals(LiveSpeechIntent.REQUEST, decision.intent)
        assertEquals("違う、25度にして。", decision.text)
        assertTrue(decision.interrupt)
    }

    @Test fun acknowledgementWithAnAdditionalRequestIsAnInterruption() {
        val policy = answering()
        val decision = policy.decide("うん、予算は五千円で探して", true, false)
        assertEquals(LiveSpeechIntent.REQUEST, decision.intent)
        assertTrue(decision.interrupt)
        assertTrue(policy.decide("ううん、違う", false, false).interrupt)
        assertTrue(policy.decide("いや25度にして", false, false).interrupt)
    }

    @Test fun theAssistantEchoIsDiscardedButDifferentCorrectionsAreAccepted() {
        val policy = answering("エアコンを27度にしました。")
        assertEquals(LiveSpeechIntent.IGNORE, policy.decide("エアコンを27度にしました。", true, false).intent)
        assertEquals(LiveSpeechIntent.IGNORE, policy.decide("27度にしました。", true, false).intent)
        assertEquals(LiveSpeechIntent.REQUEST, policy.decide("違う、25度", true, false).intent)
    }

    @Test fun speakerOverlapWithoutEchoCancellationCannotExecuteOrStopAnything() {
        val policy = answering(safe = false)
        for (text in listOf("待って", "ラミィ、エアコンをオンにして", "違う、25度")) {
            val decision = policy.decide(text, true, false)
            assertEquals(text, LiveSpeechIntent.IGNORE, decision.intent)
            assertFalse(text, decision.interrupt)
        }
    }

    @Test fun addressedModeRejectsBackgroundRequestsAndAllowsBareStop() {
        val policy = answering()
        assertEquals(LiveSpeechIntent.IGNORE, policy.decide("エアコンをオンにして", true, true).intent)
        assertEquals(LiveSpeechIntent.IGNORE, policy.decide("違う、25度", true, true).intent)
        assertEquals(LiveSpeechIntent.STOP, policy.decide("待って", true, true).intent)
        val decision = policy.decide("ねえ、ラミィ、エアコンをオンにして。", true, true)
        assertEquals(LiveSpeechIntent.REQUEST, decision.intent)
        assertEquals("エアコンをオンにして。", decision.text)
    }

    @Test fun theFollowUpWindowAdmitsOnlyFinalConversationalRequests() {
        val policy = LiveConversationTurnTakingPolicy()
        val refinements = listOf("もう少し短く。", "もっと分かりやすく教えてください", "じゃあ理由は？",
            "もうすこし、くわしく説明して", "ようてんだけ教えて", "さっきの説明をもういちど",
            "さっきの説明をもう一度", "最初の条件で予定をまとめて", "それはどういう意味ですか？")
        for (text in refinements) {
            assertEquals(text, LiveSpeechIntent.IGNORE, policy.decide(text, false, true, true, true).intent)
            assertEquals(text, LiveSpeechIntent.IGNORE, policy.decide(text, true, true, true, false).intent)
            val accepted = policy.decide(text, true, true, true, true)
            assertEquals(text, LiveSpeechIntent.REQUEST, accepted.intent)
            assertEquals(text, LiveSpeechAddress.FOLLOW_UP, accepted.address)
            assertFalse(text, accepted.interrupt)
        }
        for (text in listOf("今日のニュースです", "はい", "照明をオンにして", "カメラを切って", "25度に変更",
            "もう少し明るくして", "もう少し短く、照明も消して", "『もう少し短く』と言っていました", "もっと短くしなくていい")) {
            assertEquals(text, LiveSpeechIntent.IGNORE, policy.decide(text, true, true, true, true).intent)
        }
    }

    @Test fun theFollowUpModeSuppressesAmbiguousStopsAndKeepsAddressedInterruptions() {
        val policy = answering()
        for (final in listOf(false, true)) {
            assertEquals(LiveSpeechIntent.IGNORE, policy.decide("待って", final, true, followUpMode = true).intent)
            assertEquals(LiveSpeechIntent.IGNORE, policy.decide("もう少し短く", final, true, true, true).intent)
            assertFalse(policy.decide("うん", final, true, followUpMode = true).interrupt)
            val stop = policy.decide("ラミィ、待って", final, true, followUpMode = true)
            assertEquals(LiveSpeechIntent.STOP, stop.intent)
            assertTrue(stop.interrupt)
        }
        val addressed = policy.decide("ラミィ、エアコンをオンにして", true, true, followUpMode = true)
        assertEquals(LiveSpeechAddress.EXPLICIT, addressed.address)
        assertEquals("エアコンをオンにして", addressed.text)
    }

    @Test fun idleRepliesAndApplianceStopCommandsAreNotConsumedAsBackchannelsOrPlaybackStop() {
        val policy = LiveConversationTurnTakingPolicy()
        assertEquals(LiveSpeechIntent.REQUEST, policy.decide("はい", true, false).intent)
        assertEquals(LiveSpeechIntent.REQUEST, policy.decide("エアコンを止めて", true, false).intent)
        assertEquals("待ってる間に何をすればいい?", policy.decide("待ってる間に何をすればいい？", true, false).text)
        assertEquals("ラミネートについて教えて", policy.decide("ラミネートについて教えて", true, false).text)
    }

    @Test fun evidenceIsNotSharedWithTheNextCapture() {
        answering(safe = false).decide("待って", true, false)
        assertEquals(LiveSpeechIntent.REQUEST,
            LiveConversationTurnTakingPolicy().decide("エアコンをオンにして", true, false).intent)
    }

    @Test fun thinkingAloneIsIgnoredAndFillerDoesNotHideTheActualCommand() {
        val policy = LiveConversationTurnTakingPolicy()
        for (text in listOf("えーと……", "えっと、", "あの、", "うーん")) {
            assertEquals(text, LiveSpeechIntent.IGNORE, policy.decide(text, true, false).intent)
        }
        assertEquals("エアコンを25度にして", policy.decide("えーと、エアコンを25度にして", true, false).text)
        assertEquals("その照明のメーカーは？".replace('？', '?'), policy.decide("その照明のメーカーは？", true, false).text)
        assertEquals("エアコンを25度にして", policy.decide("えっと、ラミィ、エアコンを25度にして", true, true).text)
    }

    @Test fun aSearchStopIsExplicitButAnAddressedFilterCanWaitForItsFinal() {
        val policy = answering()
        assertTrue(policy.decide("検索をやめて", false, false).explicitStop)
        assertTrue(policy.decide("ラミィ、待って、予算を変える", false, false).explicitStop)
        assertFalse(policy.decide("ラミィ、予算は1万円", false, false).explicitStop)
        assertFalse(policy.decide("違う、予算は2万円", false, false).explicitStop)
    }
}
