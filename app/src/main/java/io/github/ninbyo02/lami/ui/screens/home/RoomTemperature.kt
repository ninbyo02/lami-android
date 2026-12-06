package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import io.github.ninbyo02.lami.infrared.NatureRemoRoomTemperature
import java.text.Normalizer
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

internal typealias RoomTemperatureReply = RoomSensorReply

/** Whole current-turn requests only; setpoints, quotations and mixed commands stay outside this tool. */
internal fun isRoomTemperatureRequest(text: String): Boolean {
    if (text.length !in 1..300) return false
    val phrase = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        .replace(Regex("\\s+"), "").trimEnd('。', '、', '!', '?')
        .removePrefix("ラミィ、").removePrefix("ラミィ,")
    val now = "(?:(?:今|いま|現在)(?:の)?[、,]?)?"
    val remo = "(?:natureremo|naturerimo|ネイチャーリモ|ネイチャーリモー|remo)"
    val request = "(?:(?:は|って)?何(?:度|°c)(?:ですか|でしょうか|かな|なの)?|(?:を)?(?:教えて(?:ください|下さい)?|知りたい(?:です)?|確認して(?:ください|下さい)?)|は?)"
    return Regex("^$now(?:$remo(?:の|から|で))?(?:室温|部屋の温度|室内の温度)$request$").matches(phrase) ||
        Regex("^$now$remo(?:の|から|で)(?:温度|室温)$request$").matches(phrase)
}

internal suspend fun readNatureRemoRoomTemperature(context: Context): RoomTemperatureReply =
    readNatureRemoRoomSensor(context, "室温", { client, token, ids -> client.roomTemperatures(token, ids) }) { readings, now ->
        roomTemperatureReply(readings, now)
    }

internal fun roomTemperatureReply(readings: List<NatureRemoRoomTemperature>, now: Instant,
    zone: ZoneId = ZoneId.systemDefault(),
): RoomTemperatureReply = roomSensorReply(readings.map { RoomSensorDisplayReading(it.deviceName, it.celsius, it.updatedAt) },
    "室温", now, zone) { String.format(Locale.JAPAN, "%.1f℃", it) }
