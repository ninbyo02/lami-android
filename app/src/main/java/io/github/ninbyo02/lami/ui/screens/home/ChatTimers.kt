package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.branding.LamiNotificationIcons
import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.util.AtomicFile
import android.util.Log
import androidx.core.app.NotificationCompat
import io.github.ninbyo02.lami.MainActivity
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

internal enum class ChatTimerStatus { RUNNING, FINISHED, CANCELLED, DISMISSED, FAILED }

internal data class ChatTimerRecord(
    val id: String, val durationMs: Long, val deadlineEpochMs: Long, val deadlineElapsedMs: Long,
    val boot: Int, val createdAt: Long, val status: ChatTimerStatus = ChatTimerStatus.RUNNING,
    val endedAt: Long = 0, val detail: String = "", val reminderTitle: String? = null,
)

internal data class ChatTimerOutcome(val success: Boolean, val status: String, val message: String, val timerId: String? = null)

internal interface ChatTimerAlarms {
    fun allowed(): Boolean
    fun register(record: ChatTimerRecord)
    fun cancel(id: String)
}

internal interface ChatTimerNotifications {
    fun allowed(): Boolean
    fun show(record: ChatTimerRecord, audible: Boolean)
    fun dismiss(id: String)
    fun active(id: String): Boolean
}

/** Only explicit commands create timers. Restoring a chat row never calls [start]. */
internal class ChatTimers(
    context: Context,
    private val alarms: ChatTimerAlarms = AndroidChatTimerAlarms(context),
    private val notifications: ChatTimerNotifications = AndroidChatTimerNotifications(context),
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    private val epoch: () -> Long = System::currentTimeMillis,
    private val boot: () -> Int = { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1) },
    directory: File = context.noBackupFilesDir,
) {
    private val file = AtomicFile(File(directory, "chat-timers.json"))
    private val lock = locks.getOrPut(file.baseFile.canonicalPath) { Any() }
    val changes: StateFlow<Long> get() = revision

    fun execute(request: ChatTimerRequest, isActive: () -> Boolean = { true }): ChatTimerOutcome = when (request) {
        is ChatTimerRequest.Start -> start(request.durationMs, isActive)
        is ChatTimerRequest.Reminder -> schedule(0, request, isActive)
        is ChatTimerRequest.Stop -> stop(request.all)
        is ChatTimerRequest.Status -> status()
        is ChatTimerRequest.CancelLighting -> ChatTimerOutcome(false, "利用できません", "照明の予約を確認できませんでした。")
        is ChatTimerRequest.Invalid -> ChatTimerOutcome(false, "開始なし", request.message)
    }

    fun start(durationMs: Long, isActive: () -> Boolean = { true }): ChatTimerOutcome =
        schedule(durationMs, null, isActive)

    private fun schedule(duration: Long, reminder: ChatTimerRequest.Reminder?, isActive: () -> Boolean): ChatTimerOutcome = synchronized(lock) {
        val kind = if (reminder == null) "タイマー" else "リマインダー"
        val now = epoch()
        val durationMs = reminder?.deadlineEpochMs?.minus(now) ?: duration
        if (reminder == null && durationMs !in 1000..MAX_CHAT_TIMER_MS)
            return@synchronized ChatTimerOutcome(false, "開始なし", "タイマーは1秒〜24時間で指定してください。開始していません。")
        if (reminder != null && (durationMs <= 0 || reminder.title.isBlank() || reminder.title.length > 160))
            return@synchronized ChatTimerOutcome(false, "未登録", "リマインダーは登録していません。未来の日時と内容を確認してください。")
        val notStarted = if (reminder == null) "タイマーは開始していません。" else "リマインダーは登録していません。"
        if (!notifications.allowed()) return@synchronized ChatTimerOutcome(false, TIMER_NOTIFICATION_PERMISSION,
            "${notStarted}LAMIの通知を許可してください。")
        if (!alarms.allowed()) return@synchronized ChatTimerOutcome(false, TIMER_ALARM_PERMISSION,
            "${notStarted}Androidの「アラームとリマインダー」でLAMIを許可してください。")
        runCatching {
            val records = read()
            if (records.count { it.status == ChatTimerStatus.RUNNING } >= 16) return@synchronized ChatTimerOutcome(
                false, "上限に達しました", "タイマーとリマインダーは合計16件までです。今回は設定していません。")
            val currentBoot = boot(); check(currentBoot >= 0)
            check(isActive())
            val record = ChatTimerRecord(UUID.randomUUID().toString(), durationMs, now + durationMs, elapsed() + durationMs, currentBoot, now,
                reminderTitle = reminder?.title)
            try {
                alarms.register(record)
                check(isActive())
                write(records + record)
            } catch (failure: Exception) {
                runCatching { alarms.cancel(record.id) }
                throw failure
            }
            if (reminder != null) ChatTimerOutcome(true, "登録済み",
                "${reminderTimeLabel(record.deadlineEpochMs)}に「${reminder.title}」のリマインダーを登録しました。", record.id)
            else ChatTimerOutcome(true, "計測中", "${chatTimerDurationLabel(durationMs)}のタイマーを開始しました。終了時に端末へ通知します。", record.id)
        }.getOrElse { ChatTimerOutcome(false, "開始できませんでした", "${kind}を設定できませんでした。通知とアラームの許可を確認してください。") }
    }

    fun records(): List<ChatTimerRecord> = synchronized(lock) { read().asReversed() }
    fun remaining(record: ChatTimerRecord): Long = if (record.status != ChatTimerStatus.RUNNING) 0 else
        timeLeft(record, boot()).coerceAtLeast(0)

    private fun timeLeft(record: ChatTimerRecord, currentBoot: Int): Long =
        if (record.reminderTitle != null || record.boot != currentBoot) record.deadlineEpochMs - epoch()
        else record.deadlineElapsedMs - elapsed()

    fun stop(all: Boolean = false): ChatTimerOutcome = synchronized(lock) {
        runCatching {
            val records = read()
            val timers = records.filter { it.reminderTitle == null }
            val ringing = timers.filter { it.status == ChatTimerStatus.FINISHED && notifications.active(it.id) }
            val running = timers.filter { it.status == ChatTimerStatus.RUNNING }
            val selected = if (all) ringing + running else ringing.ifEmpty { running.takeLast(1) }
            if (selected.isEmpty()) return@synchronized ChatTimerOutcome(true, "動作中なし", "動作中のタイマーはありません。")
            stopRecords(records, selected)
            ChatTimerOutcome(true, "停止しました", if (selected.size == 1) "${chatTimerDurationLabel(selected.single().durationMs)}のタイマーを停止しました。" else "タイマー${selected.size}件を停止しました。")
        }.getOrElse { ChatTimerOutcome(false, "停止できませんでした", "タイマーを停止できませんでした。画面の停止ボタンでもう一度お試しください。") }
    }

    fun stop(id: String): Boolean = synchronized(lock) {
        val records = read(); val target = records.singleOrNull { it.id == id } ?: run {
            try { alarms.cancel(id) } finally { notifications.dismiss(id) }
            return@synchronized false
        }
        stopRecords(records, listOf(target)); true
    }

    private fun stopRecords(records: List<ChatTimerRecord>, selected: List<ChatTimerRecord>) {
        val ids = selected.map { it.id }.toSet()
        write(records.map { if (it.id in ids) it.copy(status = when (it.status) {
            ChatTimerStatus.RUNNING -> ChatTimerStatus.CANCELLED
            ChatTimerStatus.FINISHED -> ChatTimerStatus.DISMISSED
            else -> it.status
        },
            endedAt = epoch(), detail = "停止しました。") else it })
        for (record in selected) {
            try { alarms.cancel(record.id) } finally { notifications.dismiss(record.id) }
        }
    }

    fun status(includeReminders: Boolean = true): ChatTimerOutcome = runCatching {
        records().filter { it.status == ChatTimerStatus.RUNNING && remaining(it) == 0L }.forEach { dispatch(it.id) }
        val running = records().filter { it.status == ChatTimerStatus.RUNNING && (includeReminders || it.reminderTitle == null) }.sortedBy(::remaining)
        if (running.isEmpty()) ChatTimerOutcome(true, "動作中なし", "動作中のタイマーはありません。")
        else ChatTimerOutcome(true, "計測中", running.joinToString("\n") {
            if (it.reminderTitle != null) "${reminderTimeLabel(it.deadlineEpochMs)}の「${it.reminderTitle}」まで、残り${countdownRemainingLabel(remaining(it))}です。"
            else "${chatTimerDurationLabel(it.durationMs)}のタイマーは、残り${countdownRemainingLabel(remaining(it))}です。"
        }, running.singleOrNull()?.id)
    }.getOrElse { ChatTimerOutcome(false, "確認できませんでした", "タイマーの状態を読み取れませんでした。") }

    /** Alarm delivery is idempotent, including a duplicate broadcast or a process restart. */
    fun dispatch(id: String): Unit = synchronized(lock) {
        val records = read(); val record = records.singleOrNull { it.id == id && it.status == ChatTimerStatus.RUNNING } ?: return@synchronized
        if (record.boot != boot()) { restore(); return@synchronized }
        if (remaining(record) > 0) {
            val updated = if (record.reminderTitle != null) record else record.copy(deadlineEpochMs = epoch() + remaining(record))
            alarms.register(updated); write(records.map { if (it.id == id) updated else it }); return@synchronized
        }
        val terminal = if (!notifications.allowed()) record.copy(status = ChatTimerStatus.FAILED, endedAt = epoch(), detail = "終了しましたが、通知が許可されていません。")
        else try {
            notifications.show(record, timeLeft(record, record.boot) >= -60_000)
            record.copy(status = ChatTimerStatus.FINISHED, endedAt = epoch(), detail = if (record.reminderTitle == null) "タイマーが終了しました。" else "通知しました。")
        } catch (_: Exception) { record.copy(status = ChatTimerStatus.FAILED, endedAt = epoch(), detail = "終了通知を表示できませんでした。") }
        write(records.map { if (it.id == id) terminal else it })
    }

    /** Dated reminders keep their original instant, even when the device clock changes. */
    fun restore(): Unit = synchronized(lock) {
        val records = read(); val nowBoot = boot(); if (nowBoot < 0) return@synchronized
        val pending = mutableListOf<String>()
        val updated = records.map { record ->
            if (record.status != ChatTimerStatus.RUNNING) record else {
                val left = timeLeft(record, nowBoot)
                val next = record.copy(boot = nowBoot, deadlineElapsedMs = elapsed() + left, deadlineEpochMs = if (record.reminderTitle == null) epoch() + left else record.deadlineEpochMs)
                when {
                    left <= 0 -> { pending += record.id; next }
                    !alarms.allowed() || !notifications.allowed() -> {
                        runCatching { alarms.cancel(record.id) }
                        next.copy(status = ChatTimerStatus.FAILED, endedAt = epoch(), detail = "通知またはアラームの許可がないため、タイマーを再開できませんでした。")
                    }
                    else -> { alarms.register(next); next }
                }
            }
        }
        if (records != updated) write(updated)
        pending.forEach(::dispatch)
    }

    private fun read(): List<ChatTimerRecord> {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return emptyList()
        check(file.baseFile.length() <= 256_000)
        val data = JSONObject(file.readFully().decodeToString()); check(data.getInt("version") == 1)
        val rows = data.getJSONArray("timers"); check(rows.length() <= 80)
        return (0 until rows.length()).map { index ->
            val row = rows.getJSONObject(index)
            ChatTimerRecord(row.getString("id"), row.getLong("durationMs"), row.getLong("deadlineEpochMs"), row.getLong("deadlineElapsedMs"),
                row.getInt("boot"), row.getLong("createdAt"), ChatTimerStatus.valueOf(row.getString("status")), row.optLong("endedAt"), row.optString("detail"),
                row.optString("reminderTitle").takeIf { it.isNotBlank() })
                .also { check(UUID.fromString(it.id).toString() == it.id &&
                    (if (it.reminderTitle == null) it.durationMs in 1000..MAX_CHAT_TIMER_MS else it.durationMs > 0 && it.reminderTitle.length <= 160)) }
        }.also { check(it.distinctBy(ChatTimerRecord::id).size == it.size) }
    }

    private fun write(records: List<ChatTimerRecord>) {
        file.baseFile.parentFile?.mkdirs()
        val keep = (records.filter { it.status == ChatTimerStatus.RUNNING } + records.filter { it.status != ChatTimerStatus.RUNNING }
            .sortedBy { it.endedAt.takeIf { time -> time > 0 } ?: it.createdAt }.takeLast(64)).sortedBy(ChatTimerRecord::createdAt)
        val data = JSONObject().put("version", 1).put("timers", JSONArray(keep.map {
            JSONObject().put("id", it.id).put("durationMs", it.durationMs).put("deadlineEpochMs", it.deadlineEpochMs)
                .put("deadlineElapsedMs", it.deadlineElapsedMs).put("boot", it.boot).put("createdAt", it.createdAt)
                .put("status", it.status.name).put("endedAt", it.endedAt).put("detail", it.detail).put("reminderTitle", it.reminderTitle)
        })).toString().encodeToByteArray()
        val out = file.startWrite()
        try { out.write(data); file.finishWrite(out) } catch (failure: Throwable) { file.failWrite(out); throw failure }
        revision.value++
    }

    private companion object {
        val locks = ConcurrentHashMap<String, Any>()
        val revision = MutableStateFlow(0L)
    }
}

private fun chatTimerIntent(context: Context, id: String, action: String): Intent = Intent(context, ChatTimerReceiver::class.java)
    .setAction(action).setData(Uri.Builder().scheme("lami").authority("chat-timer").appendPath(id).build())

private class AndroidChatTimerAlarms(context: Context) : ChatTimerAlarms {
    private val app = context.applicationContext ?: context
    private val manager = checkNotNull(app.getSystemService(AlarmManager::class.java))
    override fun allowed() = manager.canScheduleExactAlarms()
    override fun register(record: ChatTimerRecord) {
        val show = PendingIntent.getActivity(app, 0, Intent(app, MainActivity::class.java)
            .setData(Uri.parse("lami://chat-timer/${record.id}")), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val pending = PendingIntent.getBroadcast(app, 0, chatTimerIntent(app, record.id, ChatTimerReceiver.FIRE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        manager.setAlarmClock(AlarmManager.AlarmClockInfo(record.deadlineEpochMs, show), pending)
    }
    override fun cancel(id: String) {
        PendingIntent.getBroadcast(app, 0, chatTimerIntent(app, id, ChatTimerReceiver.FIRE),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)?.let { manager.cancel(it); it.cancel() }
    }
}

internal class AndroidChatTimerNotifications(context: Context) : ChatTimerNotifications {
    private val app = context.applicationContext ?: context
    private val manager = checkNotNull(app.getSystemService(NotificationManager::class.java))
    private fun channel(): NotificationChannel {
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "タイマーとリマインダー", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "タイマーの終了やリマインダーの指定時刻に通知します。"
            enableVibration(true)
            setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM), AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
        })
        return checkNotNull(manager.getNotificationChannel(CHANNEL))
    }
    override fun allowed(): Boolean = app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED &&
        manager.areNotificationsEnabled() && channel().importance != NotificationManager.IMPORTANCE_NONE
    override fun active(id: String): Boolean = manager.activeNotifications.any { it.tag == tag(id) }
    override fun dismiss(id: String) = manager.cancel(tag(id), 1)
    override fun show(record: ChatTimerRecord, audible: Boolean) {
        check(allowed())
        if (active(record.id)) return
        val stop = PendingIntent.getBroadcast(app, 0, chatTimerIntent(app, record.id, ChatTimerReceiver.STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(app, 0, Intent(app, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        if (record.reminderTitle != null) {
            val notification = NotificationCompat.Builder(app, CHANNEL).setSmallIcon(LamiNotificationIcons.smallIcon(app))
                .setContentTitle("リマインダー").setContentText(record.reminderTitle)
                .setStyle(NotificationCompat.BigTextStyle().bigText(record.reminderTitle))
                .setCategory(Notification.CATEGORY_REMINDER).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setContentIntent(open).setDeleteIntent(stop).setAutoCancel(true).setSilent(!audible).build()
            manager.notify(tag(record.id), 1, notification)
            return
        }
        val notification = NotificationCompat.Builder(app, CHANNEL).setSmallIcon(LamiNotificationIcons.smallIcon(app))
            .setContentTitle("タイマー終了").setContentText("${chatTimerDurationLabel(record.durationMs)}のタイマーが終了しました。")
            .setCategory(Notification.CATEGORY_ALARM).setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(open).setDeleteIntent(stop).setAutoCancel(false)
            .addAction(0, "停止", stop)
            .setTimeoutAfter(60_000).setSilent(!audible).build()
        if (audible) notification.flags = notification.flags or Notification.FLAG_INSISTENT
        manager.notify(tag(record.id), 1, notification)
    }
    companion object {
        const val CHANNEL = "chat_timer_finished_v1"
        fun tag(id: String) = "chat-timer:$id"
    }
}

class ChatTimerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val id = intent.data?.takeIf { it.scheme == "lami" && it.authority == "chat-timer" }?.lastPathSegment ?: return
        if (runCatching { UUID.fromString(id).toString() }.getOrNull() != id || action !in listOf(FIRE, STOP)) return
        val result = goAsync()
        executor.execute {
            try { if (action == FIRE) ChatTimers(context).dispatch(id) else ChatTimers(context).stop(id) }
            catch (_: Exception) { Log.w("ChatTimer", "Could not handle a timer") }
            finally { result.finish() }
        }
    }
    internal companion object {
        const val FIRE = "io.github.ninbyo02.lami.CHAT_TIMER_FINISHED"
        const val STOP = "io.github.ninbyo02.lami.CHAT_TIMER_STOP"
        val executor = Executors.newCachedThreadPool()
    }
}

class ChatTimerRestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIME_CHANGED,
                AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED)) return
        val result = goAsync()
        ChatTimerReceiver.executor.execute {
            try { ChatTimers(context).restore() } catch (_: Exception) { Log.w("ChatTimer", "Could not restore timers") }
            finally { result.finish() }
        }
    }
}
