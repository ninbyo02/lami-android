package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.util.UUID

/** Collection for later protocol analysis, never a playable remote action or proof of learning. */
enum class AcLearningMode {
    TEMPERATURE, SWING, DIRECTION, TIMER_ON, TIMER_OFF, TIMER_CANCEL;

    val requiresTimerMinutes: Boolean get() = this in listOf(TIMER_ON, TIMER_OFF, TIMER_CANCEL)
}

enum class AcLearningPrerequisite(val label: String) {
    NONE("追加の前提なし"), OPERATING("運転中"), STOPPED("停止中"),
    ON_TIMER_SET("入タイマーだけを設定した後"), OFF_TIMER_SET("切タイマーだけを設定した後"),
}

const val DEFAULT_AC_LEARNING_TIMER_MINUTES = 60
val AC_LEARNING_TIMER_MINUTES: List<Int> = (30..600 step 30).toList() + (660..1440 step 60).toList()

fun acLearningTimerLabel(minutes: Int): String {
    require(minutes in AC_LEARNING_TIMER_MINUTES) { "タイマーは0.5〜10時間を0.5時間刻み、11〜24時間を1時間刻みで選んでください。" }
    return if (minutes % 60 == 0) "${minutes / 60}時間" else "${minutes / 60}.5時間"
}

/** Requested collection conditions, not a measurement of the appliance or remote display. */
data class AcLearningConditionSnapshot(
    val label: String,
    val timerMinutes: Int?,
    val prerequisite: AcLearningPrerequisite,
)

data class AcLearningStep(
    val id: String,
    val mode: AcLearningMode,
    val temperatureHalfDegrees: Int?,
    val repeatIndex: Int,
    val timerMinutes: Int? = null,
    val prerequisite: AcLearningPrerequisite = AcLearningPrerequisite.NONE,
) {
    val temperatureLabel: String? get() = temperatureHalfDegrees?.let { "${it / 2}.${if (it % 2 == 0) 0 else 5}℃" }
    val label: String get() = when (mode) {
        AcLearningMode.TEMPERATURE -> "冷房 $temperatureLabel・風量自動・タイマーなし（${repeatIndex}回目）"
        AcLearningMode.SWING -> "スイング（${repeatIndex}回目）"
        AcLearningMode.DIRECTION -> "風向・冷房26.0℃・風量自動・タイマーなし・スイング停止・運転中（${repeatIndex}回目）"
        AcLearningMode.TIMER_ON -> "入タイマー${timerLabel}・冷房26.0℃・風量自動・停止中（${repeatIndex}回目）"
        AcLearningMode.TIMER_OFF -> "切タイマー${timerLabel}・冷房26.0℃・風量自動・運転中（${repeatIndex}回目）"
        AcLearningMode.TIMER_CANCEL -> "${prerequisite.label}：${timerLabel}・冷房26.0℃・風量自動・とりけし（${repeatIndex}回目）"
    }
    val pressedButton: String get() = when (mode) {
        AcLearningMode.TEMPERATURE -> "温度調節：$temperatureLabel"
        AcLearningMode.SWING -> "スイング"
        AcLearningMode.DIRECTION -> "風向"
        AcLearningMode.TIMER_ON -> "入タイマー"
        AcLearningMode.TIMER_OFF -> "切タイマー"
        AcLearningMode.TIMER_CANCEL -> "とりけし"
    }
    val timerLabel: String? get() = timerMinutes?.let(::acLearningTimerLabel)
    val conditionSnapshot: AcLearningConditionSnapshot get() = AcLearningConditionSnapshot(label, timerMinutes, prerequisite)
    val guide: String get() = when (mode) {
        AcLearningMode.TEMPERATURE -> "冷房・風量自動・タイマーなしで、元リモコンの温度表示を${temperatureLabel}にして取得してください。"
        AcLearningMode.SWING -> "元リモコンのスイングを短く1回押してから取得します。開始・停止状態は判定しません。"
        AcLearningMode.DIRECTION -> "冷房26.0℃・風量自動・タイマーなしで運転し、スイングを停止してから、風向を短く1回押して取得します。上下5段階のどの位置かは推定しません。"
        AcLearningMode.TIMER_ON -> "元リモコンを冷房26.0℃・風量自動にして停止し、毎回、両方の予約をいったん解除してください。時間は「入タイマー」ボタンで${timerLabel}に合わせます。ボタンを離して約3秒後、予約表示が点滅から点灯に変わって送信されてから取得します。2回目も同じ時間を設定し直してください。"
        AcLearningMode.TIMER_OFF -> "冷房26.0℃・風量自動で運転し、毎回、両方の予約をいったん解除してください。時間は「切タイマー」ボタンで${timerLabel}に合わせます。ボタンを離して約3秒後、予約表示が点滅から点灯に変わって送信されてから取得します。2回目も同じ時間を設定し直してください。"
        AcLearningMode.TIMER_CANCEL -> {
            val timer = if (prerequisite == AcLearningPrerequisite.ON_TIMER_SET) "入" else "切"
            val power = if (prerequisite == AcLearningPrerequisite.ON_TIMER_SET) "停止中" else "運転中"
            "冷房26.0℃・風量自動・${power}で、両方の予約をいったん解除し、${timer}タイマーだけを${timerLabel}に設定してください。約3秒後の送信完了後に「とりけし」を短く1回押し、予約表示が消えてから取得します。毎回この前提を作り直してください。"
        }
    }
}

fun acLearningSteps(mode: AcLearningMode, timerMinutes: Int? = null): List<AcLearningStep> {
    val minutes = if (mode.requiresTimerMinutes) (timerMinutes ?: DEFAULT_AC_LEARNING_TIMER_MINUTES).also {
        require(it in AC_LEARNING_TIMER_MINUTES) { "収集するタイマー時間が対応範囲ではありません。" }
    } else null.also { require(timerMinutes == null) { "この収集ではタイマー時間を指定できません。" } }
    return when (mode) {
    AcLearningMode.TEMPERATURE -> (1..2).flatMap { repeat ->
        listOf(52, 53, 54).map { halfDegrees -> AcLearningStep("temperature-$halfDegrees-$repeat", mode, halfDegrees, repeat) }
    }
    AcLearningMode.SWING -> (1..2).map { AcLearningStep("swing-$it", mode, null, it) }
    AcLearningMode.DIRECTION -> (1..2).map { AcLearningStep("direction-$it", mode, null, it, prerequisite = AcLearningPrerequisite.OPERATING) }
    AcLearningMode.TIMER_ON -> (1..2).map { AcLearningStep("timer-on-$it", mode, null, it, minutes, AcLearningPrerequisite.STOPPED) }
    AcLearningMode.TIMER_OFF -> (1..2).map { AcLearningStep("timer-off-$it", mode, null, it, minutes, AcLearningPrerequisite.OPERATING) }
    AcLearningMode.TIMER_CANCEL -> listOf(AcLearningPrerequisite.ON_TIMER_SET, AcLearningPrerequisite.OFF_TIMER_SET).flatMap { prerequisite ->
        val prefix = if (prerequisite == AcLearningPrerequisite.ON_TIMER_SET) "on" else "off"
        (1..2).map { AcLearningStep("timer-cancel-$prefix-$it", mode, null, it, minutes, prerequisite) }
    }
    }
}

data class AcLearningQuality(
    val blockers: List<String>,
    val warnings: List<String>,
    val sameAsPreviousResponse: Boolean,
) {
    val canConfirm: Boolean get() = blockers.isEmpty()
}

/** An exact buffered-response comparison, not a protocol decoder or freshness guarantee. */
fun acLearningRawFingerprint(signal: RemoSignal): String {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update("${signal.format}|${signal.freq}|${signal.data.size}|".toByteArray(Charsets.UTF_8))
    signal.data.forEach { value ->
        digest.update((value ushr 24).toByte())
        digest.update((value ushr 16).toByte())
        digest.update((value ushr 8).toByte())
        digest.update(value.toByte())
    }
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}

fun inspectAcLearningCapture(signal: RemoSignal, previousResponseFingerprint: String? = null): AcLearningQuality {
    val blockers = mutableListOf<String>()
    if (signal.data.isEmpty()) blockers += "時間区間がありません。取り直してください。"
    if (signal.data.any { it <= 0 }) blockers += "0以下の時間区間があります。波形を変更せず、取り直してください。"
    if (signal.data.withIndex().any { (index, value) -> index % 2 == 0 && value == 65_535 }) blockers += "65,535 µs のON区間があります。受信の上限に達した可能性があるため、取り直してください。"
    if (signal.data.withIndex().any { (index, value) -> index % 2 == 0 && value >= 20_000 }) {
        blockers += "20 ms以上の長いON区間があります。取り直してください。"
    }
    if (signal.data.sumOf { it.toLong() } >= 2_000_000L) blockers += "信号全体が2秒以上あります。取り直してください。"
    val same = previousResponseFingerprint != null && acLearningRawFingerprint(signal) == previousResponseFingerprint
    val warnings = mutableListOf<String>()
    if (signal.data.withIndex().any { (index, value) -> index % 2 == 1 && value == 65_535 }) {
        warnings += "65,535 µs のOFF区間があります。正常な間隔か受信の上限かは未確認です。元の値を保持して収集します。"
    }
    if (same) warnings += "前の応答と同じデータです。新しく受信した証明はありません。元のリモコンを押し直したことを確認してください。"
    return AcLearningQuality(blockers, warnings, same)
}

data class AcLearningCapture(
    val id: String,
    val stepId: String,
    val signal: RemoSignal,
    val endpoint: String,
    val receivedAtEpochMillis: Long,
    val pressedButton: String,
    val previousResponseFingerprint: String? = null,
    val confirmed: Boolean = false,
    val confirmedAtEpochMillis: Long? = null,
    val sameSignalAcknowledged: Boolean = false,
    /** null only for preserved version-1 temperature/swing captures. */
    val condition: AcLearningConditionSnapshot? = null,
) {
    val quality: AcLearningQuality get() = inspectAcLearningCapture(signal, previousResponseFingerprint)
}

data class AcSettingLearningSession(
    val id: String,
    val deviceId: String,
    val remoteModelId: String?,
    val mode: AcLearningMode,
    val currentStepId: String,
    val createdAtEpochMillis: Long,
    val updatedAtEpochMillis: Long,
    val revision: Int = 0,
    val captures: List<AcLearningCapture> = emptyList(),
    /** Current accepted sample per step. Older confirmed captures stay in captures as history. */
    val acceptedCaptureIds: Map<String, String> = emptyMap(),
    /** Immutable per session; choosing another duration opens a separate session. */
    val timerMinutes: Int? = null,
) {
    val steps: List<AcLearningStep> get() = acLearningSteps(mode, timerMinutes)
    val currentStep: AcLearningStep get() = steps.single { it.id == currentStepId }
    val isComplete: Boolean get() = steps.all { acceptedCaptureForStep(it.id) != null }
    fun captureForStep(stepId: String): AcLearningCapture? = captures.lastOrNull { it.stepId == stepId }
    fun acceptedCaptureForStep(stepId: String): AcLearningCapture? =
        acceptedCaptureIds[stepId]?.let { id -> captures.singleOrNull { it.id == id && it.stepId == stepId && it.confirmed } }
}

fun newAcSettingLearningSession(
    deviceId: String,
    remoteModelId: String?,
    mode: AcLearningMode,
    nowEpochMillis: Long = System.currentTimeMillis(),
    sessionId: String = UUID.randomUUID().toString(),
    timerMinutes: Int? = null,
): AcSettingLearningSession = AcSettingLearningSession(
    sessionId, deviceId, remoteModelId, mode, acLearningSteps(mode, timerMinutes).first().id, nowEpochMillis, nowEpochMillis,
    timerMinutes = if (mode.requiresTimerMinutes) timerMinutes ?: DEFAULT_AC_LEARNING_TIMER_MINUTES else null,
).also { validateAcLearningSessions(listOf(it)) }

fun selectAcLearningStep(session: AcSettingLearningSession, stepId: String, nowEpochMillis: Long = System.currentTimeMillis()): AcSettingLearningSession {
    require(session.steps.any { it.id == stepId }) { "収集手順が見つかりません。" }
    return revised(session, nowEpochMillis).copy(currentStepId = stepId)
}

fun appendAcLearningDraft(
    session: AcSettingLearningSession,
    signal: RemoSignal,
    endpoint: String,
    pressedButton: String,
    previousSignal: RemoSignal? = null,
    nowEpochMillis: Long = System.currentTimeMillis(),
    captureId: String = UUID.randomUUID().toString(),
): AcSettingLearningSession {
    val previous = previousSignal ?: session.captures.lastOrNull()?.signal
    val capture = AcLearningCapture(captureId, session.currentStepId,
        signal.copy(data = signal.data.toList()), endpoint, nowEpochMillis, pressedButton,
        previous?.let(::acLearningRawFingerprint), condition = session.currentStep.conditionSnapshot)
    return revised(session, nowEpochMillis).copy(
        captures = session.captures + capture,
        // A retake must itself be reviewed; a previously collected sample remains only in history.
        acceptedCaptureIds = session.acceptedCaptureIds - session.currentStepId,
    ).also { validateAcLearningSessions(listOf(it)) }
}

fun confirmAcLearningCapture(
    session: AcSettingLearningSession,
    captureId: String,
    acknowledgeSameSignal: Boolean = false,
    nowEpochMillis: Long = System.currentTimeMillis(),
): AcSettingLearningSession {
    val sample = session.captureForStep(session.currentStepId)
    require(sample != null && sample.id == captureId && !sample.confirmed) { "現在の手順で最後に取得したデータを確認してください。" }
    require(sample.quality.canConfirm) { sample.quality.blockers.joinToString("\n") }
    require(!sample.quality.sameAsPreviousResponse || acknowledgeSameSignal) { "前の応答と同じデータです。明示的な確認が必要です。" }
    require(nowEpochMillis >= sample.receivedAtEpochMillis) { "確認日時が受信日時より前です。" }
    val accepted = session.acceptedCaptureIds + (sample.stepId to sample.id)
    val steps = session.steps
    val index = steps.indexOfFirst { it.id == session.currentStepId }
    val next = (steps.drop(index + 1) + steps.take(index + 1)).firstOrNull { it.id !in accepted }?.id ?: session.currentStepId
    return revised(session, nowEpochMillis).copy(
        captures = session.captures.map { if (it.id == sample.id) it.copy(confirmed = true,
            confirmedAtEpochMillis = nowEpochMillis, sameSignalAcknowledged = sample.quality.sameAsPreviousResponse && acknowledgeSameSignal) else it },
        acceptedCaptureIds = accepted,
        currentStepId = next,
    ).also { validateAcLearningSessions(listOf(it)) }
}

private fun revised(session: AcSettingLearningSession, now: Long): AcSettingLearningSession {
    validateAcLearningSessions(listOf(session))
    require(now >= session.updatedAtEpochMillis && session.revision < Int.MAX_VALUE) { "収集データの日時または更新番号が不正です。" }
    return session.copy(revision = session.revision + 1, updatedAtEpochMillis = now)
}

/** Versioned, bounded analysis-only document. No decoder repairs and no frequency overrides. */
object AcSettingLearningJson {
    const val MAX_JSON_BYTES = 2 * 1024 * 1024
    const val MAX_SESSIONS = 256
    const val MAX_CAPTURES_PER_SESSION = 256
    const val MAX_INTERVALS_PER_CAPTURE = 8192

    @Throws(IOException::class)
    fun encode(sessions: List<AcSettingLearningSession>): String = documentOperation {
        validateAcLearningSessions(sessions)
        val array = JSONArray()
        sessions.forEach { session ->
            val captures = JSONArray()
            session.captures.forEach { capture ->
                captures.put(JSONObject().put("id", capture.id).put("stepId", capture.stepId)
                    .put("signal", JSONObject(capture.signal.toJson())).put("endpoint", capture.endpoint)
                    .put("receivedAtEpochMillis", capture.receivedAtEpochMillis).put("pressedButton", capture.pressedButton)
                    .put("previousResponseFingerprint", capture.previousResponseFingerprint ?: JSONObject.NULL)
                    .put("confirmed", capture.confirmed).put("confirmedAtEpochMillis", capture.confirmedAtEpochMillis ?: JSONObject.NULL)
                    .put("sameSignalAcknowledged", capture.sameSignalAcknowledged)
                    .put("condition", capture.condition?.let(::writeCondition) ?: JSONObject.NULL))
            }
            array.put(JSONObject().put("id", session.id).put("deviceId", session.deviceId).put("remoteModelId", session.remoteModelId ?: JSONObject.NULL)
                .put("mode", session.mode.name).put("currentStepId", session.currentStepId)
                .put("createdAtEpochMillis", session.createdAtEpochMillis).put("updatedAtEpochMillis", session.updatedAtEpochMillis)
                .put("revision", session.revision).put("captures", captures).put("acceptedCaptureIds", JSONObject(session.acceptedCaptureIds))
                .put("timerMinutes", session.timerMinutes ?: JSONObject.NULL))
        }
        JSONObject().put("version", 2).put("sessions", array).toString().also(::checkSize)
    }

    @Throws(IOException::class)
    fun decode(json: String): List<AcSettingLearningSession> = documentOperation {
        checkSize(json)
        AcLearningStrictJson(json).validate()
        val tokenizer = JSONTokener(json)
        val root = tokenizer.nextValue()
        require(root is JSONObject && tokenizer.nextClean() == '\u0000') { "収集データは1個のJSONオブジェクトである必要があります。" }
        keys(root, setOf("version", "sessions"))
        val version = integer(root, "version")
        require(version == 1 || version == 2) { "対応していない収集データのバージョンです。" }
        val sessions = root.getJSONArray("sessions")
        require(sessions.length() <= MAX_SESSIONS) { "収集セッションの数が上限を超えています。" }
        List(sessions.length()) { index ->
            val item = sessions.getJSONObject(index)
            keys(item, setOf("id", "deviceId", "remoteModelId", "mode", "currentStepId", "createdAtEpochMillis", "updatedAtEpochMillis", "revision", "captures", "acceptedCaptureIds") +
                if (version == 2) setOf("timerMinutes") else emptySet())
            val mode = AcLearningMode.valueOf(string(item, "mode"))
            require(version == 2 || mode in listOf(AcLearningMode.TEMPERATURE, AcLearningMode.SWING)) { "旧形式にはこの収集種類を保存できません。" }
            val timerMinutes = if (version == 1 || item.isNull("timerMinutes")) null else integer(item, "timerMinutes")
            val samples = item.getJSONArray("captures")
            require(samples.length() <= MAX_CAPTURES_PER_SESSION) { "受信履歴の数が上限を超えています。" }
            val captures = List(samples.length()) { sampleIndex ->
                val sample = samples.getJSONObject(sampleIndex)
                keys(sample, setOf("id", "stepId", "signal", "endpoint", "receivedAtEpochMillis", "pressedButton", "previousResponseFingerprint", "confirmed", "confirmedAtEpochMillis", "sameSignalAcknowledged") +
                    if (version == 2) setOf("condition") else emptySet())
                val signal = sample.getJSONObject("signal")
                keys(signal, setOf("format", "freq", "data"))
                require(signal.getJSONArray("data").length() <= MAX_INTERVALS_PER_CAPTURE) { "信号の区間数が上限を超えています。" }
                AcLearningCapture(string(sample, "id"), string(sample, "stepId"), RemoSignal.parse(signal.toString()),
                    string(sample, "endpoint"), long(sample, "receivedAtEpochMillis"), string(sample, "pressedButton"),
                    nullableString(sample, "previousResponseFingerprint"), boolean(sample, "confirmed"),
                    if (sample.isNull("confirmedAtEpochMillis")) null else long(sample, "confirmedAtEpochMillis"),
                    boolean(sample, "sameSignalAcknowledged"),
                    if (version == 1 || sample.isNull("condition")) null else readCondition(sample.getJSONObject("condition")))
            }
            val accepted = item.getJSONObject("acceptedCaptureIds")
            val mapping = accepted.keys().asSequence().associateWith { string(accepted, it) }
            AcSettingLearningSession(string(item, "id"), string(item, "deviceId"), nullableString(item, "remoteModelId"),
                mode, string(item, "currentStepId"),
                long(item, "createdAtEpochMillis"), long(item, "updatedAtEpochMillis"), integer(item, "revision"), captures, mapping, timerMinutes)
        }.also(::validateAcLearningSessions)
    }

    private fun keys(item: JSONObject, expected: Set<String>) {
        require(item.keys().asSequence().toSet() == expected) { "収集データの項目が不足しているか、未知の項目があります。" }
    }
    private fun writeCondition(condition: AcLearningConditionSnapshot): JSONObject = JSONObject().put("label", condition.label)
        .put("timerMinutes", condition.timerMinutes ?: JSONObject.NULL).put("prerequisite", condition.prerequisite.name)
    private fun readCondition(item: JSONObject): AcLearningConditionSnapshot {
        keys(item, setOf("label", "timerMinutes", "prerequisite"))
        return AcLearningConditionSnapshot(string(item, "label"), if (item.isNull("timerMinutes")) null else integer(item, "timerMinutes"),
            AcLearningPrerequisite.valueOf(string(item, "prerequisite")))
    }
    private fun string(item: JSONObject, key: String): String = item.get(key).also { require(it is String) { "$key は文字列である必要があります。" } } as String
    private fun nullableString(item: JSONObject, key: String): String? = if (item.isNull(key)) null else string(item, key)
    private fun boolean(item: JSONObject, key: String): Boolean = item.get(key).also { require(it is Boolean) { "$key は真偽値である必要があります。" } } as Boolean
    private fun long(item: JSONObject, key: String): Long {
        val value = item.get(key)
        require(value is Int || value is Long) { "$key は整数である必要があります。" }
        return (value as Number).toLong()
    }
    private fun integer(item: JSONObject, key: String): Int = long(item, key).also { require(it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) }.toInt()
    private fun checkSize(json: String) { require(json.toByteArray(Charsets.UTF_8).size <= MAX_JSON_BYTES) { "収集データが上限の2 MiBを超えています。" } }
    private inline fun <T> documentOperation(operation: () -> T): T = try { operation() } catch (error: Exception) {
        throw IOException("解析用の収集データを読み書きできません。元のデータは保持されています。${error.message.orEmpty()}", error)
    }
}

private fun validateAcLearningSessions(sessions: List<AcSettingLearningSession>) {
    require(sessions.size <= AcSettingLearningJson.MAX_SESSIONS)
    val sessionIds = HashSet<String>()
    val captureIds = HashSet<String>()
    val targets = HashSet<Triple<String, AcLearningMode, Int?>>()
    var totalIntervals = 0L
    sessions.forEach { session ->
        require(isUuid(session.id) && sessionIds.add(session.id)) { "収集セッションIDが不正か重複しています。" }
        require(validText(session.deviceId, 160) && (session.remoteModelId == null || validText(session.remoteModelId, 160)) && targets.add(Triple(session.deviceId, session.mode, session.timerMinutes))) { "機器・型番・収集種類・時間が不正か重複しています。" }
        require(if (session.mode.requiresTimerMinutes) session.timerMinutes != null && session.timerMinutes in AC_LEARNING_TIMER_MINUTES else session.timerMinutes == null) { "収集するタイマー時間が不正です。" }
        require(session.createdAtEpochMillis > 0 && session.updatedAtEpochMillis >= session.createdAtEpochMillis && session.revision >= 0)
        val stepIds = session.steps.mapTo(HashSet()) { it.id }
        require(session.currentStepId in stepIds && session.captures.size <= AcSettingLearningJson.MAX_CAPTURES_PER_SESSION)
        session.captures.forEach { capture ->
            require(isUuid(capture.id) && captureIds.add(capture.id) && capture.stepId in stepIds) { "受信IDまたは収集手順が不正か重複しています。" }
            require(capture.receivedAtEpochMillis in session.createdAtEpochMillis..session.updatedAtEpochMillis && validText(capture.pressedButton, 160))
            val condition = capture.condition
            if (condition == null) require(session.mode in listOf(AcLearningMode.TEMPERATURE, AcLearningMode.SWING)) { "取得時の条件がありません。" }
            else {
                val expected = session.steps.single { it.id == capture.stepId }.conditionSnapshot
                // The original wording is an audit snapshot, not a schema key. Future wording
                // changes must not invalidate or relabel previously collected material.
                require(validText(condition.label, 300) && condition.timerMinutes == expected.timerMinutes && condition.prerequisite == expected.prerequisite) {
                    "取得時の条件が収集セッションと一致しません。"
                }
            }
            val endpoint = URI(capture.endpoint)
            require(capture.endpoint.length <= 1024 && endpoint.scheme == "http" && endpoint.host != null && endpoint.rawUserInfo == null &&
                endpoint.rawQuery == null && endpoint.rawFragment == null && endpoint.path == "/messages" && (endpoint.port == -1 || endpoint.port in 1..65535)) { "取得元のURLが不正です。" }
            require(capture.signal.data.size <= AcSettingLearningJson.MAX_INTERVALS_PER_CAPTURE)
            totalIntervals += capture.signal.data.size
            require(totalIntervals <= 200_000L) { "収集した信号の総区間数が上限を超えています。" }
            RemoSignal(capture.signal.format, capture.signal.freq, capture.signal.data)
            require(capture.previousResponseFingerprint == null || capture.previousResponseFingerprint.matches(Regex("[0-9a-f]{64}")))
            require(capture.confirmed == (capture.confirmedAtEpochMillis != null))
            require(capture.confirmedAtEpochMillis == null || capture.confirmedAtEpochMillis in capture.receivedAtEpochMillis..session.updatedAtEpochMillis)
            require(!capture.sameSignalAcknowledged || (capture.confirmed && capture.quality.sameAsPreviousResponse))
            require(!capture.confirmed || (capture.quality.canConfirm && (!capture.quality.sameAsPreviousResponse || capture.sameSignalAcknowledged))) { "問題のある受信データを収集済みにすることはできません。" }
        }
        session.acceptedCaptureIds.forEach { (stepId, captureId) ->
            require(stepId in stepIds && session.captures.any { it.id == captureId && it.stepId == stepId && it.confirmed }) { "収集済みの受信データが見つかりません。" }
        }
        stepIds.forEach { stepId ->
            val latest = session.captureForStep(stepId)
            require(if (latest?.confirmed == true) session.acceptedCaptureIds[stepId] == latest.id else stepId !in session.acceptedCaptureIds) {
                "現在の受信データと収集済みの記録が一致しません。"
            }
        }
    }
}

private fun validText(value: String, max: Int): Boolean = value.isNotBlank() && value.length <= max && value.none { it < ' ' }
private fun isUuid(value: String): Boolean = try { UUID.fromString(value).toString() == value } catch (_: IllegalArgumentException) { false }

/** org.json also accepts JavaScript-like input; reject it and duplicate keys before decoding. */
private class AcLearningStrictJson(private val source: String) {
    private var index = 0
    fun validate() { value(0); whitespace(); require(index == source.length) { "JSONの末尾に余分なデータがあります。" } }
    private fun value(depth: Int) {
        require(depth <= 32) { "JSONの入れ子が深すぎます。" }
        whitespace()
        when (peek()) {
            '{' -> {
                index++; whitespace(); val names = HashSet<String>()
                if (peek() == '}') { index++; return }
                while (true) {
                    whitespace(); val keyStart = index; quoted(); val key = JSONTokener(source.substring(keyStart, index)).nextValue() as String
                    require(names.add(key)) { "JSONの項目が重複しています。" }
                    whitespace(); expect(':'); value(depth + 1); whitespace()
                    if (peek() == '}') { index++; break }; expect(',')
                }
            }
            '[' -> {
                index++; whitespace(); if (peek() == ']') { index++; return }
                while (true) { value(depth + 1); whitespace(); if (peek() == ']') { index++; break }; expect(',') }
            }
            '"' -> quoted()
            't' -> literal("true")
            'f' -> literal("false")
            'n' -> literal("null")
            '-', in '0'..'9' -> {
                if (peek() == '-') index++
                require(peek() in '0'..'9') { "JSONの整数が不正です。" }
                if (peek() == '0') index++ else while (peek() in '0'..'9') index++
                require(peek() !in '0'..'9' && peek() != '.' && peek() != 'e' && peek() != 'E') { "整数以外の数値は使用できません。" }
            }
            else -> error("JSONの構文が不正です。")
        }
    }
    private fun quoted() {
        expect('"')
        while (index < source.length) {
            val char = source[index++]
            if (char == '"') return
            require(char >= ' ') { "JSON文字列に制御文字があります。" }
            if (char == '\\') {
                require(index < source.length)
                when (source[index++]) {
                    '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> Unit
                    'u' -> repeat(4) { require(index < source.length && source[index++] in "0123456789abcdefABCDEF") }
                    else -> error("JSON文字列のエスケープが不正です。")
                }
            }
        }
        error("JSON文字列が閉じられていません。")
    }
    private fun literal(value: String) { require(source.startsWith(value, index)); index += value.length }
    private fun whitespace() { while (index < source.length && source[index] in " \t\r\n") index++ }
    private fun peek(): Char = source.getOrNull(index) ?: '\u0000'
    private fun expect(char: Char) { require(peek() == char) { "JSONの構文が不正です。" }; index++ }
}
