package io.github.ninbyo02.lami.tts

/** Preparation does not enqueue speech or take ownership of a reply. */
internal interface LamiPreparedVoiceEngine : LamiVoiceEngine {
    override fun prewarm()
    fun releaseWhenIdle()
    suspend fun prepareBackchannel(text: String, maxDurationMs: Int = 1_200): FloatArray? = null
}

internal fun chatVoiceIdleRetentionMillis(modelId: String): Long = when {
    modelId == QWEN_LAMI_REALTIME_VOICE_MODEL_ID -> 120_000L
    modelId.supportsChatModelPrewarm() -> 120_000L
    else -> 0L
}

internal data class ChatVoiceWarmupState(
    val enabled: Boolean,
    val selectedVoice: String?,
    val ordinaryChat: Boolean,
    val resumed: Boolean,
    val inferenceRunning: Boolean,
    val speaking: Boolean,
)

/** Foreground intent controls preparation; memory pressure never creates a rewarm loop. */
internal class ChatVoiceWarmupCoordinator(
    private val prepare: () -> Unit,
    private val releaseIdle: () -> Unit,
    private val releaseForBackground: () -> Unit,
) {
    private var previous: ChatVoiceWarmupState? = null
    private var memoryBlocked = false
    private var pendingWarmIntent = false
    private var disposed = false

    @Synchronized
    fun update(state: ChatVoiceWarmupState) {
        if (disposed) return
        val old = previous
        if (state == old) return
        previous = state
        val voiceChanged = old?.selectedVoice != null && old.selectedVoice != state.selectedVoice
        val selectionAvailable = old?.selectedVoice == null && state.selectedVoice != null
        val leftOrdinaryChat = old?.ordinaryChat == true && !state.ordinaryChat
        val disabled = old?.enabled == true && !state.enabled
        if (voiceChanged || leftOrdinaryChat || disabled) releaseIdle()

        val explicitIntent = old != null && (voiceChanged ||
            (!old.resumed && state.resumed) ||
            (old.selectedVoice != null && !old.enabled && state.enabled) ||
            (!old.ordinaryChat && state.ordinaryChat) ||
            (!old.inferenceRunning && state.inferenceRunning))
        val newIntent = old == null || selectionAvailable || explicitIntent
        if (explicitIntent) memoryBlocked = false
        val eligible = state.selectedVoice.supportsChatModelPrewarm()
        if (!state.enabled || !state.ordinaryChat || !state.resumed || !eligible || memoryBlocked) {
            pendingWarmIntent = false
            return
        }
        if (newIntent) pendingWarmIntent = true
        if (!state.speaking && pendingWarmIntent) {
            pendingWarmIntent = false
            prepare()
        }
    }

    @Synchronized
    fun onMemoryPressure() {
        if (disposed) return
        memoryBlocked = true
        pendingWarmIntent = false
        // This command preserves the live reply channel and releases its model after playback.
        releaseIdle()
    }

    @Synchronized
    fun onStopped() {
        if (disposed) return
        previous = previous?.copy(resumed = false)
        memoryBlocked = true
        pendingWarmIntent = false
        releaseForBackground()
    }

    @Synchronized
    fun dispose() { disposed = true }
}
