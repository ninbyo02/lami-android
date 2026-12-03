package io.github.ninbyo02.lami.ui.screens.home

import java.time.LocalDate
import java.time.ZoneId
import java.util.Base64

internal fun LocalWeatherTurnMemory.encode(): String {
    val location = if (awaitingPlace) "" else Base64.getUrlEncoder().withoutPadding()
        .encodeToString(requireNotNull(place).toByteArray(Charsets.UTF_8))
    return "1|$date|${timeZone.id}|$location"
}

internal fun decodeLocalWeatherMemory(value: String?): LocalWeatherTurnMemory? {
    if (value == null || value.length !in 1..512) return null
    val fields = value.split('|')
    if (fields.size != 4 || fields[0] != "1") return null
    return runCatching {
        val date = LocalDate.parse(fields[1])
        val zone = ZoneId.of(fields[2])
        val place = fields[3].takeIf(String::isNotEmpty)?.let {
            Base64.getUrlDecoder().decode(it).toString(Charsets.UTF_8)
        }
        if (place != null && (place.isBlank() || place.any(Char::isISOControl))) return null
        LocalWeatherTurnMemory(place, date, zone, awaitingPlace = place == null)
    }.getOrNull()
}
