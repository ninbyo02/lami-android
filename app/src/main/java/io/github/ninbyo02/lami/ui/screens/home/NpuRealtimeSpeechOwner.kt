package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.tts.QwenRealtimePhrasePolicy

/** Caller supplies the resolved production route/phase eligibility; no preferences are changed. */
internal fun canOwnQwenRealtimeNpuSpeech(
    realtimeVoiceSelected: Boolean,
    normalChat: Boolean,
    ttsEnabled: Boolean,
    kotlinConversationRouteEnabled: Boolean,
    modelEligible: Boolean,
    productionPhaseEligible: Boolean,
    developerPhaseOverride: Boolean,
    killSwitchDisabled: Boolean,
): Boolean =
    realtimeVoiceSelected && normalChat && ttsEnabled && kotlinConversationRouteEnabled &&
        modelEligible && productionPhaseEligible && !developerPhaseOverride && !killSwitchDisabled

/** Mirrors the completed Phase8 path or the existing automatic NPU path with no phase gate. */
internal fun qwenRealtimeNpuProductionPhaseEligible(
    completedRouteSelected: Boolean,
    effectivePhase: String,
    rolloutGateEnabled: Boolean,
    automaticNpuRouteSelected: Boolean,
    devGateEnabled: Boolean,
): Boolean =
    (completedRouteSelected && rolloutGateEnabled && effectivePhase == "8") ||
        (automaticNpuRouteSelected && !rolloutGateEnabled && !devGateEnabled)

internal data class NpuRealtimeSpeechIdentity(
    val requestId: Long,
    val chatId: Int,
    val assistantId: Int,
)

internal data class NpuRealtimeSpeechEmission(
    val chunks: List<String> = emptyList(),
    val closeStream: Boolean = false,
    val stopPlayback: Boolean = false,
    val suppressFallback: Boolean = false,
    val reason: String = "none",
)

/**
 * Owns only one generation's accepted speech prefix. Partial input has already passed
 * NpuKotlinConversationProductRoute's provisional output-quality check. The caller
 * sanitizes both partial and S5-validated final text with the same speech sanitizer.
 *
 * queuedPrefix records text offered to the PCM engine, not a claim of audible playback.
 * A final revision, cancellation or failure can stop pending speech but cannot unsay it.
 */
internal class NpuRealtimeSpeechOwner(val identity: NpuRealtimeSpeechIdentity, private val shortPhrases: Boolean = false) {
    var queuedPrefix: String = ""
        private set
    var queuedChunks: Int = 0
        private set
    var finished: Boolean = false
        private set
    var cancelled: Boolean = false
        private set
    val hasQueuedSpeech: Boolean get() = queuedChunks > 0
    val closed: Boolean get() = finished || cancelled

    fun append(sanitizedVisibleText: String, current: NpuRealtimeSpeechIdentity?): NpuRealtimeSpeechEmission {
        if (closed) return NpuRealtimeSpeechEmission(
            suppressFallback = cancelled && hasQueuedSpeech, reason = "closed",
        )
        if (current != identity) return cancel("generation_changed", current)
        val text = sanitizedVisibleText.trimStart()
        if (!text.startsWith(queuedPrefix)) return cancel("spoken_prefix_revised", current)
        return accept(QwenRealtimePhrasePolicy.splitChatPartial(
            text.substring(queuedPrefix.length), opening = !hasQueuedSpeech, shortPhrases = shortPhrases,
        ))
    }

    fun finish(
        sanitizedFinalText: String,
        current: NpuRealtimeSpeechIdentity?,
        finalValidated: Boolean,
    ): NpuRealtimeSpeechEmission {
        if (closed) return NpuRealtimeSpeechEmission(
            suppressFallback = cancelled && hasQueuedSpeech, reason = "closed",
        )
        if (current != identity) return cancel("generation_changed", current)
        if (!finalValidated) return cancel("final_validation_failed", current)
        val text = sanitizedFinalText.trimStart()
        if (!text.startsWith(queuedPrefix)) return cancel("final_prefix_revised", current)
        val accepted = accept(QwenRealtimePhrasePolicy.split(text.substring(queuedPrefix.length), shortPhrases = shortPhrases))
        finished = true
        return accepted.copy(closeStream = hasQueuedSpeech, reason = "finished")
    }

    fun cancel(reason: String, current: NpuRealtimeSpeechIdentity?): NpuRealtimeSpeechEmission {
        if (cancelled) return NpuRealtimeSpeechEmission(
            suppressFallback = hasQueuedSpeech, reason = "closed",
        )
        // An explicit failure after final queue closure must still suppress replay.
        finished = false
        cancelled = true
        val stillCurrent = current == identity
        return NpuRealtimeSpeechEmission(
            closeStream = stillCurrent && hasQueuedSpeech,
            stopPlayback = stillCurrent && hasQueuedSpeech,
            suppressFallback = hasQueuedSpeech,
            reason = reason,
        )
    }

    /** The caller must still honor final validation, user stop, selection and cooldown. */
    fun mayUseValidatedFallback(current: NpuRealtimeSpeechIdentity?): Boolean =
        cancelled && !hasQueuedSpeech && current == identity

    private fun accept(chunks: List<String>): NpuRealtimeSpeechEmission {
        queuedPrefix += chunks.joinToString("")
        queuedChunks += chunks.count(String::isNotBlank)
        return NpuRealtimeSpeechEmission(chunks = chunks.filter(String::isNotBlank))
    }
}
