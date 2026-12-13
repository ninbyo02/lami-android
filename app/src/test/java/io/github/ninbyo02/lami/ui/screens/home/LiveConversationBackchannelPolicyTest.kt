package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class LiveConversationBackchannelPolicyTest {
    private val phrases = LIVE_BACKCHANNEL_PHRASES.toSet()

    private fun pause(policy: LiveConversationBackchannelPolicy, at: Long = 1_000, text: String = "今日は仕事の相談があって") {
        policy.onSpeechActivity(true, at - 1_000)
        policy.onTranscript(text)
        policy.onSpeechActivity(false, at)
    }

    @Test fun reactsOnlyAfterRecognizedSpeechAndAnActualPause() {
        val policy = LiveConversationBackchannelPolicy()
        policy.beginUtterance()
        policy.onSpeechActivity(false, 0)
        policy.onTranscript("これは認識途中の文章です。")
        assertNull(policy.takeReaction(1_000, phrases))
        policy.onSpeechActivity(true, 1_000)
        assertNull(policy.takeReaction(5_000, phrases))
        policy.onSpeechActivity(false, 5_000)
        assertNull(policy.takeReaction(5_319, phrases))
        assertEquals("うん。", policy.takeReaction(5_320, phrases)?.phrase)
    }

    @Test fun punctuationAndRepeatedPartialsCannotRetriggerTheSameBoundary() {
        val policy = LiveConversationBackchannelPolicy()
        policy.beginUtterance()
        pause(policy)
        assertNotNull(policy.takeReaction(1_320, phrases))
        policy.onTranscript("今日は、仕事の相談があって。")
        policy.onSpeechActivity(false, 7_000)
        assertNull(policy.takeReaction(7_320, phrases))
        pause(policy, 8_000)
        assertNull(policy.takeReaction(8_320, phrases))
    }

    @Test fun shortSpeechHesitationsAndOldPausesStayQuiet() {
        for (text in listOf("", "えっと", "うん", "……", "あの、その")) {
            val policy = LiveConversationBackchannelPolicy()
            policy.beginUtterance()
            pause(policy, text = text)
            assertNull(text, policy.takeReaction(1_320, phrases))
        }
        val policy = LiveConversationBackchannelPolicy()
        policy.beginUtterance()
        pause(policy)
        assertNull(policy.takeReaction(1_901, phrases))
        policy.onTranscript("今日は仕事の相談があって悩んでいます")
        assertNull(policy.takeReaction(8_000, phrases))
    }

    @Test fun cooldownAndPhraseRotationSurviveNewUtterances() {
        val policy = LiveConversationBackchannelPolicy()
        val emitted = mutableListOf<String?>()
        for (index in 0..3) {
            policy.beginUtterance()
            pause(policy, at = index * 8_000L + 1_000)
            emitted += policy.takeReaction(index * 8_000L + 1_320, phrases)?.phrase
            policy.finishUtterance()
        }
        assertEquals(listOf("うん。", "そっか。", "そうなんだ。", "うん。"), emitted)
        policy.beginUtterance()
        pause(policy, at = 27_000)
        assertNull(policy.takeReaction(27_320, phrases))
    }

    @Test fun resumedSpeechCancelsTheBoundaryAndNeedsNewWords() {
        val policy = LiveConversationBackchannelPolicy()
        policy.beginUtterance()
        pause(policy)
        policy.onSpeechActivity(true, 1_200)
        assertNull(policy.takeReaction(1_320, phrases))
        policy.onSpeechActivity(false, 2_000)
        assertNotNull(policy.takeReaction(2_320, phrases))
        pause(policy, at = 10_000, text = "今日は仕事の相談")
        assertNull(policy.takeReaction(10_320, phrases))
        pause(policy, at = 12_000, text = "今日は仕事の相談があって明日の発表の準備をしています")
        assertNotNull(policy.takeReaction(12_320, phrases))
    }

    @Test fun nodsWithoutRepeatingTheOnlyPreparedPhraseOrWaitingForAudio() {
        val policy = LiveConversationBackchannelPolicy()
        policy.beginUtterance()
        pause(policy)
        assertEquals("うん。", policy.takeReaction(1_320, setOf("うん。"))?.phrase)
        policy.beginUtterance()
        pause(policy, 9_000)
        val next = policy.takeReaction(9_320, setOf("うん。"))
        assertNotNull(next)
        assertNull(next?.phrase)
        assertNull(policy.takeReaction(9_400, phrases))
        policy.beginUtterance()
        pause(policy, 17_000)
        assertEquals("そっか。", policy.takeReaction(17_320, phrases)?.phrase)
    }

    @Test fun endingCaptureDiscardsAWaitingReaction() {
        val policy = LiveConversationBackchannelPolicy()
        policy.beginUtterance()
        pause(policy)
        policy.finishUtterance()
        assertNull(policy.boundaryDelayMs(1_100))
        assertNull(policy.takeReaction(1_320, phrases))
    }

    @Test fun contentSelectsWarmEmpathicAndExplanatoryCuesWithoutRepeating() {
        val policy = LiveConversationBackchannelPolicy()
        val requests = listOf(
            "今日の試験に合格しました" to "よかった。",
            "とても嬉しいことがありました" to "いいね。",
            "昨日の仕事は本当につらかった" to "そっか。",
            "仕事で失敗して落ち込んでいます" to "大変だね。",
            "つまりこのボタンで明るさを変えます" to "なるほど。",
        )
        requests.forEachIndexed { index, (text, expected) ->
            policy.beginUtterance()
            pause(policy, 1_000L + index * 8_000, text)
            assertEquals(text, expected, policy.takeReaction(1_320L + index * 8_000, phrases)?.phrase)
            policy.finishUtterance()
        }
    }

    @Test fun inappropriateCachedVoicesNeverReplaceANod() {
        for (text in listOf("昨日の仕事は本当につらかった", "テレビの番組表を開いてください", "『試験に合格しました』と書いてあった")) {
            val policy = LiveConversationBackchannelPolicy()
            policy.beginUtterance(); pause(policy, text = text)
            val reaction = policy.takeReaction(1_320, setOf("いいね。", "よかった。", "なるほど。"))
            assertNotNull(text, reaction)
            assertNull(text, reaction?.phrase)
        }
    }

    @Test fun onlyNewSpeechProvidesTheContextAtTheNextBoundary() {
        val policy = LiveConversationBackchannelPolicy()
        val first = "今日の試験に合格しました"
        policy.beginUtterance(); pause(policy, text = first)
        assertEquals("よかった。", policy.takeReaction(1_320, phrases)?.phrase)
        pause(policy, 9_000, "$first。その後はいつもの道を歩いて帰りました")
        assertEquals("うん。", policy.takeReaction(9_320, phrases)?.phrase)
    }

    @Test fun repeatedPartialsKeepTheSameCueButRevisedMeaningRevokesIt() {
        val policy = LiveConversationBackchannelPolicy()
        val first = "今日の試験に合格しました"
        policy.beginUtterance(); pause(policy, text = first)
        assertEquals("よかった。", policy.takeReaction(1_320, phrases)?.phrase)
        policy.onTranscript("$first。")
        org.junit.Assert.assertTrue(policy.permitsPhrase("よかった。"))
        policy.onTranscript("今日は試験に落ちて本当につらかった")
        org.junit.Assert.assertFalse(policy.permitsPhrase("よかった。"))
    }

    @Test fun aChangedOldPrefixAndOversizedPartialsDoNotInventNewMeaning() {
        val policy = LiveConversationBackchannelPolicy()
        policy.beginUtterance(); pause(policy)
        assertNotNull(policy.takeReaction(1_320, phrases))
        pause(policy, 9_000, "これは以前の認識文を訂正した結果で試験に合格しました")
        assertNull(policy.takeReaction(9_320, phrases)?.phrase)
        policy.beginUtterance(); pause(policy, 17_000, "嬉しい".repeat(1_000))
        assertNull(policy.takeReaction(17_320, phrases))
    }
}
