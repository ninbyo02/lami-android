package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import io.github.ninbyo02.lami.infrared.NatureRemoRoomHumidity
import java.text.Normalizer
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

internal fun isRoomHumidityRequest(text: String): Boolean {
    if (text.length !in 1..300) return false
    val phrase = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        .replace(Regex("\\s+"), "").trimEnd('。', '、', '!', '?')
        .removePrefix("ラミィ、").removePrefix("ラミィ,")
    val now = "(?:(?:今|いま|現在)(?:の)?[、,]?)?"
    val remo = "(?:(?:natureremo|naturerimo|ネイチャーリモ|ネイチャーリモー|remo)(?:の|から|で))?"
    val metric = "(?:湿度|部屋の湿度|室内の湿度)"
    val request = "(?:(?:は|って)?(?:何%|何パーセント|どれくらい|どのくらい|いくつ)(?:ですか|でしょうか|かな|なの)?|(?:を)?(?:教えて(?:ください|下さい)?|知りたい(?:です)?|確認して(?:ください|下さい)?)|は?)"
    return Regex("^$now$remo$metric$request$").matches(phrase)
}

internal suspend fun readNatureRemoRoomHumidity(context: Context): RoomSensorReply =
    readNatureRemoRoomSensor(context, "湿度", { client, token, ids -> client.roomHumidities(token, ids) }) { readings, now ->
        roomHumidityReply(readings, now)
    }

internal fun roomHumidityReply(readings: List<NatureRemoRoomHumidity>, now: Instant,
    zone: ZoneId = ZoneId.systemDefault(),
): RoomSensorReply {
    if (readings.any { !it.relativeHumidity.isFinite() || it.relativeHumidity !in 0.0..100.0 })
        return RoomSensorReply("Nature Remoの有効な湿度データを取得できませんでした。", false)
    return roomSensorReply(readings.map { RoomSensorDisplayReading(it.deviceName, it.relativeHumidity, it.updatedAt) },
        "湿度", now, zone) { value ->
        (if (value % 1.0 == 0.0) value.toInt().toString() else String.format(Locale.JAPAN, "%.1f", value)) + "％"
    }
}
