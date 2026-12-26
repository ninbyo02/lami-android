package io.github.ninbyo02.lami.laya

import org.junit.Assert.*
import org.junit.Test

class LayaFinalSpeechReviewTest {
    private fun review(vararg text: String) =
        LayaFinalSpeechReview.requiresClarification(text.mapIndexed { i, value -> LayaAsrHypothesis(value, if (i == 0) 0.99f else null) })

    @Test fun equivalentActionsAndOrdinaryConversationDoNotRequireClarification() {
        assertFalse(review("照明を点灯して", "照明を転倒して"))
        assertFalse(review("ラミィ、テレビをオンにして。", "ラミィ、テレビの電源を入れといて"))
        assertFalse(review("今週の予程を確認して", "今週のスケジュールをチェックして"))
        assertFalse(review("こんにちは", "こんにちは。"))
        assertFalse(review("お話しして", "お話をして"))
        assertFalse(review("ラミィ、照明を消して"))
    }

    @Test fun conflictingTargetDirectionNegationOrSecondaryOnlyActionNeverPromotesACandidate() {
        for ((a, b) in listOf(
            "照明をつけて" to "照明を消して",
            "照明を点灯して" to "寝室照明を点灯して",
            "照明を点灯して" to "照明を点灯しないで",
            "照明を点灯しないで" to "照明を点灯して",
            "照明を全灯して" to "照明を点灯して",
            "玄関の鍵を開けて" to "玄関の鍵を閉めて",
            "今週の予定を確認して" to "来週の予定を確認して",
            "はい" to "いいえ",
            "照明を点灯して" to "「照明を点灯して」",
        )) assertTrue("$a / $b", review(a, b))
    }

    @Test fun deviceEvidenceDoesNotPromoteAnAlternative() {
        assertFalse(review("PCを起動して", "パソコンの電源を入れて"))
        assertFalse(review("スマホのLEDライトを点灯して", "turn on my phone's flashlight"))
        assertTrue(review("turn on my phone's flashlight", "turn off my phone's flashlight"))
        assertTrue(review("PCを起動して", "PCを停止して"))
        assertTrue(review("スマホのライトを消して", "照明を消して"))
        assertTrue(review("玄関の鍵を解錠して", "玄関の鍵を施錠して"))
    }

    @Test fun unknownScoresCannotOverrideDisagreementAndBoundedInputWorks() {
        assertTrue(LayaFinalSpeechReview.requiresClarification(listOf(
            LayaAsrHypothesis("テレビをつけて", 1f), LayaAsrHypothesis("テレビを消して", 0f))))
        assertFalse(review("こんにちは", "こんにちは。", "こんにちは！", "テレビをつけて"))
    }

    @Test fun orderedCompoundReadAlternativesMustAgreeOnBothSteps() {
        val first = "今週の予定を確認して、それからLAMIの推論状態を確認して"
        val equivalent = "今週の予定とLAMIの推論状態を確認して"
        val reversed = "LAMIの推論状態を確認して、次に今週の予定を確認して"
        assertFalse(review(first, equivalent))
        assertTrue(review(first, reversed))
        assertTrue(review(first, "今週の予定を確認して"))
        assertTrue(review("今週の予定を確認して", first))
        assertTrue(review(first, first + "、鍵を開けて"))
        assertTrue(review(first + "、PCを起動して", equivalent))
    }
}
