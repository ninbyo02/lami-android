package io.github.ninbyo02.lami.ui.screens.home

import java.time.LocalDate
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalWeatherContextTest {
    @Test
    fun `a turn shares the lookup and attaches publication facts to different model wordings`() = runBlocking {
        var lookups = 0
        val forecast = LocalWeatherForecast(
            place = "東京地方",
            date = LocalDate.of(2026, 11, 18),
            timeZone = ZoneId.of("Asia/Tokyo"),
            conditions = "くもり一時雨",
            highCelsius = 18.0,
            lowCelsius = 9.0,
            maxPrecipitationPercent = null,
            sourceLabel = "気象庁",
            sourceUrl = "https://www.jma.go.jp/bosai/forecast/",
            issuedAt = OffsetDateTime.parse("2026-11-16T17:00:00+09:00"),
        )
        val weather = LocalWeatherContext(LocalWeatherRequest("東京", 1), "東京の明日の天気は？") {
            lookups++
            yield()
            LocalWeatherToolResult.Success(forecast)
        }
        val firstPrompt = async { weather.addToPrompt("東京の明日の天気は？") }
        val retryPrompt = async { weather.addToPrompt("友達に話すように答えて") }

        val promptWithForecast = firstPrompt.await()
        assertTrue(promptWithForecast.contains("くもり一時雨"))
        assertTrue(promptWithForecast.contains("今回の予報の出典は気象庁です。"))
        assertTrue(promptWithForecast.contains("今回の予報の発表時刻は2026年11月16日17時00分です。"))
        assertFalse(promptWithForecast.contains(forecast.sourceUrl))
        assertTrue(retryPrompt.await().endsWith("友達に話すように答えて"))
        assertEquals(1, lookups)
        val savedMemory = weather.turnMemory()?.encode()
        assertEquals(LocalWeatherTurnMemory("東京", forecast.date, forecast.timeZone), decodeLocalWeatherMemory(savedMemory))
        assertEquals("", weather.partialWeatherReply("明日は夕方から雨です。"))
        for (wording in listOf("[地域]の[日付]は[天気]だよ。", "[日付]の[地域]の天気は[天気]です。")) {
            val answer = weather.finalWeatherReply(wording)
            assertTrue(answer.substringBefore("\n\n").endsWith(wording.substringAfter("[天気]")))
            assertTrue(answer.contains("くもり一時雨"))
            assertFalse(answer.contains("[天気]"))
            assertTrue(answer.contains("最新の発表は2026年11月16日17時00分です。"))
            assertTrue(answer.contains("出典: [気象庁]"))
        }
    }

    @Test
    fun `offline text is visible only after validation and never includes a model guess`() = runBlocking {
        val weather = LocalWeatherContext(LocalWeatherRequest("東京", 1), "明日の東京の天気は？") { LocalWeatherToolResult.Offline }
        val guess = "明日の東京は晴れで、降水確率は10%です。"

        assertTrue(weather.addToPrompt("明日の東京の天気は？").contains("オフライン"))
        assertNull(weather.turnMemory())
        assertEquals("", weather.partialWeatherReply(guess))
        assertEquals(weather.knownFailureReply(), weather.finalWeatherReply(guess))
        assertFalse(weather.finalWeatherReply(guess).contains("10%"))
        assertEquals(
            "取得状況　オフライン\n\nネットにつながったら、また聞いてね。",
            weather.finalWeatherReply("ネットにつながったら、また聞いてね。"),
        )
    }

    @Test
    fun `location clarification preserves the original calendar day after midnight`() = runBlocking {
        val zone = ZoneId.of("Asia/Tokyo")
        val context = LocalWeatherContext(
            LocalWeatherRequest(null, 1),
            "明日は傘いる？",
            receivedAt = Instant.parse("2026-11-17T14:59:00Z"),
            deviceTimeZone = zone,
        ) { LocalWeatherToolResult.NeedsLocation }

        assertTrue(context.note().contains("現在地"))
        val stored = decodeLocalWeatherMemory(context.turnMemory()?.encode())
        val date = LocalDate.of(2026, 11, 18)
        assertEquals(LocalWeatherTurnMemory(null, date, zone, awaitingPlace = true), stored)
        assertEquals(
            LocalWeatherRequest("長野", 0, targetDate = date),
            localWeatherFollowupRequest("長野で。", checkNotNull(stored), Instant.parse("2026-11-17T15:01:00Z")),
        )
    }
}
