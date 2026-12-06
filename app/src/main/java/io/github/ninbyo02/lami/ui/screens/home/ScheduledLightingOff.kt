package io.github.ninbyo02.lami.ui.screens.home

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.util.AtomicFile
import android.util.Log
import io.github.ninbyo02.lami.infrared.InfraredTransmitSettingsStore
import io.github.ninbyo02.lami.infrared.InfraredTransmitSnapshot
import io.github.ninbyo02.lami.infrared.InfraredTransmitSource
import io.github.ninbyo02.lami.infrared.RemoteChatPermissionMode
import io.github.ninbyo02.lami.infrared.RemoteChatPermissionStore
import io.github.ninbyo02.lami.infrared.RemoteControlApi
import io.github.ninbyo02.lami.infrared.RemoteControlStatus
import io.github.ninbyo02.lami.infrared.PanasonicLightingOperation
import io.github.ninbyo02.lami.infrared.createAndroidRemoteControlApi
import io.github.ninbyo02.lami.infrared.infraredTransmitSnapshot
import io.github.ninbyo02.lami.infrared.newRemoteControlRequestId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

internal enum class ScheduledLightingOffStatus { SCHEDULED, SENDING, ACCEPTED, CANCELLED, FAILED, UNKNOWN }

internal enum class ScheduledLightingOperation(val label: String, val signalOperation: PanasonicLightingOperation) {
    OFF("消灯", PanasonicLightingOperation.OFF),
    ON("点灯", PanasonicLightingOperation.PREFERRED_ON),
    FULL_ON("全灯", PanasonicLightingOperation.FULL_ON),
}

internal data class ScheduledLightingOffRecord(
    val id: String,
    val deviceName: String,
    val triggerAtEpochMs: Long,
    val status: ScheduledLightingOffStatus,
    val detail: String,
    internal val triggerElapsedMs: Long,
    internal val bootCount: Int,
    val operation: ScheduledLightingOperation = ScheduledLightingOperation.OFF,
    val absolute: Boolean = false,
)

internal data class ScheduledLightingOffPlan(
    val id: String,
    val deviceName: String,
    val triggerAtEpochMs: Long,
    internal val triggerElapsedMs: Long,
    internal val bootCount: Int,
    internal val deviceId: String,
    internal val actionId: String,
    internal val revision: String,
    internal val permission: RemoteChatPermissionMode?,
    val operation: ScheduledLightingOperation = ScheduledLightingOperation.OFF,
    val absolute: Boolean = false,
) {
    val requiresConfirmation: Boolean get() = permission != RemoteChatPermissionMode.DAILY
}

internal class ScheduledLightingOffPermissionRequired :
    IllegalStateException("Androidの「アラームとリマインダー」でLAMIを許可してから、もう一度予約してください。")

/** All methods perform synchronous work and belong on an IO dispatcher. */
internal class ScheduledLightingOff(
    context: Context,
    private val apiFactory: (() -> Boolean) -> RemoteControlApi = { createAndroidRemoteControlApi(context, it) },
    private val elapsedTime: () -> Long = SystemClock::elapsedRealtime,
    private val epochTime: () -> Long = System::currentTimeMillis,
    private val bootCount: () -> Int = { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1) },
) {
    private val app = context.applicationContext ?: context
    private val alarmManager = checkNotNull(app.getSystemService(AlarmManager::class.java))
    private val transmitSettings = InfraredTransmitSettingsStore(app)
    private val permissions = RemoteChatPermissionStore(app)
    private val file = AtomicFile(File(app.noBackupFilesDir, "scheduled-lighting-off.json"))
    val changes: StateFlow<Long> get() = recordChanges

    fun prepare(
        delayMinutes: Int,
        deviceId: String,
        actionId: String,
        expectedRevision: String,
        operation: ScheduledLightingOperation = ScheduledLightingOperation.OFF,
    ): Result<ScheduledLightingOffPlan> = runCatching {
        require(delayMinutes in SCHEDULED_LIGHTING_DELAY_MINUTES) { "${operation.label}までの時間を1〜1440分で指定してください。" }
        preparePlan(delayMinutes * 60_000L, null, deviceId, actionId, expectedRevision, operation)
    }

    fun prepareAt(
        atEpochMs: Long,
        deviceId: String,
        actionId: String,
        expectedRevision: String,
        operation: ScheduledLightingOperation = ScheduledLightingOperation.OFF,
    ): Result<ScheduledLightingOffPlan> = runCatching {
        preparePlan(0, atEpochMs, deviceId, actionId, expectedRevision, operation)
    }

    private fun preparePlan(delayMs: Long, atEpochMs: Long?, deviceId: String, actionId: String,
        expectedRevision: String, operation: ScheduledLightingOperation): ScheduledLightingOffPlan {
        val snapshot = requireRemo()
        val deviceName = resolve(deviceId, actionId, expectedRevision, snapshot, operation)
        val permission = permissions.mode(deviceId, expectedRevision)
        check(permission != RemoteChatPermissionMode.OFF) { "「${deviceName}」のチャット操作はオフです。" }
        requireExactAccess()
        val boot = bootCount()
        check(boot >= 0) { "端末の起動状態を確認できないため予約できません。" }
        val nowEpoch = epochTime()
        val delayMillis = atEpochMs?.let { it - nowEpoch } ?: delayMs
        check(delayMillis > 0 && (atEpochMs == null || delayMillis <= MAX_ABSOLUTE_LIGHTING_AHEAD_MS)) {
            "予約時刻が過ぎているか、予約できる範囲を超えています。今日または明日の時刻を指定してください。"
        }
        return ScheduledLightingOffPlan(
            UUID.randomUUID().toString(), deviceName, atEpochMs ?: (nowEpoch + delayMillis), elapsedTime() + delayMillis,
            boot, deviceId, actionId, expectedRevision, permission, operation, absolute = atEpochMs != null,
        )
    }

    fun schedule(plan: ScheduledLightingOffPlan, isActive: () -> Boolean = { true }): Result<ScheduledLightingOffRecord> = runCatching {
        synchronized(recordLock) {
            requireExactAccess()
            check(plan.bootCount == bootCount() && lateness(plan) < 0) { "予約時刻が過ぎました。もう一度指定してください。" }
            val snapshot = requireRemo()
            resolve(plan.deviceId, plan.actionId, plan.revision, snapshot, plan.operation)
            check(permissions.mode(plan.deviceId, plan.revision) == plan.permission && plan.permission != RemoteChatPermissionMode.OFF) {
                "家電操作の許可が変わりました。もう一度指定してください。"
            }
            val records = readRecords()
            check(records.none { it.plan.id == plan.id }) { "この照明予約はすでに処理されています。" }
            check(isActive()) { "照明予約を中止しました。" }
            val pending = checkNotNull(alarmIntent(plan.id, PendingIntent.FLAG_UPDATE_CURRENT))
            try {
                registerAlarm(plan, pending)
                check(isActive()) { "照明予約を中止しました。" }
                val entry = Entry(plan, ScheduledLightingOffStatus.SCHEDULED, "予約を登録しました。")
                // Persist only after Android has accepted the exact alarm. A trigger with no record cannot send.
                writeRecords(records + entry)
                entry.publicRecord()
            } catch (error: Exception) {
                removeAlarm(pending)
                if (error is SecurityException) throw ScheduledLightingOffPermissionRequired()
                throw error
            }
        }
    }

    fun records(): List<ScheduledLightingOffRecord> = synchronized(recordLock) {
        val old = readRecords()
        val updated = old.map(::reconcile)
        if (old != updated) writeRecords(updated)
        updated.asReversed().map(Entry::publicRecord)
    }

    /** Match the alarm clock: wall time for a named time, elapsed time for a waiting duration. */
    fun remaining(record: ScheduledLightingOffRecord): Long =
        if (record.status == ScheduledLightingOffStatus.SCHEDULED && record.bootCount == bootCount())
            (if (record.absolute) record.triggerAtEpochMs - epochTime() else record.triggerElapsedMs - elapsedTime()).coerceAtLeast(0) else 0

    fun displayDeadline(record: ScheduledLightingOffRecord): Long =
        if (!record.absolute && record.status == ScheduledLightingOffStatus.SCHEDULED && record.bootCount == bootCount())
            epochTime() + record.triggerElapsedMs - elapsedTime() else record.triggerAtEpochMs

    fun cancel(id: String): Boolean = synchronized(recordLock) {
        val records = readRecords()
        val entry = records.singleOrNull { it.plan.id == id && it.status == ScheduledLightingOffStatus.SCHEDULED }
            ?: return@synchronized false
        // Record cancellation before alarm removal, so even a concurrent delivery cannot send.
        writeRecords(records.replace(entry.copy(status = ScheduledLightingOffStatus.CANCELLED, detail = "予約を取り消しました。")))
        runCatching { alarmIntent(id, PendingIntent.FLAG_NO_CREATE)?.let(::removeAlarm) }
        true
    }

    /** Cancel matching saved reservations atomically, before removing their Android alarms. No IR. */
    fun cancelReservations(request: ChatTimerRequest.CancelLighting): CountdownStatusResult = synchronized(recordLock) {
        runCatching {
            val records = readRecords()
            fun normalized(name: String) = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFKC).replace(Regex("\\s+"), "")
            val matching = records.filter {
                (request.operation == null || it.plan.operation == request.operation) &&
                    (request.deviceName == null || normalized(it.plan.deviceName) == request.deviceName) &&
                    it.status in ACTIVE_STATUSES
            }
            if (matching.map { it.plan.deviceId }.distinct().size > 1 && !(request.all && request.deviceName == null))
                return@runCatching CountdownStatusResult(ChatTimerOutcome(false, "対象を指定してください",
                    "予約のある照明が複数あります。『書斎ライトの予約を止めて』のように家電名を指定するか、『照明予約を全部止めて』と指定してください。取り消していません。"))
            val pending = matching.filter { it.status == ScheduledLightingOffStatus.SCHEDULED }
            val sending = matching.filter { it.status == ScheduledLightingOffStatus.SENDING }
            if (pending.isEmpty() && sending.isEmpty()) return@runCatching CountdownStatusResult(ChatTimerOutcome(true,
                "対象の予約なし", "取り消せる${request.operation?.label ?: "照明の"}予約はありません。"))
            if (pending.isNotEmpty()) {
                val ids = pending.map { it.plan.id }.toSet()
                writeRecords(records.map { if (it.plan.id in ids) it.copy(status = ScheduledLightingOffStatus.CANCELLED, detail = "予約を取り消しました。") else it })
                pending.forEach { entry -> runCatching { alarmIntent(entry.plan.id, PendingIntent.FLAG_NO_CREATE)?.let(::removeAlarm) } }
            }
            val stopped = if (pending.isEmpty()) "" else pending.groupBy { it.plan.deviceName to it.plan.operation }.entries.joinToString(" ") { (key, entries) ->
                "「${key.first}」の${key.second.label}予約${entries.size}件を取り消しました。"
            }
            val message = stopped + if (sending.isNotEmpty()) " すでに送信処理が始まっている予約${sending.size}件は取り消せません。送信結果を確認してください。" else ""
            CountdownStatusResult(ChatTimerOutcome(sending.isEmpty(), if (sending.isEmpty()) "取り消しました" else "送信開始済み", message.trim()),
                pending.singleOrNull()?.plan?.id.takeIf { sending.isEmpty() })
        }.getOrElse { CountdownStatusResult(ChatTimerOutcome(false, "取り消しを確認できませんでした", "照明予約の取り消しを確認できませんでした。予約カードの状態を確認してください。")) }
    }

    internal fun dispatch(id: String) {
        val entry = synchronized(recordLock) {
            val records = readRecords()
            val scheduled = records.singleOrNull { it.plan.id == id && it.status == ScheduledLightingOffStatus.SCHEDULED } ?: return
            val current = reconcile(scheduled)
            if (current != scheduled) {
                writeRecords(records.replace(current))
                return
            }
            if (lateness(current.plan) < 0) {
                if (current.plan.absolute) registerAlarm(current.plan, checkNotNull(alarmIntent(id, PendingIntent.FLAG_UPDATE_CURRENT)))
                return
            }
            val claimed = current.copy(status = ScheduledLightingOffStatus.SENDING, detail = "${current.plan.operation.label}要求を送信中です。")
            // A durable claim prevents double sends even when the process dies during the POST.
            writeRecords(records.replace(claimed))
            activeDispatches.add(id)
            claimed
        }
        try {
            val terminal = send(entry)
            synchronized(recordLock) { writeRecords(readRecords().replace(terminal)) }
        } finally {
            synchronized(recordLock) { activeDispatches.remove(id) }
        }
    }

    private fun send(entry: Entry): Entry {
        val plan = entry.plan
        val snapshot = try {
            requireRemo().also { resolve(plan.deviceId, plan.actionId, plan.revision, it, plan.operation) }
        } catch (_: Exception) {
            return entry.failed("登録内容またはNature Remoの送信先が変わったため、${plan.operation.label}は送信していません。")
        }
        fun authorized(): Boolean = runCatching {
            bootCount() == plan.bootCount && lateness(plan) in 0..MAX_LATE_MS &&
                plan.permission != RemoteChatPermissionMode.OFF && permissions.mode(plan.deviceId, plan.revision) == plan.permission &&
                requireRemo() == snapshot
        }.getOrDefault(false)
        if (!authorized()) return entry.failed("許可や送信条件を確認できなかったため、${plan.operation.label}は送信していません。")
        val result = try {
            apiFactory(::authorized).press(plan.deviceId, plan.actionId, newRemoteControlRequestId(), plan.revision)
        } catch (_: Exception) {
            return entry.unknown()
        }
        return when {
            result.ok && result.emitted && result.transmitSource == InfraredTransmitSource.NATURE_REMO ->
                entry.copy(
                    status = ScheduledLightingOffStatus.ACCEPTED,
                    detail = "Nature Remoが${plan.operation.label}の送信要求を受け付けました。照明の状態は未確認です。",
                )
            result.emitted || result.status == RemoteControlStatus.INDETERMINATE -> entry.unknown()
            result.status == RemoteControlStatus.BUSY -> entry.failed("別の家電操作を処理していたため、${plan.operation.label}は送信していません。")
            else -> entry.failed("送信条件を確認できなかったため、${plan.operation.label}は送信していません。")
        }
    }

    private fun resolve(deviceId: String, actionId: String, revision: String, snapshot: InfraredTransmitSnapshot, operation: ScheduledLightingOperation): String {
        val catalog = apiFactory { false }.catalog(snapshot)
        check(catalog.ok) { "機器の登録内容を読み取れません。照明を予約できません。" }
        val device = catalog.devices.singleOrNull { it.id == deviceId && it.revision == revision }
        checkNotNull(device) { "機器の登録または送信先が変わりました。もう一度指定してください。" }
        val action = device.actions.singleOrNull { it.id == actionId }
        check(action != null && isScheduledLightingAction(device, action, operation)) {
            "照明の${operation.label}信号を確認できません。"
        }
        return device.name
    }

    private fun requireRemo(): InfraredTransmitSnapshot = infraredTransmitSnapshot(transmitSettings.load()).also {
        check(it.source == InfraredTransmitSource.NATURE_REMO && it.remoEndpoint != null) {
            "照明の予約には、送信元にNature Remoを設定してください。"
        }
    }

    private fun requireExactAccess() {
        if (!alarmManager.canScheduleExactAlarms()) throw ScheduledLightingOffPermissionRequired()
    }

    private fun reconcile(entry: Entry): Entry = when {
        entry.status == ScheduledLightingOffStatus.SENDING && entry.plan.id !in activeDispatches -> entry.unknown()
        entry.status != ScheduledLightingOffStatus.SCHEDULED -> entry
        entry.plan.bootCount != bootCount() -> entry.failed("端末が再起動したため、${entry.plan.operation.label}は送信していません。")
        !alarmManager.canScheduleExactAlarms() -> entry.failed("Androidのアラーム許可が無効になり、${entry.plan.operation.label}は送信していません。")
        lateness(entry.plan) > MAX_LATE_MS -> entry.failed("予定時刻を過ぎたため、${entry.plan.operation.label}は送信していません。")
        else -> entry
    }

    private fun lateness(plan: ScheduledLightingOffPlan): Long = if (plan.absolute) epochTime() - plan.triggerAtEpochMs
        else elapsedTime() - plan.triggerElapsedMs

    private fun registerAlarm(plan: ScheduledLightingOffPlan, pending: PendingIntent) {
        alarmManager.setExactAndAllowWhileIdle(if (plan.absolute) AlarmManager.RTC_WAKEUP else AlarmManager.ELAPSED_REALTIME_WAKEUP,
            if (plan.absolute) plan.triggerAtEpochMs else plan.triggerElapsedMs, pending)
    }

    private fun alarmIntent(id: String, flags: Int): PendingIntent? = PendingIntent.getBroadcast(
        app, 0, Intent(app, ScheduledLightingOffReceiver::class.java).apply {
            action = ScheduledLightingOffReceiver.ACTION
            data = Uri.Builder().scheme("lami").authority("scheduled-lighting-off").appendPath(id).build()
            // The asynchronous broadcast includes the existing bounded, one-shot Remo POST.
        }, flags or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun removeAlarm(pending: PendingIntent) {
        runCatching { alarmManager.cancel(pending) }
        runCatching { pending.cancel() }
    }

    private fun readRecords(): List<Entry> {
        val bytes = try {
            file.readFully()
        } catch (error: FileNotFoundException) {
            if (file.baseFile.exists()) throw error
            return emptyList()
        }
        val root = JSONObject(bytes.toString(Charsets.UTF_8))
        check(root.getInt("version") == 1)
        val entries = root.getJSONArray("records")
        return List(entries.length()) { Entry.decode(entries.getJSONObject(it)) }.also { values ->
            check(values.map { it.plan.id }.distinct().size == values.size)
        }
    }

    private fun writeRecords(records: List<Entry>) {
        val boot = bootCount()
        val now = elapsedTime()
        var remainingHistory = HISTORY_LIMIT
        val retained = records.asReversed().filter { entry ->
            entry.status in ACTIVE_STATUSES || (entry.plan.bootCount == boot && now < entry.plan.triggerElapsedMs) ||
                remainingHistory-- > 0
        }.asReversed()
        val bytes = JSONObject().put("version", 1).put("records", JSONArray(retained.map(Entry::encode)))
            .toString().toByteArray(Charsets.UTF_8)
        val output = file.startWrite()
        try {
            output.write(bytes)
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
        // Android AtomicFile logs rename failures internally. Verify that the write actually persisted.
        check(file.readFully().contentEquals(bytes)) { "照明予約の履歴を保存できませんでした。" }
        recordChanges.value++
    }

    private fun List<Entry>.replace(entry: Entry): List<Entry> = map {
        if (it.plan.id == entry.plan.id) entry else it
    }

    private data class Entry(val plan: ScheduledLightingOffPlan, val status: ScheduledLightingOffStatus, val detail: String) {
        fun publicRecord() = ScheduledLightingOffRecord(plan.id, plan.deviceName, plan.triggerAtEpochMs, status, detail,
            plan.triggerElapsedMs, plan.bootCount, plan.operation, plan.absolute)
        fun failed(detail: String) = copy(status = ScheduledLightingOffStatus.FAILED, detail = detail)
        fun unknown() = copy(
            status = ScheduledLightingOffStatus.UNKNOWN,
            detail = "${plan.operation.label}要求の結果を確認できません。自動再送は行いません。",
        )
        fun encode(): JSONObject = JSONObject()
            .put("id", plan.id).put("deviceName", plan.deviceName).put("at", plan.triggerAtEpochMs)
            .put("elapsed", plan.triggerElapsedMs).put("boot", plan.bootCount)
            .put("deviceId", plan.deviceId).put("actionId", plan.actionId).put("revision", plan.revision)
            .put("permission", plan.permission?.name ?: JSONObject.NULL)
            .put("operation", plan.operation.name)
            .apply { if (plan.absolute) put("absolute", true) }
            .put("status", status.name).put("detail", detail)

        companion object {
            fun decode(value: JSONObject): Entry = Entry(
                ScheduledLightingOffPlan(
                    value.getString("id"), value.getString("deviceName"), value.getLong("at"), value.getLong("elapsed"),
                    value.getInt("boot"), value.getString("deviceId"), value.getString("actionId"),
                    value.getString("revision"),
                    if (value.isNull("permission")) null else RemoteChatPermissionMode.valueOf(value.getString("permission")),
                    if (!value.has("operation")) ScheduledLightingOperation.OFF else ScheduledLightingOperation.valueOf(value.getString("operation")),
                    if (value.has("absolute")) { require(value.get("absolute") is Boolean); value.getBoolean("absolute") } else false,
                ),
                ScheduledLightingOffStatus.valueOf(value.getString("status")),
                value.getString("detail"),
            )
        }
    }

    private companion object {
        const val MAX_LATE_MS = 120_000L
        const val HISTORY_LIMIT = 32
        val ACTIVE_STATUSES = setOf(ScheduledLightingOffStatus.SCHEDULED, ScheduledLightingOffStatus.SENDING)
        val recordLock = Any()
        val activeDispatches = mutableSetOf<String>()
        val recordChanges = MutableStateFlow(0L)
    }
}

class ScheduledLightingOffReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val id = intent.data?.lastPathSegment ?: return
        if (runCatching { UUID.fromString(id).toString() }.getOrNull() != id) return
        val result = goAsync()
        executor.execute {
            try {
                ScheduledLightingOff(context).dispatch(id)
            } catch (_: Exception) {
                Log.w("ScheduledLightingOff", "Could not process the scheduled lighting operation")
            } finally {
                result.finish()
            }
        }
    }

    internal companion object {
        const val ACTION = "io.github.ninbyo02.lami.SCHEDULED_LIGHTING_OFF"
        private val executor = Executors.newCachedThreadPool()
    }
}
