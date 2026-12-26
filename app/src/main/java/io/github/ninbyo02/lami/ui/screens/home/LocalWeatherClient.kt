package io.github.ninbyo02.lami.ui.screens.home

import java.io.IOException
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.CacheControl
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

internal const val LOCAL_WEATHER_SOURCE = "https://open-meteo.com/"

/** Daily values are dated in the forecast area's time zone. */
internal data class LocalWeatherForecast(
    val place: String,
    val date: LocalDate,
    val timeZone: ZoneId,
    val conditions: String?,
    val highCelsius: Double?,
    val lowCelsius: Double?,
    val maxPrecipitationPercent: Int?,
    val sourceLabel: String = "Open-Meteo",
    val sourceUrl: String = LOCAL_WEATHER_SOURCE,
    val dailyPrecipitationPercent: Int? = null,
    val issuedAt: OffsetDateTime? = null,
    val jmaReports: Set<LocalJmaForecastReport> = emptySet(),
) {
    fun toPromptFacts(): String = buildString {
        val weekday = date.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.JAPANESE)
        appendLine("${place}の${date.year}年${date.monthValue}月${date.dayOfMonth}日（$weekday、$timeZone）の予報")
        conditions?.let { appendLine("天気: ${if (sourceLabel == "気象庁") it.replace(" ", "") else it}") }
        highCelsius?.let { appendLine("最高気温: ${formatTemperature(it)}℃") }
        lowCelsius?.let { appendLine("最低気温: ${formatTemperature(it)}℃") }
        dailyPrecipitationPercent?.let { appendLine("降水確率: $it%") }
        maxPrecipitationPercent?.let { appendLine("最大降水確率: $it%") }
        append("出典: $sourceLabel ($sourceUrl)")
    }

    private fun formatTemperature(value: Double): String =
        if (value == value.toInt().toDouble()) value.toInt().toString() else value.toString()
}

internal object LocalWeatherClient {
    private val client = OkHttpClient.Builder()
        .callTimeout(4, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()
    private val jmaAreaLock = Mutex()
    private var jmaAreas: JSONObject? = null

    suspend fun forecastAround(location: LocalWeatherLocation, dayOffset: Int): LocalWeatherForecast? =
        forecastForJapaneseLocation(location.prefecture, location.city, dayOffset)
            ?: forecast(location.latitude, location.longitude, location.label, dayOffset)

    suspend fun forecast(place: String, dayOffset: Int): LocalWeatherForecast? {
        if (dayOffset !in 0..15) return null
        val label = place.validLocationLabel() ?: return null
        if (label.any { it.code > 127 } || japaneseWeatherCities.values.any { it.substringBefore(',').equals(label, true) }) {
            val area = loadJmaAreas()?.let { resolveJmaForecastArea(it, label) }
            if (area != null) return forecastJmaArea(area, dayOffset)
        }
        val search = localWeatherSearch(place) ?: return null
        val location = getJson(search.url)?.let { parseLocalWeatherPlace(it, search) } ?: return null
        return forecast(location.latitude, location.longitude, location.label, dayOffset)
    }

    suspend fun forecastForJapaneseLocation(prefecture: String?, city: String?, dayOffset: Int): LocalWeatherForecast? {
        if (dayOffset !in 0..6) return null
        val prefectureName = prefecture?.validLocationLabel()
        val cityName = city?.validLocationLabel()
        if (prefectureName == null && cityName == null) return null
        val areas = loadJmaAreas() ?: return null
        val qualifiedCity = cityName?.let { city ->
            prefectureName?.takeUnless { city.startsWith(it) }?.plus(city) ?: city
        }
        val area = qualifiedCity?.let { resolveJmaForecastArea(areas, it) }
            ?: prefectureName?.let { resolveJmaForecastArea(areas, it) }
            ?: return null
        return forecastJmaArea(area, dayOffset)
    }

    private suspend fun loadJmaAreas(): JSONObject? = jmaAreaLock.withLock {
        jmaAreas ?: getJson("https://www.jma.go.jp/bosai/common/const/area.json".toHttpUrl(), 524_288)
            ?.takeIf { it.has("offices") && it.has("class10s") }
            ?.also { jmaAreas = it }
    }

    private suspend fun forecastJmaArea(area: LocalJmaForecastArea, dayOffset: Int): LocalWeatherForecast? {
        if (dayOffset !in 0..6) return null
        val url = "https://www.jma.go.jp/bosai/forecast/data/forecast/${area.officeCode}.json".toHttpUrl()
        val body = getBody(url, 131_072, revalidate = true) ?: return null
        val forecasts = runCatching { JSONArray(body) }.getOrNull() ?: return null
        return parseLocalJmaForecast(forecasts, area, LocalDate.now(JMA_TIME_ZONE).plusDays(dayOffset.toLong()))
    }

    suspend fun forecast(latitude: Double, longitude: Double, label: String, dayOffset: Int): LocalWeatherForecast? {
        if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0 || dayOffset !in 0..15) return null
        val place = label.validLocationLabel() ?: return null
        val url = "https://api.open-meteo.com/v1/forecast".toHttpUrl().newBuilder()
            .addQueryParameter("latitude", latitude.toString())
            .addQueryParameter("longitude", longitude.toString())
            .addQueryParameter("daily", "weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max")
            .addQueryParameter("temperature_unit", "celsius")
            .addQueryParameter("timezone", "auto")
            .addQueryParameter("forecast_days", (dayOffset + 1).toString())
            .build()
        return getJson(url)?.let { parseLocalWeatherForecast(it, place, dayOffset) }
    }

    private suspend fun getJson(url: HttpUrl, maxBytes: Long = 32_768): JSONObject? =
        getBody(url, maxBytes)?.let { runCatching { JSONObject(it) }.getOrNull() }

    private suspend fun getBody(url: HttpUrl, maxBytes: Long, revalidate: Boolean = false): String? = suspendCancellableCoroutine { continuation ->
        val request = Request.Builder().url(url).header("Accept", "application/json")
        if (revalidate) request.cacheControl(CacheControl.FORCE_NETWORK)
        val call = client.newCall(request.build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resume(null)
            }

            override fun onResponse(call: Call, response: Response) {
                val bodyText = try {
                    response.use {
                        if (!it.isSuccessful) return@use null
                        val body = it.body ?: return@use null
                        val source = body.source()
                        if (source.request(maxBytes + 1)) return@use null
                        source.readUtf8()
                    }
                } catch (_: IOException) {
                    null
                }
                if (continuation.isActive) continuation.resume(bodyText)
            }
        })
    }
}

internal data class LocalWeatherSearch(val url: HttpUrl, val matchName: String, val japaneseCity: String?)

internal data class LocalWeatherPlace(val label: String, val latitude: Double, val longitude: Double)

internal fun localWeatherSearch(place: String): LocalWeatherSearch? {
    val input = place.validLocationLabel() ?: return null
    val alias = japaneseWeatherCities[input]
    val query = alias ?: input
    // GeoNames does not consistently match two-character Japanese city names to their major cities.
    val language = if (alias != null || query.all { it.code < 128 }) "en" else "ja"
    val name = query.substringBefore(',').trim()
    if (name.length < 2) return null
    val url = "https://geocoding-api.open-meteo.com/v1/search".toHttpUrl().newBuilder()
        .addQueryParameter("name", query)
        .addQueryParameter("count", "8")
        .addQueryParameter("language", language)
        .apply { if (alias != null) addQueryParameter("countryCode", "JP") }
        .build()
    return LocalWeatherSearch(url, name, input.takeIf { alias != null })
}

internal fun parseLocalWeatherPlace(json: JSONObject, search: LocalWeatherSearch): LocalWeatherPlace? {
    if (json.optBoolean("error")) return null
    val rows = json.optJSONArray("results") ?: return null
    val matches = (0 until rows.length()).mapNotNull { index ->
        val row = rows.optJSONObject(index) ?: return@mapNotNull null
        val kind = row.optString("feature_code")
        if (!kind.startsWith("PPL")) return@mapNotNull null
        if (search.japaneseCity != null &&
            (row.optString("country_code") != "JP" || kind !in setOf("PPLA", "PPLC", "PPLX"))
        ) return@mapNotNull null
        val name = (row.opt("name") as? String)?.validLocationLabel() ?: return@mapNotNull null
        if (!name.equals(search.matchName, ignoreCase = true) &&
            (search.japaneseCity == null || !name.equals("${search.matchName} City", ignoreCase = true))
        ) return@mapNotNull null
        val latitude = (row.opt("latitude") as? Number)?.toDouble() ?: return@mapNotNull null
        val longitude = (row.opt("longitude") as? Number)?.toDouble() ?: return@mapNotNull null
        if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return@mapNotNull null
        val label = search.japaneseCity ?: listOfNotNull(
            name,
            (row.opt("admin1") as? String)?.validLocationLabel(),
            (row.opt("country") as? String)?.validLocationLabel(),
        ).distinct().joinToString("、")
        LocalWeatherPlace(label, latitude, longitude)
    }
    // A missing or ambiguous location is resolved by the user rather than ranking nearby names.
    return matches.distinct().singleOrNull()
}

internal fun parseLocalWeatherForecast(json: JSONObject, place: String, dayOffset: Int): LocalWeatherForecast? {
    if (json.optBoolean("error") || dayOffset !in 0..15) return null
    val timeZone = runCatching { ZoneId.of(json.getString("timezone")) }.getOrNull() ?: return null
    val daily = json.optJSONObject("daily") ?: return null
    val units = json.optJSONObject("daily_units") ?: return null
    val firstDay = daily.optJSONArray("time")?.localDate(0) ?: return null
    val date = daily.optJSONArray("time")?.localDate(dayOffset) ?: return null
    if (date != firstDay.plusDays(dayOffset.toLong())) return null

    fun reading(key: String, unit: String): Double? =
        if (units.opt(key) == unit) {
            (daily.optJSONArray(key)?.opt(dayOffset) as? Number)?.toDouble()?.takeIf(Double::isFinite)
        } else null

    val conditions = reading("weather_code", "wmo code")?.let { code ->
        code.toInt().takeIf { code == it.toDouble() }?.let(::localWeatherConditions)
    }
    val high = reading("temperature_2m_max", "°C")?.takeIf { it in -100.0..100.0 }
    val low = reading("temperature_2m_min", "°C")?.takeIf { it in -100.0..100.0 }
    val precipitation = reading("precipitation_probability_max", "%")?.let { value ->
        value.toInt().takeIf { it in 0..100 && value == it.toDouble() }
    }
    if (conditions == null && high == null && low == null && precipitation == null) return null
    return LocalWeatherForecast(place, date, timeZone, conditions, high, low, precipitation)
}

private fun JSONArray.localDate(index: Int): LocalDate? =
    (opt(index) as? String)?.takeIf { it.length == 10 }?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

internal fun String.validLocationLabel(): String? = trim().takeIf { value ->
    value.length in 1..100 && value.all { it.isLetterOrDigit() || it in " ・、,.'’-‐-" }
}

private fun localWeatherConditions(code: Int): String? = when (code) {
    0 -> "快晴"
    1 -> "晴れ"
    2 -> "時々くもり"
    3 -> "くもり"
    45, 48 -> "霧"
    51, 53, 55 -> "霧雨"
    56, 57 -> "凍る霧雨"
    61, 80 -> "弱い雨"
    63, 81 -> "雨"
    65, 82 -> "強い雨"
    66, 67 -> "凍雨"
    71, 85 -> "弱い雪"
    73, 77 -> "雪"
    75, 86 -> "強い雪"
    95 -> "雷雨"
    96, 99 -> "ひょうを伴う雷雨"
    else -> null
}

private val japaneseWeatherCities = mapOf(
    "東京" to "Tokyo", "東京都" to "Tokyo",
    "横浜" to "Yokohama, Kanagawa", "横浜市" to "Yokohama, Kanagawa",
    "大阪" to "Osaka, Osaka", "大阪市" to "Osaka, Osaka",
    "札幌" to "Sapporo", "札幌市" to "Sapporo",
    "京都" to "Kyoto", "京都市" to "Kyoto",
    "福岡" to "Fukuoka, Fukuoka", "福岡市" to "Fukuoka, Fukuoka",
    "名古屋" to "Nagoya, Aichi", "名古屋市" to "Nagoya, Aichi",
    "仙台" to "Sendai, Miyagi", "仙台市" to "Sendai, Miyagi",
    "神戸" to "Kobe, Hyōgo", "神戸市" to "Kobe, Hyōgo",
    "広島" to "Hiroshima, Hiroshima", "広島市" to "Hiroshima, Hiroshima",
    "さいたま" to "Saitama, Saitama", "さいたま市" to "Saitama, Saitama",
    "千葉" to "Chiba", "千葉市" to "Chiba",
    "那覇" to "Naha, Okinawa", "那覇市" to "Naha, Okinawa",
    "新潟" to "Niigata", "新潟市" to "Niigata",
    "奈良" to "Nara, Nara", "奈良市" to "Nara, Nara",
    "金沢" to "Kanazawa, Ishikawa", "金沢市" to "Kanazawa, Ishikawa",
    "熊本" to "Kumamoto, Kumamoto", "熊本市" to "Kumamoto, Kumamoto",
    "渋谷区" to "Shibuya, Tokyo", "世田谷区" to "Setagaya, Tokyo",
    "新宿区" to "Shinjuku, Tokyo", "千代田区" to "Chiyoda, Tokyo",
    "練馬区" to "Nerima, Tokyo",
)
