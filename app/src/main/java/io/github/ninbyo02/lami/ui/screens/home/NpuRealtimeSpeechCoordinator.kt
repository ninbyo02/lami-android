package io.github.ninbyo02.lami.ui.screens.home

/** Keeps streaming ownership and delivery outside ChatScreen's large suspend method. */
internal class NpuRealtimeSpeechCoordinator(
    private val eligible: Boolean,
    private val currentIdentity: () -> NpuRealtimeSpeechIdentity?,
    private val deliveryAllowed: (Int) -> Boolean,
    private val sanitizeText: (String) -> String,
    private val onStart: (Int) -> Unit,
    private val appendSpeech: (Int, String) -> Unit,
    private val finishSpeech: () -> Unit,
    private val stopSpeech: (Int) -> Unit,
    private val blockFallback: () -> Unit,
    private val trace: (String) -> Unit,
    private val claimTrace: String,
    private val shortPhrases: Boolean = false,
) {
    private var owner: NpuRealtimeSpeechOwner? = null
    var assistantMessageId: Int? = null
        private set
    var suppressFallback: Boolean = false
        private set
    val hasOwner: Boolean get() = owner != null
    val cancelled: Boolean get() = owner?.cancelled == true

    fun claim(identity: NpuRealtimeSpeechIdentity) {
        assistantMessageId = identity.assistantId
        if (!eligible) return
        owner = NpuRealtimeSpeechOwner(identity, shortPhrases)
        trace("LAMI_TTS qwen_npu_stream owner=claimed $claimTrace")
    }

    fun append(sanitizedVisibleText: String) {
        val active = owner ?: return
        if (!deliveryAllowed(active.identity.assistantId)) {
            cancel("partial_delivery_cancelled")
            return
        }
        // The product route has already filtered provisional output quality.
        val completeSpeechText = assistantStreamingSpeechText(sanitizedVisibleText, final = false)
        emit(active.append(sanitizeText(completeSpeechText), currentIdentity()))
    }

    fun cancel(reason: String) {
        val active = owner ?: return
        emit(active.cancel(reason, currentIdentity()))
    }

    fun prepareFinal(hasValidatedCandidate: Boolean) {
        val active = owner ?: return
        if (!deliveryAllowed(active.identity.assistantId)) cancel("final_delivery_cancelled")
        if (hasValidatedCandidate && active.mayUseValidatedFallback(currentIdentity()) &&
            deliveryAllowed(active.identity.assistantId)
        ) {
            // A validated whole response cannot replay text when none was ever queued.
            owner = null
        }
    }

    fun finish(validatedFinalText: String): Boolean {
        val active = owner ?: return false
        val prose = assistantStreamingSpeechText(validatedFinalText, final = true)
        emit(active.finish(sanitizeText(prose), currentIdentity(), finalValidated = true))
        return active.finished && active.hasQueuedSpeech
    }

    fun closeGeneration() {
        if (owner?.finished != true) cancel("generation_closed")
    }

    private fun emit(emission: NpuRealtimeSpeechEmission) {
        val active = owner ?: return
        // Late callbacks must not alter a different generation's stream or UI state.
        if (currentIdentity() != active.identity) return
        if (emission.suppressFallback) {
            suppressFallback = true
            blockFallback()
        }
        if (emission.stopPlayback) stopSpeech(active.identity.assistantId)
        if (emission.chunks.isNotEmpty()) {
            onStart(active.identity.assistantId)
            for (chunk in emission.chunks) appendSpeech(active.identity.assistantId, chunk)
        }
        if (emission.closeStream) finishSpeech()
        trace(
            "LAMI_TTS qwen_npu_stream reason=${emission.reason} chunks=${emission.chunks.size} " +
                "queued_chunks=${active.queuedChunks} queued_chars=${active.queuedPrefix.length} " +
                "closed=${active.closed} suppress_fallback=${emission.suppressFallback}",
        )
    }
}
