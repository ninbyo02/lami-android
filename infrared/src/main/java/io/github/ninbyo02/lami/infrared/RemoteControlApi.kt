package io.github.ninbyo02.lami.infrared

import android.os.SystemClock
import io.github.ninbyo02.remotest.RemoErrorKind
import io.github.ninbyo02.remotest.RemoException
import io.github.ninbyo02.remotest.RemoSignal
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.floor

enum class RemoteControlStatus {
    OK, REJECTED, NOT_FOUND, CONFLICT, BUSY, INVALID_REQUEST, STORAGE_ERROR,
    TRANSMISSION_FAILED, INDETERMINATE,
}

enum class RemoteControlSemanticKind { UNKNOWN, FIXED_STATE, COMMAND, TOGGLE, CONFIGURATION }

data class RemoteControlSemantic(
    val kind: RemoteControlSemanticKind,
    val label: String? = null,
    val acState: ToshibaAcState? = null,
)

/** Catalogs expose identifiers and meaning, never raw waveforms or private TV credentials. */
data class RemoteControlActionInfo(
    val id: String,
    val name: String,
    val displayName: String,
    val deviceRevision: String,
    val canSend: Boolean,
    val reason: String?,
    val semantic: RemoteControlSemantic,
    val supportsRepeat: Boolean,
    val signalSource: IrSignalSource? = null,
)

data class RemoteControlDeviceInfo(
    val id: String,
    val name: String,
    val category: String,
    val remoteModelId: String?,
    val revision: String,
    val actions: List<RemoteControlActionInfo>,
    val supportsAcState: Boolean,
    val typedAcCapabilities: RemoteControlAcCapabilities? = null,
) {
    val typedAcOperationId: String? get() = if (supportsAcState) "set_ac_state" else null
}

data class RemoteControlAcCapabilities(
    val canSend: Boolean,
    val reason: String?,
    val minTemperatureHalfDegrees: Int = 34,
    val maxTemperatureHalfDegrees: Int = 60,
    val temperatureStepHalfDegrees: Int = 1,
    val modes: List<ToshibaAcMode> = ToshibaAcMode.values().toList(),
    val fans: List<ToshibaAcFan> = ToshibaAcFan.values().toList(),
    val forcedAutoFanModes: List<ToshibaAcMode> = listOf(ToshibaAcMode.DRY, ToshibaAcMode.AUTO),
    val fanModeHasNoTemperature: Boolean = true,
    val cloudLinked: Boolean = false,
)

data class RemoteControlCatalogResult(
    val devices: List<RemoteControlDeviceInfo>,
    val status: RemoteControlStatus = RemoteControlStatus.OK,
    val message: String = "登録した機器・操作を取得しました。",
) { val ok: Boolean get() = status == RemoteControlStatus.OK }

/**
 * emitted means the transmit port was invoked, including an uncertain/partially failed call.
 * It never proves optical output or appliance reception. INDETERMINATE must not be retried.
 * transmitSource identifies the source selected when the transmit port was invoked.
 * acState is the sent setting for a known AC state change.
 */
data class RemoteControlResult(
    val status: RemoteControlStatus,
    val message: String,
    val emitted: Boolean = false,
    val applianceStateConfirmed: Boolean = false,
    val replayed: Boolean = false,
    val stateWarning: String? = null,
    val historyWarning: String? = null,
    val transmitSource: InfraredTransmitSource? = null,
    val acState: ToshibaAcState? = null,
    val remoCloudAccepted: Boolean = false,
    val remoErrorKind: RemoErrorKind? = null,
) { val ok: Boolean get() = status == RemoteControlStatus.OK }

/** A device-bound Nature API route. Preparing it can read settings, but cannot send. */
class RemoteControlCloudAc(
    val revision: String,
    val prepareState: (ToshibaAcState) -> (() -> Unit),
    val prepareFixedButton: (NatureCloudAcFixedButton) -> (() -> Unit),
    /** Local temperature control retains this linked route for an explicit stop. */
    val compatibleStateIr: Boolean = false,
)

/** All callbacks are synchronous worker calls. No port accepts raw data from an agent. */
data class RemoteControlPorts(
    val loadDevices: () -> List<IrRemoteDevice>,
    val capabilities: () -> PhoneIrCapabilities,
    val transmit: (RemoSignal) -> Unit,
    val loadAcState: (String) -> ToshibaAcSavedState,
    val saveAcState: (String, ToshibaAcSavedState) -> Unit,
    val loadAcAuxState: (String) -> ToshibaAcAuxSavedState,
    val saveAcAuxState: (String, ToshibaAcAuxSavedState) -> Unit,
    val isRequestValid: () -> Boolean = { true },
    val transmitSnapshot: () -> InfraredTransmitSnapshot = { InfraredTransmitSnapshot() },
    val transmitRouted: ((InfraredTransmitSnapshot, RemoSignal) -> Unit)? = null,
    val cloudAc: (String) -> RemoteControlCloudAc? = { null },
    val prepareRemo: ((String, () -> Unit) -> Unit)? = null,
)

/**
 * Shared by UI and agent executors. Reservations use a separate short-lived monitor so a UI
 * voice/hold request never waits for blocking IR. Owners may keep a reservation across multiple
 * explicitly held frames, then release it on cancellation/lifecycle exit. The transmission lock
 * itself is also shared with the existing UI's dedicated configuration-send path.
 *
 * App-generated IDs include an elapsed-realtime timestamp and process nonce. Expired or
 * foreign-process IDs are always rejected, even after their memo is discarded. At most 4096
 * unexpired outcomes are retained for 15 minutes, including failures and uncertainty. Restart
 * invalidates old tokens rather than making a previously transmitted request eligible for another execution.
 * The clock must use elapsed-realtime milliseconds, including time spent in deep sleep.
 */
class RemoteControlCoordinator(private val clock: () -> Long = SystemClock::elapsedRealtime) {
    val transmissionLock = Any()
    private val monitor = Any()
    private var sessionOwner: Any? = null
    private var requestInFlight = false
    private val requests = LinkedHashMap<String, RequestRecord>()

    fun tryBeginExclusiveSession(owner: Any): Boolean = synchronized(monitor) {
        if (sessionOwner === owner) true
        else if (sessionOwner != null || requestInFlight) false
        else { sessionOwner = owner; true }
    }

    fun endExclusiveSession(owner: Any) = synchronized(monitor) {
        if (sessionOwner === owner) sessionOwner = null
    }

    internal fun beginRequest(): Boolean = synchronized(monitor) {
        if (sessionOwner != null || requestInFlight) false else { requestInFlight = true; true }
    }

    internal fun endRequest() = synchronized(monitor) { requestInFlight = false }

    internal fun claim(id: String, content: String): Claim = synchronized(monitor) {
        val now = clock()
        val parts = id.split(':')
        val timestamp = parts.getOrNull(0)?.toLongOrNull()
        if (parts.size != 3 || timestamp == null || timestamp < 0 ||
            parts[1] != RemoteControlRequestTokens.processNonce || !canonicalUuid(parts[2]))
            return@synchronized Claim(null, RemoteControlResult(RemoteControlStatus.INVALID_REQUEST,
                "アプリが発行したrequestIdを指定してください。"))
        if (timestamp > now || now - timestamp > REQUEST_TTL_MILLIS)
            return@synchronized Claim(null, RemoteControlResult(RemoteControlStatus.REJECTED,
                "この要求IDは有効期限外です。操作は再送していません。"))
        requests.entries.removeAll { now - it.value.timestamp > REQUEST_TTL_MILLIS }
        requests[id]?.let { previous ->
            return@synchronized Claim(null, if (previous.content != content)
                RemoteControlResult(RemoteControlStatus.CONFLICT, "同じrequestIdで異なる操作は実行できません。")
            else (previous.result ?: RemoteControlResult(RemoteControlStatus.INDETERMINATE,
                "この要求は処理中です。自動再送しないでください。", emitted = previous.transmitStarted)).copy(replayed = true))
        }
        if (requests.size >= 4096) return@synchronized Claim(null,
            RemoteControlResult(RemoteControlStatus.REJECTED, "短時間の要求数が上限に達しました。再送は行っていません。"))
        val record = RequestRecord(content, timestamp)
        requests[id] = record
        Claim(record, null)
    }

    internal fun started(record: RequestRecord, source: InfraredTransmitSource) = synchronized(monitor) {
        record.transmitSource = source
        record.transmitStarted = true
    }
    internal fun isWithinValidityWindow(record: RequestRecord): Boolean = synchronized(monitor) {
        val now = clock()
        now >= record.timestamp && now - record.timestamp <= REQUEST_TTL_MILLIS
    }
    internal fun complete(record: RequestRecord, result: RemoteControlResult) = synchronized(monitor) { record.result = result }
    internal class RequestRecord(val content: String, val timestamp: Long, var result: RemoteControlResult? = null) {
        var transmitStarted: Boolean = false
        var transmitSource: InfraredTransmitSource? = null
    }
    internal data class Claim(val record: RequestRecord?, val result: RemoteControlResult?)
    companion object {
        val shared = RemoteControlCoordinator()
        private const val REQUEST_TTL_MILLIS = 15 * 60 * 1000L
    }
}

/**
 * Generate once per explicit user operation; retain the same token across duplicate delivery.
 * Any supplied timestamp must use the coordinator's elapsed-realtime clock.
 */
fun newRemoteControlRequestId(nowMillis: Long = SystemClock.elapsedRealtime()): String {
    require(nowMillis >= 0)
    return "$nowMillis:${RemoteControlRequestTokens.processNonce}:${UUID.randomUUID()}"
}

private object RemoteControlRequestTokens { val processNonce = UUID.randomUUID().toString() }
private fun canonicalUuid(value: String): Boolean = try { UUID.fromString(value).toString() == value }
    catch (_: IllegalArgumentException) { false }

/** Revision covers all actions, settings and model/binding metadata; no raw payload is exposed. */
fun remoteControlDeviceRevision(device: IrRemoteDevice, snapshot: InfraredTransmitSnapshot = InfraredTransmitSnapshot(),
    cloudAcRevision: String? = null,
): String {
    // Preserve existing PHONE callers; a Remo destination is also part of the visible authority.
    val route = if (snapshot.source == InfraredTransmitSource.PHONE) ""
        else "\u0000${snapshot.source.name}\u0000${snapshot.remoEndpoint.orEmpty()}"
    val cloud = cloudAcRevision?.let { "\u0000nature-cloud-ac\u0000$it" }.orEmpty()
    val bytes = (InfraredRemoteJson.encode(listOf(device)) + route + cloud).toByteArray(Charsets.UTF_8)
    return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}

/** Synchronous worker API. This class owns no Activity, microphone, network listener or retry. */
class RemoteControlApi(
    private val ports: RemoteControlPorts,
    private val coordinator: RemoteControlCoordinator = RemoteControlCoordinator.shared,
) {
    fun deviceRevision(device: IrRemoteDevice, snapshot: InfraredTransmitSnapshot): String =
        remoteControlDeviceRevision(device, snapshot, cloudRevision(cloudAcBinding(device, snapshot)))

    fun isNatureCloudLinked(device: IrRemoteDevice, snapshot: InfraredTransmitSnapshot): Boolean =
        cloudAc(device, snapshot) != null

    fun catalog(): RemoteControlCatalogResult = catalogForSnapshot(null)

    /** Bind the catalog revision to the exact destination presented for confirmation. */
    fun catalog(expectedSnapshot: InfraredTransmitSnapshot): RemoteControlCatalogResult =
        catalogForSnapshot(expectedSnapshot)

    /** Expose only the registered receiver setup signal for this explicitly chosen channel. */
    fun catalogLightingChannelConfiguration(
        expectedSnapshot: InfraredTransmitSnapshot,
        expectedChannel: Int,
    ): RemoteControlCatalogResult = catalogForSnapshot(expectedSnapshot, expectedChannel)

    private fun catalogForSnapshot(
        expectedSnapshot: InfraredTransmitSnapshot?,
        expectedLightingChannel: Int? = null,
    ): RemoteControlCatalogResult = try {
        val devices = snapshotDevices()
        val snapshot = ports.transmitSnapshot()
        if (expectedSnapshot != null && snapshot != expectedSnapshot)
            fail(RemoteControlStatus.CONFLICT, "赤外線の送信元・接続先が変わりました。")
        val capabilities = effectiveCapabilities(snapshot)
        RemoteControlCatalogResult(devices.map { device ->
            val cloud = runCatching { cloudAcBinding(device, snapshot) }
            val cloudRoute = cloud.getOrNull()?.takeUnless { it.compatibleStateIr }
            val revision = remoteControlDeviceRevision(device, snapshot,
                if (cloud.isSuccess) cloudRevision(cloud.getOrNull()) else "unreadable")
            val stateProblem = if (cloud.isFailure) "Nature APIの連携設定を読み取れません。家電リモコンの設定を確認してください。"
                else if (isToshiba(device)) try { ports.loadAcState(device.id); null }
                catch (error: Exception) { "エアコンの保存設定を読み取れません。${detail(error)}" } else null
            val typedProblem = if (isToshiba(device) && cloudRoute == null) stateProblem ?: try {
                prepareInfraredTransmitSignal(IrRemoteAction("api-preview", "エアコン設定",
                    toshibaAcSignal(ToshibaAcState(power = true)), IrPlaybackMode.ORIGINAL), capabilities, snapshot)
                null
            } catch (error: Exception) { detail(error) } else stateProblem
            val typedCapabilities = if (isToshiba(device)) RemoteControlAcCapabilities(
                canSend = typedProblem == null,
                reason = typedProblem,
                minTemperatureHalfDegrees = if (cloudRoute != null) 32 else 34,
                temperatureStepHalfDegrees = if (cloudRoute != null) 2 else 1,
                cloudLinked = cloudRoute != null,
            ) else null
            RemoteControlDeviceInfo(device.id, device.name, device.category, device.remoteModelId, revision,
                device.actions.map { action ->
                    val problem = if (cloudRoute != null && expectedLightingChannel == null &&
                        knownToshibaState(device, action) != null) stateProblem
                        else actionProblem(device, action, capabilities, snapshot, expectedLightingChannel) ?: stateProblem
                    RemoteControlActionInfo(action.id, action.name,
                        learnedToshibaAcDisplayLabel(device, action) ?: action.name, revision,
                        problem == null, problem, semantic(device, action),
                        snapshot.source == InfraredTransmitSource.PHONE && repeatSupported(device, action), action.signalSource)
                }, isToshiba(device), typedCapabilities)
        })
    } catch (error: ApiFailure) {
        RemoteControlCatalogResult(emptyList(), error.status, error.message.orEmpty())
    } catch (error: Exception) {
        RemoteControlCatalogResult(emptyList(), RemoteControlStatus.STORAGE_ERROR,
            "機器・送信条件を読み取れませんでした。${detail(error)}")
    }

    fun press(deviceId: String, actionId: String, requestId: String, expectedRevision: String? = null): RemoteControlResult =
        pressRegistered(deviceId, actionId, requestId, expectedRevision, expectedLightingChannel = null)

    /** Use only after explicit confirmation in the channel setup flow. */
    fun pressLightingChannelConfiguration(
        deviceId: String,
        actionId: String,
        requestId: String,
        expectedRevision: String,
        expectedChannel: Int,
    ): RemoteControlResult = pressRegistered(deviceId, actionId, requestId, expectedRevision, expectedChannel)

    private fun pressRegistered(
        deviceId: String,
        actionId: String,
        requestId: String,
        expectedRevision: String?,
        expectedLightingChannel: Int?,
    ): RemoteControlResult = execute(
        requestId, "press\u0000$deviceId\u0000$actionId\u0000${expectedRevision.orEmpty()}\u0000${expectedLightingChannel ?: ""}",
    ) { record ->
            requireIdentifier(deviceId); requireIdentifier(actionId)
            val snapshot = ports.transmitSnapshot()
            val device = device(deviceId)
            checkRevision(device, expectedRevision, snapshot)
            val action = device.actions.singleOrNull { it.id == actionId }
                ?: fail(RemoteControlStatus.NOT_FOUND, "指定した操作が見つかりません。")
            val knownState = knownToshibaState(device, action)
            val cloud = if (knownState != null && expectedLightingChannel == null)
                cloudAc(device, snapshot, stopping = !knownState.power) else null
            val capabilities = effectiveCapabilities(snapshot)
            val signal = if (cloud == null) {
                actionProblem(device, action, capabilities, snapshot, expectedLightingChannel)
                    ?.let { fail(RemoteControlStatus.REJECTED, it) }
                prepareInfraredTransmitSignal(action, capabilities, snapshot)
            } else null
            synchronized(coordinator.transmissionLock) {
                validateCurrent(device, expectedRevision, snapshot)
                checkCapabilities(capabilities, snapshot)
                if (knownState != null) {
                    val previous = loadAc(device.id)
                    val requested = if (knownState.power) knownState else previous.desired.copy(power = false)
                    sendKnownState(device, requested, signal, previous, record, expectedRevision, snapshot, cloud)
                } else {
                    if (prepareInfraredConnection(record, snapshot)) validateCurrent(device, expectedRevision, snapshot)
                    var stateWarning: String? = null
                    if (isToshiba(device)) {
                        val previous = loadAc(device.id)
                        saveAc(device.id, previous.copy(desired = previous.desired.copy(power = false), lastSent = null))
                        stateWarning = "保存した信号を送信しました。本体の設定は読み取れないため、次の運転設定はモードを指定して送信してください。"
                    }
                    validateCurrent(device, expectedRevision, snapshot)
                    transmit(checkNotNull(signal), record, snapshot)
                    RemoteControlResult(RemoteControlStatus.OK, "送信処理が完了しました。家電の反応は未確認です。",
                        emitted = true, stateWarning = stateWarning, transmitSource = snapshot.source)
                }
            }
        }

    fun setAcState(deviceId: String, state: ToshibaAcState, requestId: String, expectedRevision: String? = null): RemoteControlResult =
        execute(requestId, "set_ac_state\u0000$deviceId\u0000$state\u0000${expectedRevision.orEmpty()}") { record ->
            requireIdentifier(deviceId)
            val snapshot = ports.transmitSnapshot()
            val device = device(deviceId)
            checkRevision(device, expectedRevision, snapshot)
            if (!isToshiba(device)) fail(RemoteControlStatus.REJECTED, "この機器の型番・種類には設定一式の操作を利用できません。")
            val normalized = normalizeToshibaAcState(state)
            if (normalized != state) fail(RemoteControlStatus.INVALID_REQUEST,
                "指定したモード・温度・風量の組み合わせには対応していません。除湿・自動は風量自動、送風は温度26.0℃で指定してください。")
            val cloud = cloudAc(device, snapshot, stopping = !normalized.power)
            val capabilities = effectiveCapabilities(snapshot)
            val signal = if (cloud == null) prepareAcSignal(normalized, capabilities, snapshot) else null
            synchronized(coordinator.transmissionLock) {
                validateCurrent(device, expectedRevision, snapshot)
                checkCapabilities(capabilities, snapshot)
                sendKnownState(device, normalized, signal, loadAc(device.id), record, expectedRevision, snapshot, cloud)
            }
        }

    /** Same mode change as the dedicated remote screen, using the saved temperature and fan. */
    fun setAcMode(deviceId: String, mode: ToshibaAcMode, requestId: String, expectedRevision: String): RemoteControlResult =
        changeAcOperation(deviceId, mode, requestId, expectedRevision)

    /** Sends the dedicated stop command and keeps the saved mode, temperature and fan. */
    fun stopAc(deviceId: String, requestId: String, expectedRevision: String): RemoteControlResult =
        changeAcOperation(deviceId, null, requestId, expectedRevision)

    private fun changeAcOperation(
        deviceId: String,
        mode: ToshibaAcMode?,
        requestId: String,
        expectedRevision: String,
    ): RemoteControlResult {
        val command = if (mode == null) "stop_ac\u0000$deviceId\u0000$expectedRevision"
            else "set_ac_mode\u0000$deviceId\u0000$mode\u0000$expectedRevision"
        return execute(requestId, command) { record ->
            requireIdentifier(deviceId)
            val snapshot = ports.transmitSnapshot()
            val device = device(deviceId)
            checkRevision(device, expectedRevision, snapshot)
            if (!isToshiba(device)) {
                val operation = if (mode == null) "停止" else "運転モード"
                fail(RemoteControlStatus.REJECTED, "この機器の型番・種類には${operation}の操作を利用できません。")
            }
            val cloud = cloudAc(device, snapshot, stopping = mode == null)
            val capabilities = effectiveCapabilities(snapshot)
            synchronized(coordinator.transmissionLock) {
                validateCurrent(device, expectedRevision, snapshot)
                checkCapabilities(capabilities, snapshot)
                val previous = loadAc(device.id)
                val state = if (mode == null) previous.desired.copy(power = false)
                    else normalizeToshibaAcState(previous.desired.copy(power = true, mode = mode))
                val signal = if (cloud == null) prepareAcSignal(state, capabilities, snapshot) else null
                sendKnownState(device, state, signal, previous, record, expectedRevision, snapshot, cloud)
            }
        }
    }

    /** Applies the requested fields under the send lock and checks [expectedMode] against the saved setting. */
    fun changeAcSettings(
        deviceId: String,
        requestId: String,
        expectedRevision: String,
        mode: ToshibaAcMode? = null,
        temperatureC: Double? = null,
        fan: ToshibaAcFan? = null,
        start: Boolean = false,
        temperatureStepHalfDegrees: Int = 0,
        fanStep: Int = 0,
        expectedMode: ToshibaAcMode? = null,
    ): RemoteControlResult = execute(
        requestId,
        listOf("change_ac_settings", deviceId, expectedRevision, mode, temperatureC, fan, start, temperatureStepHalfDegrees, fanStep, expectedMode)
            .joinToString("\u0000"),
    ) { record ->
        requireIdentifier(deviceId)
        require(temperatureStepHalfDegrees in -28..28 && (temperatureC == null || temperatureStepHalfDegrees == 0)) {
            "温度を指定するか、0.5〜14℃の変更幅を指定してください。"
        }
        require(fanStep in -4..4 && (fan == null || fanStep == 0)) {
            "風量を指定するか、1〜4段階の変更幅を指定してください。"
        }
        require(mode != null || temperatureC != null || fan != null || start || temperatureStepHalfDegrees != 0 || fanStep != 0) {
            "変更する運転設定を指定してください。"
        }
        val snapshot = ports.transmitSnapshot()
        val device = device(deviceId)
        checkRevision(device, expectedRevision, snapshot)
        if (!isToshiba(device)) fail(RemoteControlStatus.REJECTED, "この機器の型番・種類には設定一式の操作を利用できません。")
        val cloud = cloudAc(device, snapshot)
        synchronized(coordinator.transmissionLock) {
            validateCurrent(device, expectedRevision, snapshot)
            val previous = loadAc(deviceId)
            val desired = previous.desired
            if (expectedMode != null && desired.mode != expectedMode) {
                fail(RemoteControlStatus.CONFLICT,
                    "LAMIに保存されている運転モードは${desired.mode.label}です。${expectedMode.label}に切り替えてから温度を変更してください。")
            }
            val targetMode = mode ?: desired.mode
            val adjustsTemperature = temperatureC != null || temperatureStepHalfDegrees != 0
            val adjustsFan = fan != null || fanStep != 0
            require(!adjustsTemperature || targetMode != ToshibaAcMode.FAN) { "送風では温度を指定できません。" }
            val adjustsManualFan = fanStep != 0 || (fan != null && fan != ToshibaAcFan.AUTO)
            require(!adjustsManualFan ||
                (targetMode != ToshibaAcMode.DRY && targetMode != ToshibaAcMode.AUTO)) {
                "除湿・自動運転では風量を自動に設定してください。"
            }
            val targetTemperature = temperatureC ?: when {
                cloud != null && temperatureStepHalfDegrees > 0 && temperatureStepHalfDegrees % 2 == 0 ->
                    floor(desired.temperatureC) + temperatureStepHalfDegrees / 2
                cloud != null && temperatureStepHalfDegrees < 0 && temperatureStepHalfDegrees % 2 == 0 ->
                    ceil(desired.temperatureC) + temperatureStepHalfDegrees / 2
                else -> desired.temperatureC + temperatureStepHalfDegrees / 2.0
            }
            require(!adjustsTemperature || if (cloud != null)
                targetTemperature in 16.0..30.0 && targetTemperature % 1.0 == 0.0
                else targetTemperature in 17.0..30.0 && targetTemperature * 2.0 % 1.0 == 0.0) {
                if (cloud != null) "このNature Homeの操作方式は16〜30℃の1℃刻みです。0.5℃刻みは家電リモコンの連携設定で選べます。"
                else "温度は17.0〜30.0℃の0.5℃刻みで指定してください。"
            }
            val targetFan = if (fanStep == 0) fan ?: desired.fan else {
                val level = requireNotNull(desired.fan.natureCloudLevel) {
                    "LAMIの風量設定が自動です。風量を1〜5段階のいずれかで指定してください。"
                }
                val targetLevel = level + fanStep
                require(targetLevel in 1..5) { "風量は1〜5段階です。LAMIの風量設定は${level}段階目です。" }
                ToshibaAcFan.entries.single { it.natureCloudLevel == targetLevel }
            }
            val state = normalizeToshibaAcState(desired.copy(
                power = desired.power || start || mode != null,
                mode = targetMode,
                temperatureC = targetTemperature,
                fan = targetFan,
            ))
            if (state.power) {
                val restoresSavedState = start && mode == null && !adjustsTemperature && !adjustsFan
                // Starting with settings and changing multiple fields can use the same exact
                // preset request as power-on. Half-degree states keep their precise IR encoding.
                val preferCloud = (start || mode != null || (adjustsTemperature && adjustsFan)) &&
                    state.temperatureHalfDegrees % 2 == 0
                val selectedCloud = if (preferCloud) cloudAc(device, snapshot, preferCloud = true) else cloud
                sendKnownState(device, state, null, previous, record, expectedRevision, snapshot, selectedCloud,
                    preferCloud = preferCloud,
                    allowCompatibleFallback = selectedCloud?.compatibleStateIr == true && !restoresSavedState &&
                        state.temperatureC >= 17.0)
            } else {
                checkCloudAc(device, snapshot, cloud)
                saveAc(deviceId, previous.copy(desired = state))
                RemoteControlResult(RemoteControlStatus.OK, "次の運転で使う設定を保存しました。", acState = state)
            }
        }
    }

    fun sendAcFixedButton(
        deviceId: String,
        button: NatureCloudAcFixedButton,
        requestId: String,
        expectedRevision: String,
    ): RemoteControlResult = execute(
        requestId, "ac_fixed_button\u0000$deviceId\u0000$button\u0000$expectedRevision",
    ) { record ->
        requireIdentifier(deviceId)
        val snapshot = ports.transmitSnapshot()
        val device = device(deviceId)
        checkRevision(device, expectedRevision, snapshot)
        val cloud = cloudAc(device, snapshot)
        synchronized(coordinator.transmissionLock) {
            validateCurrent(device, expectedRevision, snapshot)
            if (cloud == null) return@synchronized sendLocalAcFixedButton(device, button, record, expectedRevision, snapshot)
            val send = prepareCloud { cloud.prepareFixedButton(button) }
            validateCurrent(device, expectedRevision, snapshot)
            checkCloudAc(device, snapshot, cloud)
            checkTransmissionAllowed(record, snapshot)
            coordinator.started(record, snapshot.source)
            send()
            RemoteControlResult(RemoteControlStatus.OK, "Nature APIが${button.label}の送信要求を受け付けました。",
                emitted = true, transmitSource = snapshot.source, remoCloudAccepted = true)
        }
    }

    /** Local controls keep the requested half-degree setting; they never replay an old cloud state. */
    private fun sendLocalAcFixedButton(device: IrRemoteDevice, button: NatureCloudAcFixedButton,
        record: RemoteControlCoordinator.RequestRecord, expectedRevision: String, snapshot: InfraredTransmitSnapshot,
    ): RemoteControlResult {
        if (!isToshiba(device)) fail(RemoteControlStatus.REJECTED, "この機器には互換エアコン操作を利用できません。")
        val state = loadAc(device.id)
        require(state.desired.power) { "先に運転モードを指定してから、風向・スイングを操作してください。" }
        val capabilities = effectiveCapabilities(snapshot)
        val auxiliary = if (button == NatureCloudAcFixedButton.TILT) ports.loadAcAuxState(device.id) else null
        val direction = auxiliary?.let { nextToshibaAcDirection(it.direction) }
        val action = if (button == NatureCloudAcFixedButton.SWING) {
            boundToshibaAcSwingAction(device) ?: fail(RemoteControlStatus.REJECTED, "学習したスイングを家電リモコンで割り当ててください。")
        } else IrRemoteAction("api-direction", "風向", toshibaAcDirectionSignal(checkNotNull(direction)),
            IrPlaybackMode.ORIGINAL, signalSource = IrSignalSource.TOSHIBA_AC_COMPATIBLE)
        actionProblem(device, action, capabilities, snapshot)?.let { fail(RemoteControlStatus.REJECTED, it) }
        val signal = prepareInfraredTransmitSignal(action, capabilities, snapshot)
        prepareInfraredConnection(record, snapshot)
        validateCurrent(device, expectedRevision, snapshot)
        checkCapabilities(capabilities, snapshot)
        checkCloudAc(device, snapshot, null)
        if (loadAc(device.id) != state || (auxiliary != null && ports.loadAcAuxState(device.id) != auxiliary))
            fail(RemoteControlStatus.CONFLICT, "エアコンの設定が変わったため、送信しませんでした。")
        transmit(signal, record, snapshot)
        val warning = if (auxiliary == null) null else try {
            if (ports.loadAcAuxState(device.id) == auxiliary)
                ports.saveAcAuxState(device.id, auxiliary.copy(direction = direction, lastSentLabel = "風向：${direction?.label}"))
            else throw IllegalStateException()
            null
        } catch (_: Exception) { "送信処理は完了しましたが、風向の履歴を保存できませんでした。" }
        return RemoteControlResult(RemoteControlStatus.OK, "${button.label}の送信処理が完了しました。家電の反応は未確認です。",
            emitted = true, transmitSource = snapshot.source, acState = state.desired, historyWarning = warning)
    }

    private fun prepareAcSignal(
        state: ToshibaAcState,
        capabilities: PhoneIrCapabilities,
        snapshot: InfraredTransmitSnapshot,
    ): RemoSignal = prepareInfraredTransmitSignal(
        IrRemoteAction("api-preview", "エアコン設定", toshibaAcSignal(state),
            IrPlaybackMode.ORIGINAL, signalSource = IrSignalSource.TOSHIBA_AC_COMPATIBLE), capabilities, snapshot,
    )

    private fun sendKnownState(device: IrRemoteDevice, state: ToshibaAcState, signal: RemoSignal?,
        previous: ToshibaAcSavedState, record: RemoteControlCoordinator.RequestRecord, expectedRevision: String?,
        snapshot: InfraredTransmitSnapshot, cloud: RemoteControlCloudAc?, preferCloud: Boolean = false,
        allowCompatibleFallback: Boolean = false,
    ): RemoteControlResult {
        val sendCloud = cloud?.let {
            try {
                it.prepareState(state)
            } catch (error: NatureCloudAcStopException) {
                // Preparation only reads the preset. A failed POST must never lead to another send.
                if (!allowCompatibleFallback) fail(RemoteControlStatus.REJECTED, error.message.orEmpty())
                null
            }
        }
        val localSignal = if (sendCloud == null) signal ?: run {
            val capabilities = effectiveCapabilities(snapshot)
            val prepared = prepareAcSignal(state, capabilities, snapshot)
            checkCapabilities(capabilities, snapshot)
            prepared
        } else null
        if ((sendCloud == null && prepareInfraredConnection(record, snapshot)) || cloud != null) {
            validateCurrent(device, expectedRevision, snapshot)
            if (loadAc(device.id) != previous)
                fail(RemoteControlStatus.CONFLICT, "運転設定が変わったため、送信しませんでした。")
        }
        checkCloudAc(device, snapshot, cloud, stopping = !state.power, preferCloud = preferCloud)
        val saved = previous.copy(desired = state)
        saveAc(device.id, saved)
        validateCurrent(device, expectedRevision, snapshot)
        checkCloudAc(device, snapshot, cloud, stopping = !state.power, preferCloud = preferCloud)
        if (loadAc(device.id) != saved) fail(RemoteControlStatus.CONFLICT, "運転設定が変わったため、送信しませんでした。")
        if (sendCloud == null) {
            transmit(checkNotNull(localSignal), record, snapshot)
        } else {
            checkTransmissionAllowed(record, snapshot)
            coordinator.started(record, snapshot.source)
            sendCloud()
        }
        val warning = try {
            if (snapshotDevices().singleOrNull { it.id == device.id } != device || ports.transmitSnapshot() != snapshot ||
                cloudRevision(cloudAc(device, snapshot, stopping = !state.power, preferCloud = preferCloud)) != cloudRevision(cloud))
                "送信後に登録内容が変わったため、送信履歴を保存しませんでした。"
            else {
                val latest = ports.loadAcState(device.id)
                ports.saveAcState(device.id, latest.copy(lastSent = state))
                null
            }
        } catch (_: Exception) { "送信処理は完了しましたが、送信履歴を保存できませんでした。" }
        val message = if (sendCloud != null) "Nature APIが送信要求を受け付けました。"
            else "設定一式の送信処理が完了しました。家電の反応は未確認です。"
        return RemoteControlResult(RemoteControlStatus.OK, message, emitted = true,
            stateWarning = "通常設定の送信後に予約が保持されるかは確認できません。".takeIf { sendCloud == null },
            historyWarning = warning, transmitSource = snapshot.source, acState = state, remoCloudAccepted = sendCloud != null)
    }

    private fun prepareCloud(prepare: () -> (() -> Unit)): () -> Unit = try {
        prepare()
    } catch (error: NatureCloudAcStopException) {
        fail(RemoteControlStatus.REJECTED, error.message.orEmpty())
    }

    private fun execute(requestId: String, content: String,
        operation: (RemoteControlCoordinator.RequestRecord) -> RemoteControlResult): RemoteControlResult {
        if (!requestId.matches(Regex("[A-Za-z0-9._:-]{1,128}")))
            return RemoteControlResult(RemoteControlStatus.INVALID_REQUEST, "requestIdは128文字以内の識別子で指定してください。")
        val claim = try { coordinator.claim(requestId, content) } catch (_: Exception) {
            return RemoteControlResult(RemoteControlStatus.REJECTED, "要求IDの有効性を確認できないため、送信しませんでした。")
        }
        claim.result?.let { return it }
        val record = checkNotNull(claim.record)
        var acquired = false
        val result = try {
            valid()
            acquired = coordinator.beginRequest()
            if (!acquired) fail(RemoteControlStatus.BUSY, "音声入力・長押し・別の送信を処理中です。自動再送は行いません。")
            operation(record)
        } catch (error: ApiFailure) {
            RemoteControlResult(error.status, error.message.orEmpty(), emitted = record.transmitStarted)
        } catch (error: Exception) {
            RemoteControlResult(if (record.transmitStarted) RemoteControlStatus.INDETERMINATE else
                if (error is PhoneIrException) RemoteControlStatus.REJECTED else
                if (error is IllegalArgumentException) RemoteControlStatus.INVALID_REQUEST else RemoteControlStatus.STORAGE_ERROR,
                if (record.transmitStarted) unconfirmedSendMessage(error)
                else "操作を実行できませんでした。${detail(error)}",
                emitted = record.transmitStarted,
                transmitSource = record.transmitSource,
                remoErrorKind = (error as? RemoException)?.kind?.takeIf { record.transmitStarted })
        } finally { if (acquired) coordinator.endRequest() }
        coordinator.complete(record, result)
        return result
    }

    private fun unconfirmedSendMessage(error: Exception): String {
        val code = (error as? RemoException)?.takeIf { it.kind == RemoErrorKind.HTTP }
            ?.httpStatus?.takeIf { it in 300..599 }
        val cloudCode = (error as? NatureCloudAcStopException)?.httpStatus?.takeIf { it in 300..599 }
        val problem = when {
            cloudCode != null -> "Nature APIがHTTP ${cloudCode}を返しました。"
            error is NatureCloudAcStopException -> "Nature APIの受理を確認できません。"
            code != null -> "Nature RemoがHTTP ${code}を返しました。"
            error is RemoException && error.kind == RemoErrorKind.TIMEOUT -> "Nature Remoの応答を確認できませんでした。"
            else -> "送信処理の完了を確認できません。"
        }
        return problem + "家電の反応を確認してください。自動再送は行いません。"
    }

    private fun prepareInfraredConnection(record: RemoteControlCoordinator.RequestRecord, snapshot: InfraredTransmitSnapshot): Boolean {
        val prepare = ports.prepareRemo ?: return false
        if (snapshot.source != InfraredTransmitSource.NATURE_REMO) return false
        val endpoint = snapshot.remoEndpoint ?: fail(RemoteControlStatus.REJECTED, "Nature Remoの接続先が未設定です。")
        checkTransmissionAllowed(record, snapshot)
        try {
            prepare(endpoint) { checkTransmissionAllowed(record, snapshot) }
        } catch (error: RemoException) {
            fail(RemoteControlStatus.TRANSMISSION_FAILED, "Nature Remoに接続できなかったため、送信していません。${detail(error)}")
        }
        checkTransmissionAllowed(record, snapshot)
        return true
    }

    private fun transmit(signal: RemoSignal, record: RemoteControlCoordinator.RequestRecord, snapshot: InfraredTransmitSnapshot) {
        checkTransmissionAllowed(record, snapshot)
        if (snapshot.source == InfraredTransmitSource.NATURE_REMO && ports.transmitRouted == null)
            fail(RemoteControlStatus.REJECTED, "Nature Remoへの送信処理が設定されていません。")
        coordinator.started(record, snapshot.source)
        ports.transmitRouted?.invoke(snapshot, signal) ?: ports.transmit(signal)
    }

    private fun checkTransmissionAllowed(record: RemoteControlCoordinator.RequestRecord, snapshot: InfraredTransmitSnapshot) {
        valid()
        checkTransmitSnapshot(snapshot)
        if (!coordinator.isWithinValidityWindow(record))
            fail(RemoteControlStatus.REJECTED, "待機中に要求IDが有効期限外になったため、送信しませんでした。")
    }

    private fun cloudAcBinding(device: IrRemoteDevice, snapshot: InfraredTransmitSnapshot): RemoteControlCloudAc? =
        if (snapshot.source == InfraredTransmitSource.NATURE_REMO && isToshiba(device)) ports.cloudAc(device.id) else null

    private fun cloudAc(device: IrRemoteDevice, snapshot: InfraredTransmitSnapshot, stopping: Boolean = false,
        preferCloud: Boolean = false): RemoteControlCloudAc? =
        cloudAcBinding(device, snapshot)?.takeIf { stopping || preferCloud || !it.compatibleStateIr }

    private fun cloudRevision(cloud: RemoteControlCloudAc?): String? = cloud?.let {
        // Keep the existing token so this routing improvement preserves daily permission grants.
        it.revision + if (it.compatibleStateIr) "\u0000compatible_state_ir_cloud_stop" else ""
    }

    private fun checkCloudAc(device: IrRemoteDevice, snapshot: InfraredTransmitSnapshot, expected: RemoteControlCloudAc?,
        stopping: Boolean = false, preferCloud: Boolean = false) {
        if (cloudRevision(cloudAc(device, snapshot, stopping, preferCloud)) != cloudRevision(expected))
            fail(RemoteControlStatus.CONFLICT, "Nature APIの連携先が変わったため、送信しませんでした。")
    }

    private fun validateCurrent(expected: IrRemoteDevice, revision: String?, snapshot: InfraredTransmitSnapshot) {
        valid()
        checkTransmitSnapshot(snapshot)
        val latest = snapshotDevices().singleOrNull { it.id == expected.id }
        if (latest != expected) fail(RemoteControlStatus.CONFLICT, "登録した機器・操作が変わったため、送信しませんでした。")
        checkRevision(expected, revision, snapshot)
    }

    private fun checkCapabilities(expected: PhoneIrCapabilities, snapshot: InfraredTransmitSnapshot) {
        if (effectiveCapabilities(snapshot) != expected)
            fail(RemoteControlStatus.CONFLICT, "赤外線の送信条件が変わったため、送信しませんでした。")
    }

    private fun effectiveCapabilities(snapshot: InfraredTransmitSnapshot): PhoneIrCapabilities =
        infraredTransmitCapabilities(snapshot, if (snapshot.source == InfraredTransmitSource.PHONE)
            ports.capabilities() else PhoneIrCapabilities(false, emptyList()))

    private fun checkRevision(device: IrRemoteDevice, revision: String?, snapshot: InfraredTransmitSnapshot) {
        if (revision != null && revision != deviceRevision(device, snapshot))
            fail(RemoteControlStatus.CONFLICT, "操作一覧の内容が変わりました。一覧を確認し直してください。")
    }

    private fun checkTransmitSnapshot(snapshot: InfraredTransmitSnapshot) {
        if (ports.transmitSnapshot() != snapshot)
            fail(RemoteControlStatus.CONFLICT, "赤外線の送信元・接続先が変わったため、送信しませんでした。")
    }

    private fun valid() { if (!ports.isRequestValid()) fail(RemoteControlStatus.REJECTED, "要求が取り消されたか、操作を実行できる状態ではありません。") }
    private fun requireIdentifier(value: String) { require(value.isNotBlank() && value.length <= 200 && value.none(Char::isISOControl)) { "機器・操作のIDが不正です。" } }
    private fun device(id: String): IrRemoteDevice = snapshotDevices().singleOrNull { it.id == id }
        ?: fail(RemoteControlStatus.NOT_FOUND, "指定した機器が見つかりません。")
    private fun snapshotDevices(): List<IrRemoteDevice> = ports.loadDevices().map { device ->
        device.copy(actions = device.actions.map { action -> action.copy(signal = action.signal.copy(data = action.signal.data.toList())) })
    }.also { InfraredRemoteJson.encode(it) }
    private fun loadAc(id: String): ToshibaAcSavedState = try { ports.loadAcState(id) }
        catch (error: Exception) { fail(RemoteControlStatus.STORAGE_ERROR, "エアコンの設定を読み取れませんでした。${detail(error)}") }
    private fun saveAc(id: String, state: ToshibaAcSavedState) = try { ports.saveAcState(id, state) }
        catch (error: Exception) { fail(RemoteControlStatus.STORAGE_ERROR, "エアコンの希望設定を保存できないため、送信しませんでした。${detail(error)}") }
    private fun fail(status: RemoteControlStatus, message: String): Nothing = throw ApiFailure(status, message)
    private class ApiFailure(val status: RemoteControlStatus, message: String) : Exception(message)
}

private fun isToshiba(device: IrRemoteDevice): Boolean = device.category == "エアコン" &&
    device.remoteModelId == RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id

private fun actionProblem(
    device: IrRemoteDevice,
    action: IrRemoteAction,
    capabilities: PhoneIrCapabilities,
    snapshot: InfraredTransmitSnapshot,
    expectedLightingChannel: Int? = null,
): String? {
    val preset = identifyPanasonicLightingPreset(action.signal)
    if (expectedLightingChannel != null) {
        if (snapshot.source != InfraredTransmitSource.NATURE_REMO || device.category != "照明" ||
            device.remoteModelId != RemoteModel.PANASONIC_HK9488.id ||
            action.signalSource != IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE ||
            preset != PanasonicLightingPreset(PanasonicLightingOperation.CHANNEL_CONFIRM, expectedLightingChannel)
        ) return "指定したチャンネルの登録済み設定信号をNature Remoから送信できません。"
    } else if (preset?.operation == PanasonicLightingOperation.CHANNEL_CONFIRM) {
        return "チャンネル確定は設定用操作です。リモコンの設定画面から明示して送信してください。"
    }
    if (isToshiba(device) && (action.signalSource == IrSignalSource.LEARNED || boundToshibaAcSwingAction(device)?.id == action.id))
        toshibaAcSwingCaptureProblem(action)?.let { return it }
    return try { prepareInfraredTransmitSignal(action, capabilities, snapshot); null } catch (error: Exception) { detail(error) }
}

private fun knownToshibaState(device: IrRemoteDevice, action: IrRemoteAction): ToshibaAcState? =
    if (isToshiba(device) && action.signalSource == IrSignalSource.TOSHIBA_AC_COMPATIBLE &&
        (action.transmitFrequencyKhz ?: action.signal.freq) == 38) identifyToshibaAcState(action.signal) else null

private fun semantic(device: IrRemoteDevice, action: IrRemoteAction): RemoteControlSemantic {
    if (isToshiba(device)) {
        if ((action.transmitFrequencyKhz ?: action.signal.freq) == 38) identifyToshibaAcState(action.signal)?.let {
            return RemoteControlSemantic(RemoteControlSemanticKind.FIXED_STATE,
                if (!it.power) "停止" else "${it.mode.label}${it.temperatureC}℃・風量${it.fan.label}", it)
        }
        learnedToshibaAcDisplayLabel(device, action)?.let {
            return RemoteControlSemantic(RemoteControlSemanticKind.FIXED_STATE, it)
        }
    }
    if (device.category == "テレビ") identifySonyTvAction(action)?.let { operation ->
        return RemoteControlSemantic(if (operation in listOf(SonyTvOperation.POWER, SonyTvOperation.MUTE))
            RemoteControlSemanticKind.TOGGLE else RemoteControlSemanticKind.COMMAND, operation.displayName)
    }
    if (device.category == "照明") identifyPanasonicLightingPreset(action.signal)?.let { preset ->
        return RemoteControlSemantic(when (preset.operation) {
            PanasonicLightingOperation.CHANNEL_CONFIRM -> RemoteControlSemanticKind.CONFIGURATION
            PanasonicLightingOperation.SLEEP_30 -> RemoteControlSemanticKind.TOGGLE
            else -> RemoteControlSemanticKind.COMMAND
        }, "${preset.operation.label} / CH${preset.channel}")
    }
    return RemoteControlSemantic(RemoteControlSemanticKind.UNKNOWN)
}

private fun repeatSupported(device: IrRemoteDevice, action: IrRemoteAction): Boolean = when {
    device.category == "テレビ" -> supportsSonyTvContinuousAction(action)
    device.category == "照明" -> action.signalSource == IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE &&
        identifyPanasonicLightingPreset(action.signal)?.operation?.isRepeatable == true
    else -> false
}

private fun detail(error: Exception): String = error.message.orEmpty().take(300).ifBlank { "送信条件と保存内容を確認してください。" }
