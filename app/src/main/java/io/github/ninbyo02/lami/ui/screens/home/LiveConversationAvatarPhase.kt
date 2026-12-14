package io.github.ninbyo02.lami.ui.screens.home

internal enum class LiveSpeechCapturePhase(val label: String) {
    WAITING("発話を待っています"),
    HEARING("聞き取り中…"),
    TRANSCRIBING("文字起こし中…"),
    RECOGNIZING_AGAIN("分離した声を再認識中…"),
}

/** Presentation follows actual app work, never words in the model's answer. */
internal enum class LiveConversationAvatarPhase(val description: String) {
    PAUSED("会話を休止しています"),
    PREPARING("会話を準備しています"),
    WAITING("発話を待っています"),
    HEARING("話を聞いています"),
    TRANSCRIBING("聞いた内容を確認しています"),
    THINKING("回答や操作を処理しています"),
    SPEAKING("回答を読み上げています"),
    ERROR("確認が必要です"),
    ;

    val acceptsBackchannel: Boolean get() = this == WAITING || this == HEARING
}

internal fun liveConversationAvatarPhase(
    enabled: Boolean,
    foreground: Boolean,
    microphoneGranted: Boolean,
    recognitionFailed: Boolean,
    speaking: Boolean,
    responding: Boolean,
    turnFailed: Boolean,
    cameraPreparing: Boolean,
    cameraFailed: Boolean,
    routeReady: Boolean,
    routeFailed: Boolean,
    capture: LiveSpeechCapturePhase,
): LiveConversationAvatarPhase = when {
    !enabled || !foreground -> LiveConversationAvatarPhase.PAUSED
    !microphoneGranted || recognitionFailed -> LiveConversationAvatarPhase.ERROR
    speaking -> LiveConversationAvatarPhase.SPEAKING
    responding -> LiveConversationAvatarPhase.THINKING
    turnFailed || cameraFailed || routeFailed -> LiveConversationAvatarPhase.ERROR
    cameraPreparing || !routeReady -> LiveConversationAvatarPhase.PREPARING
    else -> when (capture) {
        LiveSpeechCapturePhase.WAITING -> LiveConversationAvatarPhase.WAITING
        LiveSpeechCapturePhase.HEARING -> LiveConversationAvatarPhase.HEARING
        LiveSpeechCapturePhase.TRANSCRIBING,
        LiveSpeechCapturePhase.RECOGNIZING_AGAIN -> LiveConversationAvatarPhase.TRANSCRIBING
    }
}
