package io.github.ninbyo02.lami.ui.screens.home

import java.text.Normalizer
import java.util.Locale

internal data class SesameUserTurn(
    val chatId: Int,
    val sessionId: Long?,
    val turnId: String,
)

/** Session-local receipts; neither a repeated ASR callback nor a repeated UI result is a new action. */
internal class SesameConversationDeliveryGuard(
    private val clock: () -> Long,
    private val echoLifetimeMs: Long = 15_000L,
) {
    private val accepted = linkedSetOf<SesameUserTurn>()
    private val finishedRequests = linkedSetOf<String>()
    private val finishedOperations = linkedSetOf<String>()
    private val spoken = ArrayDeque<Pair<String, Long>>()

    fun accept(turn: SesameUserTurn, text: String, foreground: Boolean, voice: Boolean): Boolean {
        if (!foreground || turn.turnId.isBlank() || text.isBlank()) return false
        if (voice && isRecentSpeech(text)) return false
        if (!accepted.add(turn)) return false
        trim(accepted)
        return true
    }

    fun complete(requestId: String, operationId: String): Boolean {
        if (requestId.isBlank() || operationId.isBlank() ||
            requestId in finishedRequests || operationId in finishedOperations) return false
        finishedRequests.add(requestId)
        finishedOperations.add(operationId)
        trim(finishedRequests)
        trim(finishedOperations)
        return true
    }

    fun noteSpeech(text: String) {
        val normalized = speechWords(text)
        if (normalized.isBlank()) return
        spoken.addLast(normalized to clock())
        while (spoken.size > 8) spoken.removeFirst()
    }

    fun isRecentSpeech(text: String): Boolean {
        val now = clock()
        while (spoken.firstOrNull()?.let { now - it.second !in 0..echoLifetimeMs } == true) {
            spoken.removeFirst()
        }
        val normalized = speechWords(text)
        if (normalized.isBlank()) return false
        return spoken.any { (utterance, at) ->
            now - at in 0..echoLifetimeMs &&
                (normalized == utterance || normalized.length >= 10 && utterance.contains(normalized))
        }
    }

    private fun <T> trim(values: MutableSet<T>) {
        while (values.size > 128) values.remove(values.first())
    }
}

internal fun sesameConversationMayDeliver(
    originChatId: Int,
    originSessionId: Long?,
    currentChatId: Int?,
    currentSessionId: Long?,
    foreground: Boolean,
): Boolean = foreground && currentChatId == originChatId && currentSessionId == originSessionId

internal fun sesameConversationMayClassify(
    originChatId: Int,
    originSessionId: Long?,
    currentChatId: Int?,
    currentSessionId: Long?,
    foreground: Boolean,
    startedAtMs: Long,
    nowMs: Long,
): Boolean = sesameConversationMayDeliver(
    originChatId, originSessionId, currentChatId, currentSessionId, foreground,
) && nowMs - startedAtMs in 0L..60_000L

private fun speechWords(text: String): String =
    Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        .replace(Regex("[\\s\\p{Punct}、。！？「」『』]+"), "")

/** IGNORE can contain playback echo or an unverified speaker; never promote it into a key request. */
internal fun shouldOfferSesameFinalSpeech(
    intent: LiveSpeechIntent,
    hasAddress: Boolean,
    requiresAddress: Boolean,
    pendingClarification: Boolean,
    needsAddress: Boolean,
    continued: Boolean,
    suspended: Boolean,
): Boolean = !suspended && !continued && !needsAddress &&
    (intent == LiveSpeechIntent.REQUEST || pendingClarification && intent == LiveSpeechIntent.BACKCHANNEL) &&
    (!requiresAddress || hasAddress)
