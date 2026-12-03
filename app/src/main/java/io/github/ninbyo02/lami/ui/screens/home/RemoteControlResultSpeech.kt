package io.github.ninbyo02.lami.ui.screens.home

/** Speech belongs to a live transition from a working row to a persisted result. */
internal fun remoteControlResultSpeech(
    previous: InlineRemoteControlPhase?,
    result: InlineRemoteControlCardMetadata?,
    message: String,
): String? {
    if (previous != InlineRemoteControlPhase.WORKING || result == null) return null
    if (result.timer || result.lightingCancellation) return when (result.phase) {
        InlineRemoteControlPhase.COMPLETED, InlineRemoteControlPhase.FAILED ->
            sanitizeAssistantTextForTts(message.lineSequence().first()).takeIf(String::isNotEmpty)
        else -> null
    }
    if (result.currentLocation) return when (result.phase) {
        InlineRemoteControlPhase.COMPLETED, InlineRemoteControlPhase.FAILED ->
            sanitizeAssistantTextForTts(currentLocationSpeech(message)).takeIf(String::isNotEmpty)
        else -> null
    }
    if (result.roomSensorLabel != null) return when (result.phase) {
        InlineRemoteControlPhase.COMPLETED, InlineRemoteControlPhase.FAILED ->
            sanitizeAssistantTextForTts(message).takeIf(String::isNotEmpty)
        else -> null
    }
    val speech = when (result.phase) {
        InlineRemoteControlPhase.COMPLETED -> when {
            result.emitted || result.status == "設定を保存" || result.scheduledLightingOffId != null ->
                message.lineSequence().first()
            message.endsWith("予約は設定していません。") -> "照明操作は予約していません。"
            result.status == "送信なし" -> "家電操作は送信していません。"
            else -> return null
        }
        InlineRemoteControlPhase.FAILED -> when (result.status) {
            INLINE_ALARM_PERMISSION_STATUS -> "照明を予約するには、正確なアラームの許可が必要です。"
            "予約なし" -> "照明操作は予約していません。"
            else -> "家電操作は送信していません。"
        }
        InlineRemoteControlPhase.UNKNOWN -> "送信結果を確認できませんでした。"
        InlineRemoteControlPhase.WORKING, InlineRemoteControlPhase.QUESTION,
        InlineRemoteControlPhase.CANCELLED, InlineRemoteControlPhase.INTERRUPTED -> return null
    }
    return sanitizeAssistantTextForTts(speech).takeIf(String::isNotEmpty)
}
