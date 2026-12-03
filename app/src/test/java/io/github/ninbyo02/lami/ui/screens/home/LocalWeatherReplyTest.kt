package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class LocalWeatherReplyTest {
    private val forecast = LocalWeatherForecast(
        place = "東京地方",
        date = LocalDate.of(2026, 11, 18),
        timeZone = ZoneId.of("Asia/Tokyo"),
        conditions = "くもり 一時 雨",
        highCelsius = 18.0,
        lowCelsius = 9.0,
        maxPrecipitationPercent = null,
        dailyPrecipitationPercent = 70,
    )
    private val tomorrow = LocalWeatherRequest(place = "東京", dayOffset = 1)

    @Test
    fun `answers all requested data when the model invents a day part and skips temperatures`() {
        val report = forecast.copy(
            conditions = "晴れ 時々 くもり 明け方 まで 雨 所により 雷 を伴う",
            highCelsius = 21.0,
            dailyPrecipitationPercent = null,
            maxPrecipitationPercent = 70,
        )
        val prompt = "東京の明日の天気、最高・最低気温と降水確率を教えて。気温は℃で、友達に話すように答えて。"
        val reply = "東京の明日の天気ですね。\n\n11月18日（水）は、晴れてから時々雨が降り、夕方にかけては雷を伴う予報です。" +
            "最大降水確率は70%くらいみたいですよ。"
        val expected = "東京地方の11月18日は、「晴れ時々くもり、明け方まで雨、所により雷を伴う」の予報だよ。" +
            "最高気温は21℃、最低気温は9℃、最大降水確率は70%だよ。"

        assertEquals(expected, groundedLocalWeatherReply(reply, report, tomorrow, prompt))
    }

    @Test
    fun `keeps model wording with each verified marker included once`() {
        val prompt = "東京の明日の天気と最高気温は？"
        val polite = "[日付]の[地域]の天気は「[天気]」の見込みです。[最高気温]となる予報です。"
        val casual = "[地域]の[日付]は[天気]みたい。[最高気温]だよ。傘があると安心だね。"

        assertEquals(
            "11月18日の東京地方の天気は「くもり一時雨」の見込みです。最高気温は18℃となる予報です。",
            groundedLocalWeatherReply(polite, forecast, tomorrow, prompt),
        )
        assertEquals(
            "東京地方の11月18日は「くもり一時雨」みたい。最高気温は18℃だよ。傘があると安心だね。",
            groundedLocalWeatherReply(casual, forecast, tomorrow, prompt),
        )
    }

    @Test
    fun `keeps natural model text when facts are already accurate`() {
        val reply = "明日の東京は、くもり一時雨です。最高気温は18℃とのこと。傘もあると安心です。"

        assertEquals(reply, groundedLocalWeatherReply(reply, forecast, tomorrow, "東京の明日の天気と最高気温は？"))
    }

    @Test
    fun `does not release added timing or a negated forecast with valid markers`() {
        val expected = "東京地方の11月18日は、「くもり一時雨」の予報です。"
        val prompt = "明日の東京の天気は？"
        val additionalTiming = "[地域]の[日付]は[天気]です。夕方から降る予報です。"
        val negatedWeather = "[地域]の[日付]は[天気]ではありません。"
        val wrongDate = "11月19日の[地域]は[天気]です。"
        val wrongWeekday = "11月18日（火）の[地域]は[天気]です。"
        val wrongPlace = "大阪の[日付]は[天気]です。"

        listOf(additionalTiming, negatedWeather, wrongDate, wrongWeekday, wrongPlace).forEach { reply ->
            assertEquals(expected, groundedLocalWeatherReply(reply, forecast, tomorrow, prompt))
        }
    }

    @Test
    fun `renders only numbers available for the requested fields`() {
        val report = forecast.copy(lowCelsius = null)
        val prompt = "東京の明日の最高気温と最低気温を教えて。"
        val reply = "[地域]の[日付]は、[最高気温]、[最低気温]です。"
        val expected = "東京地方の11月18日は、最高気温は18℃です。\n\n最低気温は確認できませんでした。"

        assertEquals(expected, groundedLocalWeatherReply(reply, report, tomorrow, prompt))
    }

    @Test
    fun `corrects reported forecast values without replacing the answer`() {
        val reply = "東京地方の2026年11月18日（火曜日）の天気予報は、「くもり時雨」で、降水確率は70%となっています。" +
            "\n\n最高気温は8℃、最低気温は2℃が予想されています。"
        val expected = "東京地方の2026年11月18日（水曜日）の天気予報は、「くもり 一時 雨」で、降水確率は70%となっています。" +
            "\n\n最高気温は18℃、最低気温は9℃が予想されています。"

        assertEquals(expected, correctLocalWeatherReply(reply, forecast))
    }

    @Test
    fun `corrects the duration of rain in an unquoted forecast`() {
        val reply = "東京の天気は、一日を通して雨が予想されています。最高気温は18℃になる見込みです。"
        val expected = "東京の天気は、くもり一時雨が予想されています。最高気温は18℃になる見込みです。"
        val paraphrase = "東京の天気は、曇りで一時的に雨です。"

        assertEquals(expected, correctLocalWeatherReply(reply, forecast))
        assertEquals(paraphrase, correctLocalWeatherReply(paraphrase, forecast))
    }

    @Test
    fun `keeps the rain timing in a forecast phrased with the day as subject`() {
        val reply = "明日は曇りの雨が予想され、気温は最高18度、最低9度でしょう。"
        val expected = "明日はくもり一時雨が予想され、気温は最高18度、最低9度でしょう。"
        val advice = "明日は傘を持つと雨のときに安心です。"

        assertEquals(expected, correctLocalWeatherReply(reply, forecast))
        assertEquals(advice, correctLocalWeatherReply(advice, forecast))
    }

    @Test
    fun `uses the source timing in a sentence about a place on the forecast day`() {
        val reply = "明日の東京は、午前中に一時的な雨が予想され、日中は18度まで上がるでしょう。"
        val expected = "明日の東京は、くもり一時雨が予想され、日中は18度まで上がるでしょう。"
        val alternate = "明日、東京では午前中に一時的な雨が予想され、最高気温は18℃です。"
        val expectedAlternate = "明日、東京ではくもり一時雨が予想され、最高気温は18℃です。"
        val inventedMorning = "東京の明日の朝は、くもり一時雨となるでしょう。"

        assertEquals(expected, correctLocalWeatherReply(reply, forecast))
        assertEquals(expectedAlternate, correctLocalWeatherReply(alternate, forecast))
        assertEquals("東京の明日は、くもり一時雨となるでしょう。", correctLocalWeatherReply(inventedMorning, forecast))
    }

    @Test
    fun `removes a repeated weather timing clause while preserving the surrounding answer`() {
        val reply = "2026年11月18日（水曜日）の東京地方の天気予報は、「くもり 一時 雨」で「一時雨」の予報です。" +
            "折りたたみ傘があると安心です。"
        val expected = "2026年11月18日（水曜日）の東京地方の天気予報は、「くもり一時雨」です。" +
            "折りたたみ傘があると安心です。"

        assertEquals(expected, correctLocalWeatherReply(reply, forecast))
        assertEquals(expected, correctLocalWeatherReply(expected, forecast))
    }

    @Test
    fun `keeps distinct information mentioned after the main condition`() {
        val reply = "東京の天気は『くもり一時雨』で、『夕方から強風』の見込みです。"

        assertEquals(reply, correctLocalWeatherReply(reply, forecast))
    }

    @Test
    fun `recognizes fullwidth characters and identifies a maximum-only precipitation reading`() {
        val reply = "２０２６年１１月１８日(火)は、最高気温：８℃、最低気温は２度、降水確率は５０％です。"
        val expected = "２０２６年１１月１８日(水)は、最高気温：１８℃、最低気温は－３．５度、最大降水確率は７５％です。"
        val winterForecast = forecast.copy(lowCelsius = -3.5, dailyPrecipitationPercent = null, maxPrecipitationPercent = 75)

        assertEquals(expected, correctLocalWeatherReply(reply, winterForecast))
    }

    @Test
    fun `does not modify unrelated numbers other dates or fields unavailable in the forecast`() {
        val reply = "11月17日（火曜日）の記録と比較します。07時から、最高気温は12℃から16℃の範囲です。" +
            "最低気温は5℃、湿度は50%、荷物は2個です。"

        assertEquals(reply, correctLocalWeatherReply(reply, forecast.copy(lowCelsius = null)))
    }
}
