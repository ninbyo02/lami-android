package io.github.ninbyo02.lami.ui.screens.home

import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.Base64

internal fun LocalWeatherTurnMemory.encode(): String {
    val location = if (awaitingPlace) "" else Base64.getUrlEncoder().withoutPadding()
        .encodeToString(requireNotNull(place).toByteArray(Charsets.UTF_8))
    val times = publicationTimes.joinToString(",")
    return "2|$date|${timeZone.id}|$location|$times|${checkedAt?.toString().orEmpty()}"
}

internal fun decodeLocalWeatherMemory(value: String?): LocalWeatherTurnMemory? {
    if (value == null || value.length !in 1..512) return null
    val fields = value.split('|')
    val version = fields.first()
    if ((version != "1" || fields.size != 4) && (version != "2" || fields.size != 6)) return null
    return runCatching {
        val date = LocalDate.parse(fields[1])
        val zone = ZoneId.of(fields[2])
        val place = fields[3].takeIf(String::isNotEmpty)?.let {
            Base64.getUrlDecoder().decode(it).toString(Charsets.UTF_8)
        }
        if (place != null && (place.isBlank() || place.any(Char::isISOControl))) return null
        val times = fields.getOrNull(4)?.takeIf(String::isNotEmpty)?.split(',')
            ?.map(OffsetDateTime::parse).orEmpty()
        val checkedAt = fields.getOrNull(5)?.takeIf(String::isNotEmpty)?.let(Instant::parse)
        LocalWeatherTurnMemory(place, date, zone, awaitingPlace = place == null, publicationTimes = times, checkedAt = checkedAt)
    }.getOrNull()
}
