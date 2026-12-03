package io.github.ninbyo02.lami.ui.screens.home

import java.time.LocalDate
import java.time.OffsetDateTime
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LocalWeatherClientTest {
    @Test
    fun resolvesGpsMunicipalityThroughJmaHierarchy() {
        val area = requireNotNull(resolveJmaForecastArea(areas(), "東京都千代田区"))

        assertEquals("130000", area.officeCode)
        assertEquals(setOf("130010"), area.regions)
        assertEquals("千代田区", area.label)
        assertNull(resolveJmaForecastArea(areas(), "神奈川県千代田区"))
    }

    @Test
    fun resolvesMunicipalityDistrictsAndRetainsPrefectureRegions() {
        val city = requireNotNull(resolveJmaForecastArea(areas(), "神奈川県横浜市"))
        val prefecture = requireNotNull(resolveJmaForecastArea(areas(), "神奈川県"))

        assertEquals("140000", city.officeCode)
        assertEquals(setOf("140010"), city.regions)
        assertEquals("横浜市", city.label)
        assertEquals(city, resolveJmaForecastArea(areas(), "横浜"))
        assertEquals(city, resolveJmaForecastArea(areas(), "Yokohama"))
        assertEquals(city, resolveJmaForecastArea(areas(), "神奈川県横浜市鶴見区"))
        assertEquals(setOf("140010"), resolveJmaForecastArea(areas(), "神奈川県川崎市")?.regions)
        assertEquals(setOf("140010"), resolveJmaForecastArea(areas(), "神奈川県川崎市川崎区")?.regions)
        assertEquals(setOf("140010", "140020"), prefecture.regions)
    }

    @Test
    fun matchesJapaneseDateAndRegionEvenWhenReportStartsYesterday() {
        val area = requireNotNull(resolveJmaForecastArea(areas(), "東京"))
        val forecast = requireNotNull(parseLocalJmaForecast(forecasts(), area, LocalDate.of(2026, 11, 18)))

        assertEquals(LocalDate.of(2026, 11, 18), forecast.date)
        assertEquals(JMA_TIME_ZONE, forecast.timeZone)
        assertEquals("晴れ 時々 くもり", forecast.conditions)
        assertEquals(30, forecast.maxPrecipitationPercent)
        assertEquals(17.0, forecast.highCelsius)
        assertEquals(9.0, forecast.lowCelsius)
        assertEquals(OffsetDateTime.parse("2026-11-16T17:00:00+09:00"), forecast.issuedAt)
        assertEquals("気象庁", forecast.sourceLabel)
        assertTrue(forecast.sourceUrl.endsWith("area_code=130000"))
        assertTrue(forecast.toPromptFacts().contains("2026年11月18日"))
        assertTrue(forecast.toPromptFacts().contains("天気: 晴れ時々くもり"))
    }

    @Test
    fun readsTomorrowShortTermTemperaturesAndKeepsTodayMinimumUnknown() {
        val area = requireNotNull(resolveJmaForecastArea(areas(), "東京"))
        val data = JSONArray("""
            [{"reportDatetime":"2026-11-17T11:00:00+09:00", "timeSeries":[{
              "timeDefines":["2026-11-17T00:00:00+09:00","2026-11-17T09:00:00+09:00",
                             "2026-11-18T00:00:00+09:00","2026-11-18T09:00:00+09:00"],
              "areas":[{"area":{"name":"東京", "code":"44132"}, "temps":["16","16","9","21"]}]
            }]},
            {"reportDatetime":"2026-11-17T11:00:00+09:00", "timeSeries":[{
              "timeDefines":["2026-11-18T00:00:00+09:00"],
              "areas":[{"area":{"name":"東京", "code":"44132"}, "tempsMin":["8"], "tempsMax":["20"]}]
            }]}]
        """.trimIndent())

        val today = requireNotNull(parseLocalJmaForecast(data, area, LocalDate.of(2026, 11, 17)))
        val tomorrow = requireNotNull(parseLocalJmaForecast(data, area, LocalDate.of(2026, 11, 18)))

        assertEquals(16.0, today.highCelsius)
        assertNull(today.lowCelsius)
        assertEquals(21.0, tomorrow.highCelsius)
        assertEquals(9.0, tomorrow.lowCelsius)
        assertEquals(OffsetDateTime.parse("2026-11-17T11:00:00+09:00"), tomorrow.issuedAt)
    }

    @Test
    fun omitsUnmatchedTemperatureStationAndMissingForecastDay() {
        val area = requireNotNull(resolveJmaForecastArea(areas(), "東京都千代田区"))
        val forecast = requireNotNull(parseLocalJmaForecast(forecasts(), area, LocalDate.of(2026, 11, 18)))

        assertNull(forecast.highCelsius)
        assertNull(forecast.lowCelsius)
        assertNull(parseLocalJmaForecast(forecasts(), area, LocalDate.of(2026, 11, 19)))
    }

    @Test
    fun usesDailyProbabilityWhenWeeklyRowMatchesTheSameRegionAndDate() {
        val area = requireNotNull(resolveJmaForecastArea(areas(), "東京"))
        val data = forecasts().put(JSONObject("""
            {"timeSeries":[{
              "timeDefines":["2026-11-18T00:00:00+09:00"],
              "areas":[
                {"area":{"name":"東京地方", "code":"130010"}, "weatherCodes":["202"], "pops":["70"], "reliabilities":[""]}
              ]
            }]}
        """.trimIndent()))
        val forecast = requireNotNull(parseLocalJmaForecast(data, area, LocalDate.of(2026, 11, 18)))

        assertEquals(70, forecast.dailyPrecipitationPercent)
        assertNull(forecast.maxPrecipitationPercent)
        assertTrue(forecast.toPromptFacts().contains("降水確率: 70%"))
    }

    @Test
    fun ignoresPublicationTimeFromReportsForOtherDatesAndRegions() {
        val area = requireNotNull(resolveJmaForecastArea(areas(), "東京"))
        val data = forecasts().put(JSONObject("""
            {"reportDatetime":"2026-11-17T11:00:00+09:00", "timeSeries":[{
              "timeDefines":["2026-11-18T00:00:00+09:00", "2026-11-19T00:00:00+09:00"],
              "areas":[
                {"area":{"name":"伊豆諸島北部", "code":"130020"}, "weathers":["雪", "雨"]},
                {"area":{"name":"東京地方", "code":"130010"}, "weathers":["", "雪"]}
              ]
            }]}
        """.trimIndent()))
        val forecast = requireNotNull(parseLocalJmaForecast(data, area, LocalDate.of(2026, 11, 18)))

        assertEquals(OffsetDateTime.parse("2026-11-16T17:00:00+09:00"), forecast.issuedAt)
    }

    @Test
    fun openMeteoLeavesPublicationTimeEmptyWhenOnlyForecastDatesAreSupplied() {
        val data = JSONObject("""
            {"timezone":"Europe/Paris", "generationtime_ms":0.2,
             "daily_units":{"weather_code":"wmo code"},
             "daily":{"time":["2026-11-17", "2026-11-18"], "weather_code":[0, 3]}}
        """.trimIndent())
        val forecast = requireNotNull(parseLocalWeatherForecast(data, "Paris", 1))

        assertEquals(LocalDate.of(2026, 11, 18), forecast.date)
        assertNull(forecast.issuedAt)
    }

    @Test
    fun rejectsAmbiguousPlacesFromOpenMeteoGeocoding() {
        val search = requireNotNull(localWeatherSearch("Springfield"))
        val results = JSONObject("""
            {"results": [
                {"name":"Springfield", "feature_code":"PPLA2", "latitude":39.8, "longitude":-89.6},
                {"name":"Springfield", "feature_code":"PPLA2", "latitude":37.2, "longitude":-93.3}
            ]}
        """.trimIndent())

        assertNull(parseLocalWeatherPlace(results, search))
        assertNull(parseLocalWeatherPlace(JSONObject("""{"error":true}"""), search))
    }

    private fun areas() = JSONObject("""
        {
          "offices": {
            "130000":{"name":"東京都", "enName":"Tokyo", "children":["130010", "130020"]},
            "140000":{"name":"神奈川県", "enName":"Kanagawa", "children":["140010", "140020"]}
          },
          "class10s": {
            "130010":{"name":"東京地方", "parent":"130000"},
            "130020":{"name":"伊豆諸島北部", "parent":"130000"},
            "140010":{"name":"東部", "parent":"140000"},
            "140020":{"name":"西部", "parent":"140000"}
          },
          "class15s": {
            "130011":{"name":"特別区", "parent":"130010"},
            "140011":{"name":"横浜・川崎", "parent":"140010"}
          },
          "class20s": {
            "1310100":{"name":"千代田区", "parent":"130011"},
            "1410011":{"name":"横浜市北部", "enName":"Northern Yokohama City", "parent":"140011"},
            "1410012":{"name":"横浜市南部", "enName":"Southern Yokohama City", "parent":"140011"},
            "1413000":{"name":"川崎市", "enName":"Kawasaki City", "parent":"140011"}
          }
        }
    """.trimIndent())

    private fun forecasts() = JSONArray("""
        [{"reportDatetime":"2026-11-16T17:00:00+09:00", "timeSeries":[
          {
            "timeDefines":["2026-11-16T17:00:00+09:00", "2026-11-17T00:00:00+09:00", "2026-11-18T00:00:00+09:00"],
            "areas":[
              {"area":{"name":"東京地方", "code":"130010"}, "weathers":["くもり", "雨", "晴れ　時々　くもり"]},
              {"area":{"name":"伊豆諸島北部", "code":"130020"}, "weathers":["晴れ", "雨", "雪"]}
            ]
          },
          {
            "timeDefines":["2026-11-17T18:00:00+09:00", "2026-11-18T00:00:00+09:00", "2026-11-18T06:00:00+09:00"],
            "areas":[
              {"area":{"name":"東京地方", "code":"130010"}, "pops":["80", "10", "30"]},
              {"area":{"name":"伊豆諸島北部", "code":"130020"}, "pops":["10", "90", "90"]}
            ]
          }
        ]}, {"reportDatetime":"2026-11-16T17:00:00+09:00", "timeSeries":[
          {
            "timeDefines":["2026-11-17T00:00:00+09:00", "2026-11-18T00:00:00+09:00"],
            "areas":[
              {"area":{"name":"東京", "code":"44132"}, "tempsMin":["20", "9"], "tempsMax":["22", "17"]},
              {"area":{"name":"大島", "code":"44172"}, "tempsMin":["20", "12"], "tempsMax":["22", "15"]}
            ]
          }
        ]}]
    """.trimIndent())
}
