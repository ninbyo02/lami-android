package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveConversationClarificationTest {
    private val explanation = "エコーキャンセルは、自分のスピーカーから出た音をマイク入力から取り除く処理です。"

    @Test fun aBriefQuestionAboutTheOngoingExplanationCanReturnToIt() {
        for (question in listOf("それはどういう意味？", "今の、どういうことですか？", "その意味は？", "その理由は何ですか？",
            "具体例を一つ教えて", "『エコーキャンセル』って何ですか？", "今のエコーキャンセルの意味は？")) {
            assertTrue(question, isLiveReadingClarification(question, explanation))
        }
    }

    @Test fun aDifferentTopicOrAnExtraInstructionDoesNotResumeTheOldExplanation() {
        for (question in listOf("待って", "うん", "続き読んで", "明日の天気はどうですか？", "量子コンピュータって何ですか？",
            "具体例を教えて、エアコンもつけて", "それって何？検索して", "違う、その意味は？", "その意味は？テレビを消して")) {
            assertFalse(question, isLiveReadingClarification(question, explanation))
        }
    }
}
