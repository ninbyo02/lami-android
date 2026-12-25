package io.github.ninbyo02.lami.ui.screens.home

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

internal val JMA_TIME_ZONE: ZoneId = ZoneId.of("Asia/Tokyo")
private val JMA_SHORT_TERM_HOURS = listOf(5, 11, 17)
private val JMA_WEEKLY_HOURS = listOf(11, 17)
private const val JMA_UPDATE_GRACE_MINUTES = 5L

internal data class LocalJmaForecastReport(val issuedAt: OffsetDateTime?, val weekly: Boolean) {
    fun isCurrentAt(checkedAt: Instant): Boolean {
        val publication = issuedAt?.toInstant() ?: return false
        val cutoff = checkedAt.atZone(JMA_TIME_ZONE).minusMinutes(JMA_UPDATE_GRACE_MINUTES)
        val hours = if (weekly) JMA_WEEKLY_HOURS else JMA_SHORT_TERM_HOURS
        val lastHour = hours.lastOrNull { !cutoff.toLocalTime().isBefore(LocalTime.of(it, 0)) }
        val date = if (lastHour == null) cutoff.toLocalDate().minusDays(1) else cutoff.toLocalDate()
        val expected = date.atTime(lastHour ?: hours.last(), 0).atZone(JMA_TIME_ZONE).toInstant()
        return !publication.isBefore(expected) && !publication.isAfter(checkedAt)
    }
}
private val jmaCityDistrictSuffixes = setOf("北部", "南部", "東部", "西部", "中部")
private val jmaEnglishDistrictPrefix = Regex("^(Northern|Southern|Eastern|Western|Central) ")

internal data class LocalJmaForecastArea(
    val officeCode: String,
    val regions: Set<String>,
    val label: String,
    val temperatureStation: String? = null,
)

/** Resolve JMA municipality, subarea or prefecture labels via the official area hierarchy. */
internal fun resolveJmaForecastArea(json: JSONObject, place: String): LocalJmaForecastArea? {
    val offices = json.optJSONObject("offices") ?: return null
    val regions = json.optJSONObject("class10s") ?: return null
    val subareas = json.optJSONObject("class15s") ?: return null
    val municipalities = json.optJSONObject("class20s") ?: return null
    val key = place.areaKey()
    if (key.isEmpty()) return null
    val wardCityKey = key.takeIf { it.endsWith("区") }?.substringBeforeLast('市', "")
        ?.takeIf(String::isNotBlank)?.plus("市")

    if (key in setOf("東京", "tokyo", "東京23区")) {
        val region = regions.optJSONObject("130010") ?: return null
        if (region.optString("parent") == "130000") {
            return LocalJmaForecastArea("130000", setOf("130010"), region.optString("name"), "東京")
        }
    }

    fun regionFor(code: String, label: String, temperatureStation: String? = null): LocalJmaForecastArea? {
        val office = regions.optJSONObject(code)?.optString("parent").orEmpty()
        if (!office.isJmaOfficeCode() || !offices.has(office)) return null
        return LocalJmaForecastArea(office, setOf(code), label, temperatureStation)
    }

    fun matchingMunicipalities(allowShortName: Boolean): List<LocalJmaForecastArea> = municipalities.keys().asSequence()
        .mapNotNull { id ->
            val row = municipalities.optJSONObject(id) ?: return@mapNotNull null
            val municipality = row.optString("name").takeIf(String::isNotBlank) ?: return@mapNotNull null
            val region = subareas.optJSONObject(row.optString("parent"))?.optString("parent") ?: return@mapNotNull null
            val office = regions.optJSONObject(region)?.optString("parent") ?: return@mapNotNull null
            val officeNode = offices.optJSONObject(office) ?: return@mapNotNull null
            val fullNames = listOf(municipality, row.optString("enName"), row.optString("kana")).map(String::areaKey)
            val prefectures = listOf(officeNode.optString("name"), officeNode.optString("enName")) + when {
                office.startsWith("01") -> listOf("北海道", "Hokkaido")
                office.startsWith("47") -> listOf("沖縄県", "Okinawa")
                else -> emptyList()
            }
            val designatedCity = municipality.takeIf {
                '市' in it && (it.endsWith("区") || it.substringAfterLast('市') in jmaCityDistrictSuffixes)
            }
                ?.substringBefore('市')?.plus("市")
            val englishName = row.optString("enName")
            val names = if (allowShortName) {
                fullNames + listOfNotNull(
                    municipality.removeSuffix("市").areaKey(),
                    designatedCity?.areaKey(),
                    designatedCity?.removeSuffix("市")?.areaKey(),
                    englishName.areaKey().removeSuffix("city"),
                    englishName.substringBefore(" City").replace(jmaEnglishDistrictPrefix, "").areaKey()
                        .takeIf { designatedCity != null && " City" in englishName },
                )
            } else fullNames
            val matches = names.any { name ->
                name.isNotEmpty() && (key == name || (allowShortName && wardCityKey == name) ||
                    prefectures.any { prefecture ->
                        val qualified = prefecture.areaKey() + name
                        key == qualified || (allowShortName && wardCityKey == qualified)
                    })
            }
            if (!matches) return@mapNotNull null
            val label = if (allowShortName) designatedCity ?: municipality else municipality
            regionFor(region, label, label.removeSuffix("市"))
        }.distinct().toList()

    val cityMatches = matchingMunicipalities(false).ifEmpty { matchingMunicipalities(true) }
    if (cityMatches.isNotEmpty()) {
        val first = cityMatches.first()
        if (cityMatches.any { it.officeCode != first.officeCode || it.label != first.label }) return null
        return first.copy(regions = cityMatches.flatMap { it.regions }.toSet())
    }

    val officeMatches = offices.keys().asSequence().mapNotNull { code ->
        val office = offices.optJSONObject(code) ?: return@mapNotNull null
        val label = office.optString("name")
        if (!code.isJmaOfficeCode() || (key != label.areaKey() && key != office.optString("enName").areaKey())) {
            return@mapNotNull null
        }
        val codes = office.optJSONArray("children")?.let { children ->
            (0 until children.length()).mapNotNull { index ->
                children.optString(index).takeIf { regions.optJSONObject(it)?.optString("parent") == code }
            }.toSet()
        }.orEmpty()
        if (codes.isEmpty()) return@mapNotNull null
        LocalJmaForecastArea(code, codes, label)
    }.take(2).toList()
    if (officeMatches.isNotEmpty()) return officeMatches.singleOrNull()

    return regions.keys().asSequence().mapNotNull { code ->
        val region = regions.optJSONObject(code) ?: return@mapNotNull null
        val name = region.optString("name")
        if (key == name.areaKey() || key == region.optString("enName").areaKey()) regionFor(code, name) else null
    }.take(2).toList().singleOrNull()
}

internal fun parseLocalJmaForecast(
    forecasts: JSONArray,
    area: LocalJmaForecastArea,
    date: LocalDate,
): LocalWeatherForecast? {
    val dailyConditions = linkedMapOf<String, Pair<String, String>>()
    val periodPrecipitation = mutableListOf<Int>()
    val reportsUsed = linkedSetOf<LocalJmaForecastReport>()
    val periodReports = linkedSetOf<LocalJmaForecastReport>()
    var dailyPrecipitation: Int? = null
    var dailyReport: LocalJmaForecastReport? = null
    var high: Double? = null
    var low: Double? = null

    for (forecast in forecasts.objects()) {
        val issuedAt = runCatching { OffsetDateTime.parse(forecast.getString("reportDatetime")) }.getOrNull()
        val publicationDate = issuedAt?.atZoneSameInstant(JMA_TIME_ZONE)?.toLocalDate()
        for (series in forecast.optJSONArray("timeSeries").objects()) {
            val time = series.optJSONArray("timeDefines") ?: continue
            val targetTimes = (0 until time.length()).mapNotNull { index ->
                runCatching { OffsetDateTime.parse(time.getString(index)).atZoneSameInstant(JMA_TIME_ZONE) }
                    .getOrNull()?.takeIf { it.toLocalDate() == date }?.let { index to it.hour }
            }
            for (row in series.optJSONArray("areas").objects()) {
                val report = LocalJmaForecastReport(
                    issuedAt, weekly = row.has("reliabilities") || row.has("tempsMin") || row.has("tempsMax"),
                )
                val place = row.optJSONObject("area") ?: continue
                val code = place.optString("code")
                val name = place.optString("name")
                if (code in area.regions) {
                    for ((index, _) in targetTimes) {
                        val description = row.optJSONArray("weathers")?.text(index)?.trim()
                            ?.replace('　', ' ')?.takeIf { it.length in 1..100 && it.none(Char::isISOControl) }
                            ?: row.optJSONArray("weatherCodes")?.text(index)?.toIntOrNull()?.let(::jmaWeatherDescription)
                        if (description != null && dailyConditions.putIfAbsent(code, name to description) == null) {
                            reportsUsed.add(report)
                        }
                        val precipitation = row.optJSONArray("pops")?.text(index)?.toIntOrNull()
                            ?.takeIf { it in 0..100 }
                        if (precipitation != null && area.regions.size == 1) {
                            if (row.has("reliabilities")) {
                                dailyPrecipitation = precipitation
                                dailyReport = report
                            } else {
                                periodPrecipitation.add(precipitation)
                                periodReports.add(report)
                            }
                        }
                    }
                }
                if (area.temperatureStation != null && name == area.temperatureStation) {
                    for ((index, _) in targetTimes) {
                        if (high == null) {
                            high = row.optJSONArray("tempsMax").temperature(index)
                            if (high != null) reportsUsed.add(report)
                        }
                        if (low == null) {
                            low = row.optJSONArray("tempsMin").temperature(index)
                            if (low != null) reportsUsed.add(report)
                        }
                    }
                    val shortTemperatures = row.optJSONArray("temps") ?: continue
                    for ((index, hour) in targetTimes) {
                        val temperature = shortTemperatures.temperature(index) ?: continue
                        // Tomorrow's midnight entry is the morning minimum. Today's report only provides a maximum.
                        if (low == null && hour == 0 && publicationDate?.isBefore(date) == true) {
                            low = temperature
                            reportsUsed.add(report)
                        }
                        if (high == null && hour == 9) {
                            high = temperature
                            reportsUsed.add(report)
                        }
                    }
                }
            }
        }
    }

    val conditions = if (area.regions.size == 1) {
        dailyConditions.values.singleOrNull()?.second
    } else {
        dailyConditions.values.joinToString("、") { (name, value) -> "$name: $value" }.takeIf(String::isNotBlank)
    }
    val dailyProbability = dailyPrecipitation.takeIf { area.regions.size == 1 }
    val maxPeriodProbability = periodPrecipitation.maxOrNull().takeIf { area.regions.size == 1 }
    val probability = dailyProbability ?: maxPeriodProbability
    if (conditions == null && high == null && low == null && probability == null) return null
    if (dailyReport != null) reportsUsed.add(dailyReport) else reportsUsed.addAll(periodReports)
    return LocalWeatherForecast(
        place = area.label,
        date = date,
        timeZone = JMA_TIME_ZONE,
        conditions = conditions,
        highCelsius = high,
        lowCelsius = low,
        maxPrecipitationPercent = maxPeriodProbability.takeIf { dailyProbability == null },
        sourceLabel = "気象庁",
        sourceUrl = "https://www.jma.go.jp/bosai/forecast/#area_type=offices&area_code=${area.officeCode}",
        dailyPrecipitationPercent = dailyProbability,
        issuedAt = reportsUsed.mapNotNull { it.issuedAt }.maxByOrNull(OffsetDateTime::toInstant),
        jmaReports = reportsUsed,
    )
}

private fun JSONArray?.objects(): Sequence<JSONObject> = sequence {
    val array = this@objects ?: return@sequence
    for (index in 0 until array.length()) {
        val entry = array.optJSONObject(index) ?: continue
        yield(entry)
    }
}

private fun JSONArray.text(index: Int): String? = when (val value = opt(index)) {
    is String -> value.takeIf(String::isNotBlank)
    is Number -> value.toString()
    else -> null
}

private fun JSONArray?.temperature(index: Int): Double? =
    this?.text(index)?.toDoubleOrNull()?.takeIf { it in -100.0..100.0 }

private fun String.areaKey(): String = filter { it.isLetterOrDigit() }.lowercase(Locale.ROOT)

private fun String.isJmaOfficeCode(): Boolean = length == 6 && all { it in '0'..'9' }

// Common weekly codes from the JMA forecast page. Short forecasts carry their full official text.
private fun jmaWeatherDescription(code: Int): String? = when (code) {
    100 -> "晴れ"
    101 -> "晴れ時々くもり"
    102 -> "晴れ一時雨"
    103 -> "晴れ時々雨"
    110 -> "晴れのちくもり"
    112 -> "晴れのち一時雨"
    200 -> "くもり"
    201 -> "くもり時々晴れ"
    202 -> "くもり一時雨"
    203 -> "くもり時々雨"
    204 -> "くもり一時雪"
    205 -> "くもり時々雪"
    210 -> "くもりのち晴れ"
    212 -> "くもりのち雨"
    300 -> "雨"
    301 -> "雨時々晴れ"
    302 -> "雨時々くもり"
    303 -> "雨時々雪"
    400 -> "雪"
    401 -> "雪時々晴れ"
    402 -> "雪時々くもり"
    403 -> "雪時々雨"
    else -> null
}
