package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.db.entity.Message

internal fun shouldAutoSubmitAssistantTranscript(transcript: String): Boolean {
    val normalized = transcript.trim()
    return normalized.codePointCount(0, normalized.length) >= 2
}

internal fun assistantTranscriptSnackbarMessage(autoSubmit: Boolean, willSubmit: Boolean): String? = when {
    autoSubmit && willSubmit -> null
    autoSubmit -> "認識結果が短いため送信しませんでした"
    else -> "音声を入力しました"
}

internal suspend fun resolveFirstSendChatId(
    currentChatId: Int?,
    createChat: suspend () -> Int,
    onChatResolved: (Int) -> Unit,
): Int = currentChatId ?: createChat().also(onChatResolved)

internal fun shouldRenderChatMessages(chatId: Int?, messages: List<Message>): Boolean =
    messages.isEmpty() || (chatId != null && messages.all { it.chatId == chatId })

internal fun shouldRunLegacyNpuStandardRouteDbSave(
    s2DbEnabled: Boolean,
    legacyDbSaveAllowed: Boolean,
    phaseDbSaveExecuted: Boolean,
): Boolean = s2DbEnabled && legacyDbSaveAllowed && !phaseDbSaveExecuted
