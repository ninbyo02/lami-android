package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.*
import org.junit.Test

class ChatTimerRequestTest {
    @Test fun theReportedRequestAndCommonSpokenFormsHaveAnExactDuration() {
        for (text in listOf("40分測って", "４０分測って。", "四十分計ってください", "40分のタイマーをかけて", "タイマーを40分にして",
            "タイマー40分", "タイマー、40分セットして", "40分タイマー", "40分後に知らせて", "ラミィ、40分測って？")) {
            assertEquals(text, ChatTimerRequest.Start(2_400_000), chatTimerRequest(text))
            assertTrue(RemoteControlConversationPolicy().canRouteWithoutChatModel(text, emptyList()))
            assertEquals(RemoteControlConversationRoute.Timer(ChatTimerRequest.Start(2_400_000)),
                RemoteControlConversationPolicy().route(text, emptyList(), nowMs = 1))
        }
        for ((text, duration) in listOf("1時間20分30秒測って" to 4_830_000L, "1時間半のタイマー" to 5_400_000L,
            "90秒測って" to 90_000L, "3秒計測して" to 3000L, "24時間測って" to MAX_CHAT_TIMER_MS))
            assertEquals(text, ChatTimerRequest.Start(duration), chatTimerRequest(text))
    }

    @Test fun stopAndStatusCommandsCannotCreateAnotherTimer() {
        assertEquals(ChatTimerRequest.Stop(), chatTimerRequest("タイマーを止めて"))
        assertEquals(ChatTimerRequest.Stop(), chatTimerRequest("タイマーの音を止めてください"))
        assertEquals(ChatTimerRequest.Stop(true), chatTimerRequest("タイマーを全部止めて"))
        for (text in listOf("タイマーの残り時間は？", "タイマーの残り時間を教えてください", "タイマーの状態", "タイマーはあと何秒ですか"))
            assertEquals(ChatTimerRequest.Status(CountdownTarget.TIMERS), chatTimerRequest(text))
        for (text in listOf("あと何分？", "あと何分ですか", "あと何秒でしょうか。", "残り何時間ですか", "残り時間を教えてください")) {
            assertEquals(text, ChatTimerRequest.Status(CountdownTarget.ALL), chatTimerRequest(text))
            assertTrue(text, RemoteControlConversationPolicy().canRouteWithoutChatModel(text, emptyList()))
        }
        for (text in listOf("消灯まであと何分ですか", "照明が消えるまで何分ですか", "電気の消灯予約の残り時間を教えてください",
            "照明の残り時間は？", "消灯予約はいつですか", "照明のタイマーの残り何秒ですか"))
            assertEquals(text, ChatTimerRequest.Status(CountdownTarget.LIGHTING,
                if ("消灯" in text || "消える" in text) ScheduledLightingOperation.OFF else null), chatTimerRequest(text))
        for (text in listOf("点灯まであと何分ですか", "照明がつくまで何分ですか", "電気の点灯予約の残り時間を教えてください"))
            assertEquals(text, ChatTimerRequest.Status(CountdownTarget.LIGHTING, ScheduledLightingOperation.ON), chatTimerRequest(text))
        assertEquals(ChatTimerRequest.Status(CountdownTarget.LIGHTING, ScheduledLightingOperation.FULL_ON), chatTimerRequest("全灯まであと何秒ですか"))
    }

    @Test fun lightingReservationsCanBeCancelledWithTheReportedPhrasesAndScopedToOperationOrDevice() {
        for (text in listOf("照明予約を止めて", "照明の予約を止めて", "電気の予約をキャンセルして", "予約を取り消して", "照明予約を停止してください")) {
            assertEquals(text, ChatTimerRequest.CancelLighting(), chatTimerRequest(text))
            assertTrue(RemoteControlConversationPolicy().canRouteWithoutChatModel(text, emptyList()))
        }
        for (text in listOf("照明の点灯予約を止めて", "点灯予約をキャンセルして", "点灯の予約を取り消して"))
            assertEquals(text, ChatTimerRequest.CancelLighting(ScheduledLightingOperation.ON), chatTimerRequest(text))
        assertEquals(ChatTimerRequest.CancelLighting(ScheduledLightingOperation.OFF), chatTimerRequest("消灯予約を解除して"))
        assertEquals(ChatTimerRequest.CancelLighting(ScheduledLightingOperation.FULL_ON), chatTimerRequest("全灯予約を止めて"))
        assertEquals(ChatTimerRequest.CancelLighting(deviceName = "書斎ライト"), chatTimerRequest("書斎ライトの予約を止めて", listOf("書斎ライト")))
        assertEquals(ChatTimerRequest.CancelLighting(deviceName = "リビング"), chatTimerRequest("リビングの予約を止めて", listOf("リビング")))
        for (text in listOf("照明予約を全部止めて", "すべての照明予約を取り消して", "予約を全てキャンセルして"))
            assertEquals(text, ChatTimerRequest.CancelLighting(all = true), chatTimerRequest(text))
        for (text in listOf("エアコンの予約を止めて", "エアコンの切タイマーを止めて", "照明予約を止めないで", "『照明予約を止めて』を翻訳して", "もし照明予約を止めて"))
            assertNull(text, chatTimerRequest(text))
        assertEquals(ChatTimerRequest.Stop(), chatTimerRequest("タイマー止めて"))
    }

    @Test fun invalidDurationsNeverFallThroughToAFakeLlmAcknowledgement() {
        for (text in listOf("0秒測って", "25時間測って", "-40分測って", "999999999999999999999秒測って", "1分1分測って", "1秒1分測って", "タイマーを適当に設定して")) {
            assertTrue(text, chatTimerRequest(text) is ChatTimerRequest.Invalid)
            assertTrue(text, RemoteControlConversationPolicy().route(text, emptyList(), nowMs = 0) is RemoteControlConversationRoute.Timer)
        }
        val attached = RemoteControlConversationPolicy().route("40分測って", emptyList(), hasAttachments = true, nowMs = 0)
        assertTrue((attached as RemoteControlConversationRoute.Timer).request is ChatTimerRequest.Invalid)
    }

    @Test fun explanationsQuotesNegationsAndAppliancesDoNotStartGeneralTimers() {
        for (text in listOf("タイマーとは何ですか", "40分測る方法を教えて", "「40分測って」を翻訳して", "40分測らないで",
            "40分後に照明を消して", "エアコンの切タイマーを1時間にして", "今何時", "17時37分です。"))
            assertNull(text, chatTimerRequest(text))
    }

    @Test fun countdownAndDurationLabelsPreserveHoursAndRoundUpOnlyTheVisibleSecond() {
        assertEquals("40分", chatTimerDurationLabel(2_400_000))
        assertEquals("1時間20分30秒", chatTimerDurationLabel(4_830_000))
        assertEquals("40:00", chatTimerCountdown(2_400_000))
        assertEquals("00:01", chatTimerCountdown(1))
        assertEquals("00:00", chatTimerCountdown(0))
        assertEquals("1:20:30", chatTimerCountdown(4_830_000))
        assertEquals(1L, countdownTickDelayMs(2_399_001))
        assertEquals(766L, countdownTickDelayMs(2_398_766))
        assertEquals(1000L, countdownTickDelayMs(2_400_000))
        assertEquals(1000L, countdownTickDelayMs(0))
    }
}
