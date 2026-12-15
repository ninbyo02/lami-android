package io.github.ninbyo02.lami.sesame

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal enum class SesameOperationOutcome {
    CONFIRMED,
    ALREADY_SATISFIED,
    UNKNOWN,
    FAILED,
    CANCELLED,
}

/** An unprepared request has no ownership of a controller observation or another action's ID. */
internal fun unpreparedSesameCancellation(
    requestId: String,
    registration: SesameRegistration?,
    action: SesameAction?,
    completedAtMs: Long,
): SesameOperationResult = SesameOperationResult(
    operationId = requestId,
    registration = registration,
    action = action,
    outcome = SesameOperationOutcome.CANCELLED,
    snapshot = null,
    completedAtMs = completedAtMs,
    commandAttempted = false,
    safeMessage = "今回の依頼を取り消しました。鍵の操作は送信していません。",
)

/**
 * A completed local operation, containing public registration details and observations only.
 * No credential, response body, exception, or pending authorization belongs in this value.
 */
internal data class SesameOperationResult(
    val operationId: String,
    val registration: SesameRegistration?,
    val action: SesameAction?,
    val outcome: SesameOperationOutcome,
    val snapshot: SesameSnapshot?,
    val completedAtMs: Long,
    val commandAttempted: Boolean,
    val safeMessage: String,
) {
    /** Shared by cards, chat, and speech so an incomplete result has one visible meaning. */
    val displayOutcome: SesameOperationOutcome get() = reportedOutcome()

    /** This is deterministic local text, not a new model response or an instruction to operate. */
    fun formatChatMessage(timeZone: TimeZone = TimeZone.getDefault()): String {
        val reported = displayOutcome
        val summary = summary(reported) + batteryMessage(reported, spoken = false)
        val observation = observationMessage(reported, timeZone)
        return if (observation.isEmpty()) summary else summary + "\n" + observation
    }

    fun spokenMessage(): String {
        val reported = displayOutcome
        val target = displayName(registration?.name)
        val operation = action?.label() ?: "状態確認"
        val summary = when (reported) {
            SesameOperationOutcome.CONFIRMED ->
                target + "の" + (snapshot?.lockState?.label() ?: "不明") + "状態を確認しました。"
            SesameOperationOutcome.ALREADY_SATISFIED ->
                target + "はすでに" + operation + "されています。"
            SesameOperationOutcome.UNKNOWN -> when {
                action == null && snapshot != null ->
                    "前回の情報では" + target + "は" + snapshot.lockState.label() +
                        "状態でした。現在の状態は未確認です。"
                action == null -> target + "の現在の状態は未確認です。"
                commandAttempted -> target + "の" + operation + "を要求しましたが、結果は未確認です。"
                else -> target + "の" + operation + "結果は未確認です。操作は送信していません。"
            }
            SesameOperationOutcome.FAILED ->
                target + "の" + operation + "に失敗しました。" +
                    if (action != null) "操作は送信していません。" else ""
            SesameOperationOutcome.CANCELLED ->
                target + "の" + operation + "を取り消しました。"
        }
        return summary + batteryMessage(reported, spoken = true)
    }

    private fun summary(reported: SesameOperationOutcome): String {
        val target = "「" + displayName(registration?.name) + "」"
        val operation = action?.label() ?: "状態確認"
        return when (reported) {
            SesameOperationOutcome.CONFIRMED -> {
                val state = snapshot?.lockState?.label() ?: "不明"
                target + "の" + state + "状態を確認しました。"
            }
            SesameOperationOutcome.ALREADY_SATISFIED ->
                target + "はすでに" + operation + "状態でした。操作は送信していません。"
            SesameOperationOutcome.UNKNOWN -> when {
                action == null -> target + "の現在の鍵の状態は確認できていません。"
                commandAttempted -> target + "の" + operation +
                    "を要求しましたが、操作後の状態は確認できていません。再送はしていません。"
                else -> target + "の" + operation + "結果は確認できていません。操作は送信していません。"
            }
            SesameOperationOutcome.FAILED -> target + "の" + operation + "に失敗しました。" +
                if (action != null) "鍵の操作は送信していません。" else ""
            SesameOperationOutcome.CANCELLED -> target + "の" + operation + "を取り消しました。" +
                if (action != null) "鍵の操作は送信していません。" else ""
        }
    }

    private fun batteryMessage(reported: SesameOperationOutcome, spoken: Boolean): String {
        if (action != null) return ""
        val observation = snapshot ?: return ""
        val percentage = observation.batteryPercent?.takeIf { it in 0..100 }
        if (percentage != null) {
            val prefix = if (reported == SesameOperationOutcome.CONFIRMED) "電池残量は"
                else "前回取得した電池残量は"
            return prefix + percentage + (if (spoken) "パーセント" else "%") + "です。"
        }
        val voltage = observation.batteryVoltage?.takeIf { it.isFinite() && it in 0.0..20.0 }
        val voltageText = voltage?.let {
            String.format(Locale.JAPAN, "%.2f", it).trimEnd('0').trimEnd('.')
        }
        return "電池残量は確認できませんでした。" +
            if (voltageText != null) "取得した電池電圧は" + voltageText + "ボルトです。" else ""
    }

    private fun observationMessage(
        reported: SesameOperationOutcome,
        timeZone: TimeZone,
    ): String {
        val observation = snapshot ?: return ""
        val observedAt = observation.observedAtMs?.takeIf { it >= 0 && it <= completedAtMs }
            ?: return "状態の観測時刻は確認できていません。"
        val observedTime = SimpleDateFormat("yyyy年M月d日 HH:mm:ss", Locale.JAPAN).apply {
            this.timeZone = timeZone
        }.format(Date(observedAt))
        if (reported == SesameOperationOutcome.CONFIRMED ||
            reported == SesameOperationOutcome.ALREADY_SATISFIED
        ) {
            return "観測時刻：" + observedTime + "（端末の時刻）。"
        }
        return "最後に取得した観測：" + observedTime + "、" + observation.lockState.label() +
            "状態（現在の状態は未確認）。"
    }

    /**
     * A later caller must not accidentally turn an incomplete result into a claim of success,
     * or describe a dispatched command as cancelled. The controller normally enforces this.
     */
    private fun reportedOutcome(): SesameOperationOutcome {
        if (commandAttempted && outcome in setOf(SesameOperationOutcome.CANCELLED, SesameOperationOutcome.FAILED)) {
            return SesameOperationOutcome.UNKNOWN
        }
        if (outcome == SesameOperationOutcome.CONFIRMED ||
            outcome == SesameOperationOutcome.ALREADY_SATISFIED
        ) {
            val observed = snapshot ?: return SesameOperationOutcome.UNKNOWN
            val current = observed.isFresh(completedAtMs) &&
                observed.observedAtMs?.let { it <= completedAtMs } == true &&
                observed.receivedAtMs <= completedAtMs && observed.wifiConnected != false
            val known = observed.lockState in setOf(SesameLockState.LOCKED, SesameLockState.UNLOCKED)
            val matches = action == null || observed.lockState == when (action) {
                SesameAction.LOCK -> SesameLockState.LOCKED
                SesameAction.UNLOCK -> SesameLockState.UNLOCKED
            }
            if (!current || !known || !matches ||
                outcome == SesameOperationOutcome.ALREADY_SATISFIED && (action == null || commandAttempted)
            ) return SesameOperationOutcome.UNKNOWN
        }
        return outcome
    }

    // Never copy arbitrary diagnostic text into chat or speech. safeMessage is for the local UI.
    private fun displayName(value: String?): String = value.orEmpty()
        .map { character ->
            val type = Character.getType(character)
            if (character.isISOControl() || type == Character.FORMAT.toInt() ||
                type == Character.LINE_SEPARATOR.toInt() || type == Character.PARAGRAPH_SEPARATOR.toInt() ||
                character in NAME_MARKUP || character.code == 0x60
            ) ' ' else character
        }
        .joinToString("")
        .replace(Regex("\\s+"), " ")
        .trim()
        .take(80)
        .ifEmpty { "セサミ" }

    private fun SesameAction.label(): String = when (this) {
        SesameAction.LOCK -> "施錠"
        SesameAction.UNLOCK -> "解錠"
    }

    private fun SesameLockState.label(): String = when (this) {
        SesameLockState.LOCKED -> "施錠"
        SesameLockState.UNLOCKED -> "解錠"
        SesameLockState.MOVED -> "施錠・解錠を判別できない"
        SesameLockState.UNKNOWN -> "不明"
    }

    private companion object {
        val NAME_MARKUP = setOf('<', '>', '[', ']', '*', '_', '#', '「', '」')
    }
}
