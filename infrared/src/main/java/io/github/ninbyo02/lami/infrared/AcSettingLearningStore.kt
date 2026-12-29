package io.github.ninbyo02.lami.infrared

import android.content.Context
import android.content.SharedPreferences
import io.github.ninbyo02.remotest.RemoSignal
import java.io.IOException

/** Isolated analysis storage; it never writes IrRemoteDevice, actions, or desired AC settings. */
class AcSettingLearningStore internal constructor(
    private val preferences: SharedPreferences,
    private val beforeCommit: () -> Unit,
) {
    constructor(preferences: SharedPreferences) : this(preferences, {})
    constructor(context: Context) : this(context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE))

    fun load(deviceId: String, mode: AcLearningMode, timerMinutes: Int? = null): AcSettingLearningSession? = synchronized(lock) {
        require(deviceId.isNotBlank())
        matchingSession(decode(readRaw()), deviceId, mode, timerMinutes)
    }

    fun loadAll(deviceId: String): List<AcSettingLearningSession> = synchronized(lock) {
        require(deviceId.isNotBlank())
        decode(readRaw()).filter { it.deviceId == deviceId }
    }

    /** A different timer duration creates or resumes another session; it never relabels raw. */
    fun loadOrCreate(deviceId: String, remoteModelId: String?, mode: AcLearningMode, timerMinutes: Int? = null): AcSettingLearningSession = synchronized(lock) {
        val before = readRaw()
        val sessions = decode(before)
        val existing = matchingSession(sessions, deviceId, mode, timerMinutes)
        if (existing != null) {
            if (existing.remoteModelId != remoteModelId) throw IOException("収集開始時とリモコンの型番が異なります。元の収集データは保持されています。")
            existing
        } else {
            val session = newAcSettingLearningSession(deviceId, remoteModelId, mode, timerMinutes = timerMinutes)
            write(before, sessions + session)
            session
        }
    }

    fun selectStep(expectedSession: AcSettingLearningSession, stepId: String): AcSettingLearningSession =
        update(expectedSession) { selectAcLearningStep(it, stepId) }

    fun saveDraft(
        expectedSession: AcSettingLearningSession,
        signal: RemoSignal,
        endpoint: String,
        pressedButton: String,
        previousSignal: RemoSignal? = null,
    ): AcSettingLearningSession = update(expectedSession) {
        appendAcLearningDraft(it, signal, endpoint, pressedButton, previousSignal)
    }

    fun confirm(expectedSession: AcSettingLearningSession, captureId: String, acknowledgeSameSignal: Boolean = false): AcSettingLearningSession =
        update(expectedSession) { confirmAcLearningCapture(it, captureId, acknowledgeSameSignal) }

    /** Keep a reviewed capture current while it is registered with the device. */
    internal fun <T> withCurrentSession(expected: AcSettingLearningSession, action: () -> T): T = synchronized(lock) {
        requireCurrentSession(decode(readRaw()), expected)
        action()
    }

    /** Used only for an explicitly removed device (including fixture-only test cleanup). */
    fun removeDeviceSessions(deviceId: String) = synchronized(lock) {
        require(deviceId.isNotBlank())
        val before = readRaw()
        val sessions = decode(before)
        val remaining = sessions.filterNot { it.deviceId == deviceId }
        if (remaining.size != sessions.size) write(before, remaining)
    }

    private fun update(expected: AcSettingLearningSession, transform: (AcSettingLearningSession) -> AcSettingLearningSession): AcSettingLearningSession = synchronized(lock) {
        val before = readRaw()
        val sessions = decode(before)
        val updated = transform(requireCurrentSession(sessions, expected))
        write(before, sessions.map { if (it.id == updated.id) updated else it })
        updated
    }

    private fun requireCurrentSession(sessions: List<AcSettingLearningSession>, expected: AcSettingLearningSession): AcSettingLearningSession {
        val current = sessions.singleOrNull { it.id == expected.id }
            ?: throw IOException("収集データが見つかりません。元のデータは保持されています。")
        if (current != expected) throw IOException("収集データが別の画面で変更されました。読み直してから操作してください。元のデータは保持されています。")
        return current
    }

    private fun readRaw(): String? = try { preferences.getString(STORAGE_KEY, null) } catch (error: ClassCastException) {
        throw IOException("収集データの保存形式が不正です。元のデータは保持されています。", error)
    }
    private fun decode(raw: String?): List<AcSettingLearningSession> = raw?.let(AcSettingLearningJson::decode) ?: emptyList()

    private fun matchingSession(sessions: List<AcSettingLearningSession>, deviceId: String, mode: AcLearningMode, timerMinutes: Int?): AcSettingLearningSession? {
        require(deviceId.isNotBlank())
        require(timerMinutes == null || (mode.requiresTimerMinutes && timerMinutes in AC_LEARNING_TIMER_MINUTES)) { "収集するタイマー時間が不正です。" }
        val matching = sessions.filter { it.deviceId == deviceId && it.mode == mode && (timerMinutes == null || it.timerMinutes == timerMinutes) }
        if (!mode.requiresTimerMinutes || timerMinutes != null) return matching.singleOrNull()
        // A time-free legacy call resumes the most recently updated duration; read-only.
        return matching.withIndex().maxWithOrNull(compareBy<IndexedValue<AcSettingLearningSession>> { it.value.updatedAtEpochMillis }.thenBy { it.index })?.value
    }

    private fun write(before: String?, sessions: List<AcSettingLearningSession>) {
        val encoded = AcSettingLearningJson.encode(sessions)
        beforeCommit()
        if (readRaw() != before) throw IOException("保存前に収集データが変更されました。読み直してから操作してください。")
        val saved = try { preferences.edit().putString(STORAGE_KEY, encoded).commit() } catch (error: RuntimeException) {
            restore(before)
            throw IOException("収集データを保存できませんでした。元のデータを復元しました。", error)
        }
        if (!saved) {
            // SharedPreferences may update its in-memory map even if the disk commit fails.
            restore(before)
            throw IOException("収集データを保存できませんでした。元のデータを復元しました。")
        }
    }

    private fun restore(before: String?) {
        try {
            val editor = preferences.edit()
            if (before == null) editor.remove(STORAGE_KEY) else editor.putString(STORAGE_KEY, before)
            if (!editor.commit()) throw IOException("元の収集データの復元を端末に保存できませんでした。保存領域を確認してください。")
        } catch (error: RuntimeException) {
            throw IOException("元の収集データを復元できませんでした。保存領域を確認してください。", error)
        }
    }

    companion object {
        const val PREFERENCES_NAME = "lami_ac_learning"
        const val STORAGE_KEY = "ac_learning_sessions"
        private val lock = Any()
    }
}
