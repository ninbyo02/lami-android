package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

class LocalDeviceTimeSkillTest {
    @Test
    fun `passes a single clock fact and the original question to inference`() {
        val clock = clock("2026-11-16T14:23:17.708Z", "Asia/Tokyo")
        for (request in listOf(
            "このスマホの今の時刻を秒まで教えて",
            "今何時？",
            "  今、何時何分何秒ですか？  ",
            "この端末の現在時刻を秒単位で教えてください。",
            "今の時刻を短く丁寧に教えて",
        )) {
            assertEquals(
                "端末の現在日時（実測）: 2026年11月16日（月曜日）23時23分17秒（Asia/Tokyo、UTC+09:00）\n\n$request",
                localPromptWithDeviceTime(request, clock),
            )
        }
    }

    @Test
    fun `uses the configured zone and accounts for daylight saving time`() {
        val request = "  今、スマホで何時か教えてください。 \n"
        val instant = "2026-07-01T12:34:56.987Z"
        val westCoast = localPromptWithDeviceTime(request, clock(instant, "America/Los_Angeles"))
        val tokyo = localPromptWithDeviceTime(request, clock(instant, "Asia/Tokyo"))
        val winter = localPromptWithDeviceTime(request, clock("2026-01-01T12:34:56Z", "America/Los_Angeles"))

        assertTrue(westCoast.contains("2026年7月1日（水曜日）5時34分56秒（America/Los_Angeles、UTC-07:00）"))
        assertTrue(tokyo.contains("2026年7月1日（水曜日）21時34分56秒（Asia/Tokyo、UTC+09:00）"))
        assertTrue(winter.contains("2026年1月1日（木曜日）4時34分56秒（America/Los_Angeles、UTC-08:00）"))
        assertTrue(westCoast.endsWith("\n\n$request"))
        assertTrue(tokyo.endsWith("\n\n$request"))
    }

    @Test
    fun `relative dates use the new local date just after midnight`() {
        val request = "明日は何曜日ですか？"
        val before = localPromptWithDeviceTime(request, clock("2026-12-31T14:59:59.999Z", "Asia/Tokyo"))
        val after = localPromptWithDeviceTime(request, clock("2026-12-31T15:00:00Z", "Asia/Tokyo"))

        assertTrue(before.contains("2026年12月31日（木曜日）23時59分59秒"))
        assertTrue(after.contains("2027年1月1日（金曜日）0時0分0秒"))
    }

    @Test
    fun `adds time context for Japanese and English temporal requests`() {
        val clock = clock("2026-07-01T12:34:56Z", "Asia/Tokyo")
        for (request in listOf(
            "現在時刻を教えてください",
            "何時ですか？",
            "端末本体の日付",
            "今日と明日の違いは？",
            "What's the current time?",
            "What day is it?",
            "Is the museum open tomorrow?",
            "What about next week?",
        )) {
            assertTrue(request, localPromptWithDeviceTime(request, clock).contains("21時34分56秒"))
        }
    }

    @Test
    fun `keeps unrelated prompts and longer words unchanged`() {
        val unreadableClock = object : Clock() {
            override fun getZone(): ZoneId = error("The device clock should not be used")
            override fun instant(): Instant = error("The device clock should not be used")
            override fun withZone(zone: ZoneId): Clock = error("The device clock should not be used")
        }
        for (request in listOf(
            "  こんばんは！\n",
            "時計の歴史を教えてください",
            "その作業は何時間かかりますか？",
            "あすかさんへのお礼状を書いて",
            "Tell me about Tomorrowland.",
            "Explain the current time complexity.",
            "Review getTodaysWeather()",
            "",
        )) {
            assertEquals(request, localPromptWithDeviceTime(request, unreadableClock))
        }
    }

    private fun clock(instant: String, zone: String): Clock =
        Clock.fixed(Instant.parse(instant), ZoneId.of(zone))
}
