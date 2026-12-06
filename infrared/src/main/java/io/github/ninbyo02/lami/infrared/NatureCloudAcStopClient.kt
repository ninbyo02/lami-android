package io.github.ninbyo02.lami.infrared

import java.io.IOException
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

class NatureCloudAcStopException(message: String, val httpStatus: Int? = null) : IOException(message)

data class NatureCloudAirConditioner(val id: String, val name: String, val remoteName: String?)

/** Latest sensor event, not an air-conditioner setpoint or a fresh measurement request. */
data class NatureRemoRoomTemperature(val deviceName: String, val celsius: Double, val updatedAt: Instant)
data class NatureRemoRoomHumidity(val deviceName: String, val relativeHumidity: Double, val updatedAt: Instant)

enum class NatureCloudAcFixedButton(internal val wireName: String, val label: String) {
    SWING("airdir-swing", "スイング"),
    TILT("airdir-tilt", "風向切替"),
}

/** Calls only the documented Nature Cloud API. Run these blocking calls on a worker. */
class NatureCloudAcStopClient internal constructor(private val httpClient: OkHttpClient) {
    constructor() : this(DEFAULT_HTTP_CLIENT)

    fun listAirConditioners(token: String): List<NatureCloudAirConditioner> =
        fetchAirConditioners(token).map { it.appliance }

    /** Two GETs only; resolve the explicitly linked appliances before reading their Remo sensors. */
    fun roomTemperatures(token: String, applianceIds: Set<String>): List<NatureRemoRoomTemperature> =
        roomSensorValues(token, applianceIds, RoomSensor.TEMPERATURE).map { NatureRemoRoomTemperature(it.name, it.value, it.updatedAt) }

    fun roomHumidities(token: String, applianceIds: Set<String>): List<NatureRemoRoomHumidity> =
        roomSensorValues(token, applianceIds, RoomSensor.HUMIDITY).map { NatureRemoRoomHumidity(it.name, it.value, it.updatedAt) }

    private fun roomSensorValues(token: String, applianceIds: Set<String>, sensor: RoomSensor): List<RoomSensorValue> {
        require(applianceIds.isNotEmpty() && applianceIds.size <= MAX_APPLIANCES)
        applianceIds.forEach(::validateNatureCloudApplianceId)
        val appliances = fetchAirConditioners(token, fresh = true)
        val remoteIds = applianceIds.map { id ->
            appliances.singleOrNull { it.appliance.id == id }?.remoteDeviceId
                ?: throw NatureCloudAcStopException("連携したエアコンのNature Remoを確認できませんでした。Nature Homeの登録を確認してください。")
        }.toSet()
        return execute(request(token, "devices").cacheControl(FRESH_READ).get().build(), "Nature Remoの${sensor.label}を取得できませんでした。") { response ->
            parseResponse("Nature Remoの${sensor.label}データを読み取れませんでした。") {
                val source = requireNotNull(response.body).source()
                require(!source.request(MAX_LIST_BYTES + 1L))
                val tokenizer = JSONTokener(source.readUtf8())
                val list = tokenizer.nextValue()
                require(tokenizer.nextClean() == '\u0000' && list is JSONArray && list.length() <= MAX_APPLIANCES)
                val devices = List(list.length()) { list.getJSONObject(it) }
                remoteIds.map { id ->
                    val device = devices.singleOrNull { it.opt("id") == id }
                        ?: throw NatureCloudAcStopException("連携したNature Remoのセンサー情報が見つかりませんでした。")
                    val event = device.optJSONObject("newest_events")?.optJSONObject(sensor.key)
                        ?: throw NatureCloudAcStopException("連携したNature Remoに${sensor.sensorName}センサーの記録がありません。")
                    val value = (event.get("val") as Number).toDouble().also {
                        require(it.isFinite() && (sensor != RoomSensor.HUMIDITY || it in 0.0..100.0))
                    }
                    val updated = (event.get("created_at") as String).also { require(it.length <= 64) }
                    RoomSensorValue(displayName(device, "name") ?: "Nature Remo", value, Instant.parse(updated))
                }
            }
        }
    }

    /** Fetch current preset parameters without sending. The returned action may send exactly once. */
    fun prepareStop(token: String, applianceId: String): () -> Unit {
        val registered = fetchAirConditioner(token, applianceId)
        val current = parseResponse { currentSettings(registered) }
        return prepareSend(token, applianceId, current, "power-off")
    }

    /** Prepare an exact operating state within the capabilities of the linked Nature Home preset. */
    fun prepareState(token: String, applianceId: String, state: ToshibaAcState): () -> Unit {
        if (!state.power) return prepareStop(token, applianceId)
        val registered = fetchAirConditioner(token, applianceId)
        val settings = parseResponse {
            val mode = when (state.mode) {
                ToshibaAcMode.COOL -> "cool"
                ToshibaAcMode.DRY -> "dry"
                ToshibaAcMode.HEAT -> "warm"
                ToshibaAcMode.AUTO -> "auto"
                ToshibaAcMode.FAN -> "blow"
            }
            val range = registered.aircon.optJSONObject("range")?.optJSONObject("modes")?.optJSONObject(mode)
                ?: unsupported(state.mode.label)
            val unit = setting(registered.aircon, "tempUnit")
            require(unit in listOf("", "c", "f"))
            if (state.mode != ToshibaAcMode.FAN && unit != "c") unsupported("摂氏の温度指定")
            val temperature = if (state.mode == ToshibaAcMode.FAN) "" else state.temperatureC.toString()
            val temperatureOption = options(range, "temp").firstOrNull {
                it == temperature || it == temperature.removeSuffix(".0")
            } ?: unsupported("指定温度")
            // The preset's five numbered speeds go from minimum to maximum airflow.
            val fan = state.fan.natureCloudLevel?.toString()
            val fanOptions = options(range, "vol")
            val volume = (if (fan == null) automaticOption(fanOptions) else fan.takeIf { it in fanOptions })
                ?: unsupported("${state.mode.label}の風量${state.fan.label}")
            val current = currentSettings(registered)
            AirConditionerSettings(temperatureOption, unit, mode, volume,
                directionOption(current.direction, options(range, "dir")),
                directionOption(current.horizontalDirection, options(range, "dirh")))
        }
        return prepareSend(token, applianceId, settings, "")
    }

    /** Prepare a preset button using the latest configured mode, temperature and airflow. */
    fun prepareFixedButton(token: String, applianceId: String, button: NatureCloudAcFixedButton): () -> Unit {
        val registered = fetchAirConditioner(token, applianceId)
        val current = parseResponse {
            val range = registered.aircon.optJSONObject("range") ?: unsupported(button.label)
            if (button.wireName !in options(range, "fixedButtons")) unsupported(button.label)
            currentSettings(registered)
        }
        return prepareSend(token, applianceId, current, button.wireName)
    }

    private fun prepareSend(token: String, applianceId: String, settings: AirConditionerSettings, button: String): () -> Unit {
        val form = FormBody.Builder()
            .add("temperature", settings.temperature)
            .add("temperature_unit", settings.temperatureUnit)
            .add("operation_mode", settings.mode)
            .add("air_volume", settings.volume)
            .add("air_direction", settings.direction)
            .add("air_direction_h", settings.horizontalDirection)
            .add("button", button)
            .build()
        val request = request(token, "appliances", applianceId, "aircon_settings")
            .post(SingleSendForm(form)).build()
        val used = AtomicBoolean(false)
        return {
            if (!used.compareAndSet(false, true)) {
                throw NatureCloudAcStopException("この操作要求は処理済みです。")
            }
            execute(request, "Nature Cloudの操作要求の結果を確認できませんでした。") { }
        }
    }

    private fun fetchAirConditioner(token: String, applianceId: String): RegisteredAirConditioner {
        validateNatureCloudApplianceId(applianceId)
        return fetchAirConditioners(token).singleOrNull { it.appliance.id == applianceId }
            ?: throw NatureCloudAcStopException("連携したエアコンを取得できませんでした。Nature Homeの登録を確認してください。")
    }

    private fun fetchAirConditioners(token: String, fresh: Boolean = false): List<RegisteredAirConditioner> = execute(
        request(token, "appliances").apply { if (fresh) cacheControl(FRESH_READ) }.get().build(), "Nature Cloudの家電一覧を取得できませんでした。",
    ) { response ->
        parseResponse {
            val body = requireNotNull(response.body)
            val source = body.source()
            require(!source.request(MAX_LIST_BYTES + 1L))
            val tokenizer = JSONTokener(source.readUtf8())
            val list = tokenizer.nextValue()
            // The official spec permits a null response when the account has no appliances.
            require(tokenizer.nextClean() == '\u0000')
            if (list == JSONObject.NULL) return@parseResponse emptyList()
            require(list is JSONArray && list.length() <= MAX_APPLIANCES)
            val ids = mutableSetOf<String>()
            buildList {
                repeat(list.length()) { index ->
                    val entry = list.getJSONObject(index)
                    val remote = entry.optJSONObject("device")
                    val aircon = entry.optJSONObject("aircon")
                    if (entry.opt("type") != "AC" || aircon == null ||
                        remote == null || (remote.opt("id") as? String).isNullOrBlank()) return@repeat
                    val id = entry.get("id") as String
                    require(isNatureCloudApplianceId(id) && ids.add(id))
                    val name = displayName(entry, "nickname") ?: "エアコン"
                    add(RegisteredAirConditioner(NatureCloudAirConditioner(id, name, displayName(remote, "name")),
                        entry.optJSONObject("settings"), aircon, remote.getString("id")))
                }
            }
        }
    }

    private fun request(token: String, vararg path: String): Request.Builder {
        validateNatureCloudToken(token)
        val url = API_ORIGIN.newBuilder().addPathSegment("1")
        path.forEach { url.addPathSegment(it) }
        return Request.Builder().url(url.build())
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
    }

    private fun <T> execute(request: Request, connectionError: String, read: (Response) -> T): T = try {
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val message = when (response.code) {
                    401, 403 -> "Nature Cloudの認証または操作権限を確認してください。"
                    429 -> "Nature Cloudの利用回数の上限に達しました。時間をおいてください。"
                    else -> "Nature Cloudが要求を受け付けませんでした。"
                }
                throw NatureCloudAcStopException(message, response.code)
            }
            read(response)
        }
    } catch (error: NatureCloudAcStopException) {
        throw error
    } catch (_: IOException) {
        throw NatureCloudAcStopException(connectionError)
    }

    private fun <T> parseResponse(message: String = "Nature Cloudのエアコン情報を読み取れませんでした。", read: () -> T): T = try {
        read()
    } catch (error: IOException) {
        throw error
    } catch (_: Exception) {
        throw NatureCloudAcStopException(message)
    }

    private fun currentSettings(registered: RegisteredAirConditioner): AirConditionerSettings {
        val settings = registered.settings
            ?: throw NatureCloudAcStopException("連携したエアコンの運転設定を取得できませんでした。Nature Homeの登録を確認してください。")
        val unit = setting(settings, "temp_unit")
        require(unit in listOf("", "c", "f"))
        return AirConditionerSettings(setting(settings, "temp"), unit,
            setting(settings, "mode").also { require(it.isNotBlank()) }, setting(settings, "vol"),
            setting(settings, "dir"), setting(settings, "dirh"))
    }

    private fun setting(settings: JSONObject, field: String): String = option(settings.get(field))

    private fun options(range: JSONObject, field: String): List<String> {
        if (range.isNull(field)) return emptyList()
        val values = range.getJSONArray(field)
        return List(values.length()) { option(values.get(it)) }
    }

    private fun option(value: Any): String = (value as String).also {
        require(it.length <= 64 && it.none { character -> character.isISOControl() })
    }

    private fun automaticOption(options: List<String>): String? = listOf("auto", "").firstOrNull { it in options }

    private fun directionOption(current: String, options: List<String>): String =
        current.takeIf { it in options } ?: automaticOption(options) ?: unsupported("現在の風向設定")

    private fun unsupported(setting: String): Nothing =
        throw NatureCloudAcStopException("連携したNature Homeのプリセットでは${setting}を指定できません。")

    private fun displayName(value: JSONObject, field: String): String? = (value.opt(field) as? String)
        ?.filterNot { it.isISOControl() }?.trim()?.take(120)?.takeIf { it.isNotEmpty() }

    private class RegisteredAirConditioner(
        val appliance: NatureCloudAirConditioner,
        val settings: JSONObject?,
        val aircon: JSONObject,
        val remoteDeviceId: String,
    )

    private enum class RoomSensor(val key: String, val label: String, val sensorName: String) {
        TEMPERATURE("te", "室温", "温度"), HUMIDITY("hu", "湿度", "湿度"),
    }

    private data class RoomSensorValue(val name: String, val value: Double, val updatedAt: Instant)

    private class AirConditionerSettings(
        val temperature: String,
        val temperatureUnit: String,
        val mode: String,
        val volume: String,
        val direction: String,
        val horizontalDirection: String,
    )

    /** OkHttp must not replay a physical operation even when a server requests a follow-up. */
    private class SingleSendForm(private val form: FormBody) : RequestBody() {
        override fun contentType() = form.contentType()
        override fun contentLength() = form.contentLength()
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) = form.writeTo(sink)
    }

    private companion object {
        val API_ORIGIN = "https://api.nature.global/".toHttpUrl()
        const val MAX_LIST_BYTES = 1024 * 1024L
        const val MAX_APPLIANCES = 256
        val FRESH_READ = CacheControl.Builder().noCache().noStore().build()
        val DEFAULT_HTTP_CLIENT = OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .callTimeout(10, TimeUnit.SECONDS).build()
    }
}

internal fun validateNatureCloudToken(token: String) {
    if (token.length !in 1..2048 || !NATURE_CLOUD_TOKEN.matches(token)) {
        throw NatureCloudAcStopException("Nature Cloudのアクセストークンの形式を確認してください。")
    }
}

internal fun validateNatureCloudApplianceId(applianceId: String) {
    if (!isNatureCloudApplianceId(applianceId)) {
        throw NatureCloudAcStopException("Nature CloudのエアコンIDの形式を確認してください。")
    }
}

private fun isNatureCloudApplianceId(value: String): Boolean = NATURE_CLOUD_ID.matches(value)
private val NATURE_CLOUD_TOKEN = Regex("[A-Za-z0-9._~+/-]+={0,16}")
private val NATURE_CLOUD_ID = Regex("[A-Za-z0-9_-]{1,128}")
