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
        val issuedAt = OffsetDateTime.parse("2026-11-17T17:00:00+09:00")
        val checkedAt = Instant.parse("2026-11-17T08:06:00Z")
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
            issuedAt = issuedAt,
            jmaReports = setOf(LocalJmaForecastReport(issuedAt, weekly = false)),
        )
        val weather = LocalWeatherContext(LocalWeatherRequest("東京", 1), "東京の明日の天気は？", now = { checkedAt }) {
            lookups++
            yield()
            LocalWeatherToolResult.Success(forecast)
        }
        val firstPrompt = async { weather.addToPrompt("東京の明日の天気は？") }
        val retryPrompt = async { weather.addToPrompt("友達に話すように答えて") }

        val promptWithForecast = firstPrompt.await()
        assertTrue(promptWithForecast.contains("くもり一時雨"))
        assertTrue(promptWithForecast.contains("今回の予報の出典は気象庁です。"))
        assertTrue(promptWithForecast.contains("今回の予報の発表時刻は2026年11月17日17時00分です。"))
        assertFalse(promptWithForecast.contains(forecast.sourceUrl))
        assertTrue(retryPrompt.await().endsWith("友達に話すように答えて"))
        assertEquals(1, lookups)
        val savedMemory = weather.turnMemory()?.encode()
        assertEquals(
            LocalWeatherTurnMemory("東京", forecast.date, forecast.timeZone, publicationTimes = listOf(issuedAt), checkedAt = checkedAt),
            decodeLocalWeatherMemory(savedMemory),
        )
        assertEquals("", weather.partialWeatherReply("明日は夕方から雨です。"))
        for (wording in listOf("[地域]の[日付]は[天気]だよ。", "[日付]の[地域]の天気は[天気]です。")) {
            val answer = weather.finalWeatherReply(wording)
            assertTrue(answer.substringBefore("\n\n").endsWith(wording.substringAfter("[天気]")))
            assertTrue(answer.contains("くもり一時雨"))
            assertFalse(answer.contains("[天気]"))
            assertTrue(answer.contains("発表時刻は2026年11月17日17時00分です。"))
            assertTrue(answer.contains("確認時刻は2026年11月17日17時06分です。"))
            assertFalse(answer.contains("最新"))
            assertTrue(answer.contains("出典: [気象庁]"))
        }
        val guess = weather.finalWeatherReply("[地域]の[日付]は[天気]です。古いデータかもしれません。")
        assertFalse(guess.contains("古いデータ"))
        assertTrue(guess.contains("くもり一時雨"))
    }

    @Test
    fun `a previous short term report is current overnight and expires after the morning update`() {
        val publication = OffsetDateTime.parse("2026-12-25T17:00:00+09:00")
        val shortTerm = LocalJmaForecastReport(publication, weekly = false)
        val weekly = LocalJmaForecastReport(publication, weekly = true)
        assertTrue(shortTerm.isCurrentAt(Instant.parse("2026-12-25T19:59:00Z")))
        assertTrue(shortTerm.isCurrentAt(Instant.parse("2026-12-25T20:03:00Z")))
        assertFalse(shortTerm.isCurrentAt(Instant.parse("2026-12-25T20:06:00Z")))
        assertTrue(weekly.isCurrentAt(Instant.parse("2026-12-25T20:06:00Z")))
        assertFalse(weekly.isCurrentAt(Instant.parse("2026-12-26T02:06:00Z")))
    }

    @Test
    fun `a stale forecast is qualified before the model reply even when part of it was updated`() = runBlocking {
        val issuedAt = OffsetDateTime.parse("2026-12-26T11:00:00+09:00")
        val latest = OffsetDateTime.parse("2026-12-26T17:00:00+09:00")
        val forecast = LocalWeatherForecast(
            "横浜市", LocalDate.of(2026, 12, 27), JMA_TIME_ZONE, "晴れ", 10.0, 2.0, null,
            sourceLabel = "気象庁", issuedAt = latest,
            jmaReports = setOf(LocalJmaForecastReport(issuedAt, false), LocalJmaForecastReport(latest, true)),
        )
        val weather = LocalWeatherContext(LocalWeatherRequest("横浜市", 1), "明日の天気は？",
            now = { Instant.parse("2026-12-26T08:06:00Z") }) { LocalWeatherToolResult.Success(forecast) }
        weather.note()
        val reply = weather.finalReply("[地域]の[日付]は[天気]です。")
        assertTrue(reply.startsWith("最新の予報かは確認できませんでした。"))
        assertTrue(reply.contains("11時00分、2026年12月26日17時00分"))
        assertTrue(reply.contains("確認時刻は2026年12月26日17時06分です。"))
    }

    @Test
    fun `failed refresh remembers the previous weather and a publication question does not fetch again`() = runBlocking {
        val previous = LocalWeatherTurnMemory(
            "東京", LocalDate.of(2026, 12, 26), JMA_TIME_ZONE,
            publicationTimes = listOf(OffsetDateTime.parse("2026-12-25T17:00:00+09:00")),
            checkedAt = Instant.parse("2026-12-25T10:00:00Z"),
        )
        val request = LocalWeatherRequest("東京", 0, previous.date, previousForecast = previous)
        val weather = LocalWeatherContext(request, "それ、最新？") { LocalWeatherToolResult.Unavailable }
        weather.note()
        assertTrue(checkNotNull(weather.knownFailureReply()).startsWith(
            "最新の予報は確認できませんでした。前の回答で使った予報は2026年12月25日17時00分発表です。"
        ))
        assertEquals(previous, weather.turnMemory())

        val publication = LocalWeatherContext(request.copy(publicationOnly = true), "その予報、何時発表？") {
            error("Publication details must come from the preceding forecast")
        }
        assertEquals(publication.note(), publication.finalReply("その情報は古いです。"))
        assertTrue(publication.note().contains("確認時刻は2026年12月25日19時00分"))
        assertEquals(previous.copy(publicationTimes = emptyList(), checkedAt = null),
            decodeLocalWeatherMemory("1|2026-12-26|Asia/Tokyo|5p2x5Lqs"))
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
