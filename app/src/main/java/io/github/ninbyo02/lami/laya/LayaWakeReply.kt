package io.github.ninbyo02.lami.laya

/** Keep this order aligned with wake-reply-protocol.json. */
internal enum class LayaWakeReply(val phrase: String) {
    ACKNOWLEDGE("はい！"),
    WARM("はーい！"),
    INVITE("どうぞ！"),
    POLITE("何でしょう？"),
    READY("はい、どうぞ。"),
}

internal const val WAKE_WORD_ONLY = "Wake word only. No request has been spoken yet."
internal val layaWakeReplyPrompt = LayaRoutingPrompt(LayaWakeReplyPrefix.ids, LayaWakeReplyPrefix.markers)

internal fun layaWakeReplyInput(command: String?): String? {
    val utterance = command?.trim().orEmpty()
    if (utterance.isEmpty()) return WAKE_WORD_ONLY
    if (utterance.length > 120) return null
    return "Recognized utterance: $utterance"
}

internal fun selectLayaWakeReply(input: String, logits: FloatArray): LayaWakeReply? {
    if (logits.size != LayaWakeReply.entries.size || logits.any { !it.isFinite() }) return null
    val candidates = if (input == WAKE_WORD_ONLY) waitingReplies else heardReplies
    return candidates.maxByOrNull { logits[it.ordinal] }
}

private val waitingReplies = listOf(LayaWakeReply.INVITE, LayaWakeReply.POLITE, LayaWakeReply.READY)
private val heardReplies = listOf(LayaWakeReply.ACKNOWLEDGE, LayaWakeReply.WARM)
