package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.NatureCloudAcStopClient
import io.github.ninbyo02.lami.infrared.NatureCloudAcStopException
import io.github.ninbyo02.lami.infrared.NatureCloudAcStopStore
import io.github.ninbyo02.lami.infrared.RemoteModel
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class RoomSensorReply(val message: String, val success: Boolean)
internal data class RoomSensorDisplayReading(val deviceName: String, val value: Double, val updatedAt: Instant)

/** Read the exact retained account/device bindings; this service never writes or emits IR. */
internal suspend fun <T> readNatureRemoRoomSensor(
    context: Context,
    label: String,
    fetch: (NatureCloudAcStopClient, String, Set<String>) -> List<T>,
    format: (List<T>, Instant) -> RoomSensorReply,
): RoomSensorReply = withContext(Dispatchers.IO) {
    try {
        val app = context.applicationContext ?: context
        val devices = InfraredRemoteStore(app.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE))
        val store = NatureCloudAcStopStore(app)
        val registered = devices.load().filter {
            it.category == "エアコン" && it.remoteModelId == RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id
        }
        val bindings = registered.mapNotNull { device -> store.load(device.id)?.let { device.id to it } }.toMap()
        if (bindings.isEmpty()) return@withContext RoomSensorReply(
            "${label}を取得するには、家電リモコンの設定でエアコンをNature Homeに連携してください。", false)
        val client = NatureCloudAcStopClient()
        val readings = bindings.values.groupBy { it.token }.flatMap { (token, linked) ->
            fetch(client, token, linked.map { it.applianceId }.toSet())
        }
        val latest = devices.load().filter { it.id in bindings.keys }
        if (latest != registered.filter { it.id in bindings.keys } ||
            bindings.any { (id, binding) -> store.load(id)?.revision != binding.revision }) {
            return@withContext RoomSensorReply("取得中にNature Homeの連携設定が変わりました。もう一度${label}を尋ねてください。", false)
        }
        format(readings, Instant.now())
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: NatureCloudAcStopException) {
        RoomSensorReply("${label}を取得できませんでした。${error.message.orEmpty()}", false)
    } catch (_: Exception) {
        RoomSensorReply("${label}を取得できませんでした。通信とNature Homeの連携設定を確認してください。", false)
    }
}

internal fun roomSensorReply(
    readings: List<RoomSensorDisplayReading>, label: String, now: Instant, zone: ZoneId,
    formatValue: (Double) -> String,
): RoomSensorReply {
    if (readings.isEmpty() || readings.any { !it.value.isFinite() || it.updatedAt.isAfter(now.plusSeconds(300)) })
        return RoomSensorReply("Nature Remoの有効な${label}データを取得できませんでした。", false)
    val time = DateTimeFormatter.ofPattern("yyyy年M月d日 H時m分s秒", Locale.JAPAN).withZone(zone)
    return RoomSensorReply(readings.joinToString("\n\n") { reading ->
        val source = if (readings.size == 1) "Nature Remo" else "Nature Remo「${reading.deviceName}」"
        val old = reading.updatedAt.isBefore(now.minusSeconds(30 * 60))
        val warning = if (old) "更新が古いため、現在の${label}とは異なる可能性があります。" else ""
        "${source}の最新の記録では、${label}は${formatValue(reading.value)}です。$warning\n取得時刻：${time.format(now)}\nセンサー記録：${time.format(reading.updatedAt)}"
    }, true)
}
