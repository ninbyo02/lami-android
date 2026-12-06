package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalWeatherFailureReplyTest {
    @Test
    fun offlineAdoptsCasualExplanationWhenPlaceAndDayMatch() {
        val kind = LocalWeatherFailureKind.OFFLINE
        val request = LocalWeatherRequest("東京", 1)
        val model = "今は通信できないから、東京の明日の予報は確認できなかったよ。"

        assertEquals("取得状況　オフライン\n\n$model", localWeatherFailureReply(kind, model, request))
        val alternate = "明日は天気予報が取れなかったから、分からないの。"
        assertEquals("取得状況　オフライン\n\n$alternate", localWeatherFailureReply(kind, alternate, request))
    }

    @Test
    fun offlineAdoptsCasualRetryAndKeepsOneAppStatusLabel() {
        val kind = LocalWeatherFailureKind.OFFLINE
        val model = "ネットにつながったら、また聞いてね。"

        assertEquals("取得状況　オフライン\n\n$model", localWeatherFailureReply(kind, model))
        val alternate = "接続が戻ったら、もう一度試してみてね。"
        assertEquals("取得状況　オフライン\n\n$alternate", localWeatherFailureReply(kind, alternate))
    }

    @Test
    fun offlineAdoptsTwoSentencesWithVerifiedPlaceDayAndAction() {
        val kind = LocalWeatherFailureKind.OFFLINE
        val request = LocalWeatherRequest("東京", 1)
        val model = "今は通信できないから、東京の明日の予報は確認できなかったよ。ネットにつながったら、また聞いてね。"

        assertEquals("${kind.statusText}\n\n$model", localWeatherFailureReply(kind, model, request))
    }

    @Test
    fun offlineRejectsInventedPlaceOrDay() {
        val kind = LocalWeatherFailureKind.OFFLINE
        val model = "今は通信できないから、東京の明日の予報は確認できなかったよ。"

        for (request in listOf(null, LocalWeatherRequest(null, 1), LocalWeatherRequest("大阪", 1), LocalWeatherRequest("東京", 0))) {
            assertEquals(fallback(kind), localWeatherFailureReply(kind, model, request))
        }
    }

    @Test
    fun locationRequestKeepsPoliteModelPhrasingAndSupportsTheNextTurn() {
        val kind = LocalWeatherFailureKind.LOCATION_REQUIRED
        val model = "お手数ですが、どちらの地域の天気予報をご希望ですか？"
        val actual = localWeatherFailureReply(kind, model)

        assertEquals("${kind.statusText}\n\n$model", actual)
        assertEquals(LocalWeatherRequest("東京", 1), localWeatherRequest("東京です", "明日の天気は", actual))
    }

    @Test
    fun locationAcknowledgmentWithoutAQuestionStillInvitesAPlaceReply() {
        val kind = LocalWeatherFailureKind.LOCATION_REQUIRED
        val model = "現在地を確認できなかったよ。"
        val actual = localWeatherFailureReply(kind, model)

        assertEquals("${kind.statusText}\n\n$model\n${kind.fallbackMessage}", actual)
        assertEquals(LocalWeatherRequest("東京", 1), localWeatherRequest("東京です", "明日の天気は", actual))
    }

    @Test
    fun unavailableAndUnsupportedDateAdoptOnlyTheirOwnSafeAction() {
        val unavailable = LocalWeatherFailureKind.FORECAST_UNAVAILABLE
        val unsupported = LocalWeatherFailureKind.UNSUPPORTED_DATE
        val retry = "時間をおいて、また聞いてね。"
        val chooseDate = "今日、明日、明後日から選んでいただけますか？"

        assertEquals("${unavailable.statusText}\n\n$retry", localWeatherFailureReply(unavailable, retry))
        assertEquals("${unsupported.statusText}\n\n$chooseDate", localWeatherFailureReply(unsupported, chooseDate))
        assertEquals(fallback(unsupported), localWeatherFailureReply(unsupported, retry))
        assertEquals(fallback(unavailable), localWeatherFailureReply(unavailable, chooseDate))
    }

    @Test
    fun generatedForecastClaimsAndInventedFailureReasonsAreNotDisplayed() {
        val kind = LocalWeatherFailureKind.FORECAST_UNAVAILABLE
        val unsafe = listOf(
            "天気予報を取得できませんでした。おそらく明日は晴れるでしょう。",
            "時間をおいて、また聞いてね。降水確率は30%です。",
            "時間をおいて、また聞いてね、明日は雨です。",
            "サーバーが障害を起こしています。時間をおいて、また聞いてね。",
            "Please try again later. Tomorrow will be sunny.",
            "あとで https://example.test を確認してください。",
            "",
        )

        unsafe.forEach { assertEquals(fallback(kind), localWeatherFailureReply(kind, it)) }
    }

    @Test
    fun modelInstructionContainsTheTypedFailureAndItsNextStep() {
        val kind = LocalWeatherFailureKind.OFFLINE
        val instruction = localWeatherFailureModelInstruction(kind)

        assertTrue(instruction.contains(kind.reason))
        assertTrue(instruction.contains(kind.suggestedAction))
        assertFalse(instruction.contains("指定日の天気予報は取得対象外"))
    }

    private fun fallback(kind: LocalWeatherFailureKind): String =
        "${kind.statusText}\n\n${kind.reason}${kind.fallbackMessage}"
}
