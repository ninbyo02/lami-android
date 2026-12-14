package io.github.ninbyo02.lami.tts

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Optional capability. Cancellation must drain native callbacks before this method returns. */
internal interface LiveOpeningPcmSource {
    val canPrepareLiveOpening: Boolean
    suspend fun prepareLiveOpening(text: String, emit: suspend (FloatArray) -> Unit): Any?
    fun disableLiveOpeningPreparation()
}

internal const val LIVE_OPENING_PCM_ACCEPTANCE_BUDGET_MS = 350L
internal const val LIVE_OPENING_PCM_LIFETIME_MS = 2_000L
internal const val LIVE_OPENING_PCM_MAX_SAMPLES = LamiPcmContract.SAMPLE_RATE * 3

/**
 * One private, bounded candidate. It has no playback API: only an accepted reply
 * can transfer a completed candidate to [CommittedLiveOpeningPcm].
 */
internal class LiveOpeningPcmPreparation(
    private val voiceOwner: Any,
    val id: Long,
    private val nowMs: () -> Long,
    private val onStage: (String) -> Unit = {},
    private val maxSamples: Int = LIVE_OPENING_PCM_MAX_SAMPLES,
    private val lifetimeMs: Long = LIVE_OPENING_PCM_LIFETIME_MS,
) : AutoCloseable {
    private val createdAt = nowMs()
    private val lock = Any()
    private var closed = false
    private var transferred = false
    private var cancel: (() -> Unit)? = null
    private var blocks = mutableListOf<FloatArray>()
    private var frames = 0
    private var hasSignal = false
    private var ready: Ready? = null
    private data class Ready(val source: Any, val text: String, val signature: Any)

    init {
        require(maxSamples > 0 && lifetimeMs > 0)
        onStage("tts_pcm_preparation_started")
    }

    fun attachCancellation(action: () -> Unit) {
        val cancelNow = synchronized(lock) {
            if (closed) !transferred else { cancel = action; false }
        }
        if (cancelNow) action()
    }

    fun append(samples: FloatArray) {
        if (samples.isEmpty()) return
        var first = false
        val accepted = synchronized(lock) {
            if (closed || ready != null) return
            if (!withinLifetime() || blocks.size >= MAX_BLOCKS || samples.size > maxSamples - frames ||
                samples.any { !it.isFinite() || it !in -1f..1f }) false
            else {
                first = frames == 0
                blocks += samples.copyOf()
                frames += samples.size
                hasSignal = hasSignal || samples.any { kotlin.math.abs(it) > 0.00001f }
                true
            }
        }
        if (!accepted) close()
        else if (first) onStage("tts_pcm_preparation_first_pcm")
    }

    fun complete(source: Any, text: String, signature: Any): Boolean {
        val accepted = synchronized(lock) {
            if (closed || ready != null) return false
            if (!withinLifetime() || frames == 0 || !hasSignal) false
            else { ready = Ready(source, text, signature); true }
        }
        if (accepted) onStage("tts_pcm_preparation_ready") else close()
        return accepted
    }

    /** Never waits for synthesis. Incomplete, expired and different-voice candidates are discarded. */
    fun commit(owner: Any): CommittedLiveOpeningPcm? {
        val committed = synchronized(lock) {
            val complete = ready
            if (closed || owner !== voiceOwner || !withinLifetime() || complete == null) null
            else {
                closed = true
                transferred = true
                cancel = null
                CommittedLiveOpeningPcm(voiceOwner, id, complete.source, complete.text, complete.signature,
                    blocks.toList(), createdAt, lifetimeMs, nowMs, onStage).also {
                    blocks.clear()
                    ready = null
                    frames = 0
                }
            }
        }
        if (committed == null) close()
        return committed
    }

    override fun close() {
        val cancellation = synchronized(lock) {
            if (closed) return
            closed = true
            blocks.clear()
            frames = 0
            ready = null
            cancel.also { cancel = null }
        }
        onStage("tts_pcm_preparation_discarded")
        cancellation?.invoke()
    }

    private fun withinLifetime(): Boolean = (nowMs() - createdAt) in 0 until lifetimeMs
    private companion object { const val MAX_BLOCKS = 32 }
}

/** A one-use capability installed only on the ordinary, accepted speech coroutine. */
internal class CommittedLiveOpeningPcm internal constructor(
    private val voiceOwner: Any,
    val id: Long,
    private val source: Any,
    private val text: String,
    private val signature: Any,
    blocks: List<FloatArray>,
    private val createdAt: Long,
    private val lifetimeMs: Long,
    private val nowMs: () -> Long,
    private val onStage: (String) -> Unit,
) : AbstractCoroutineContextElement(Key), AutoCloseable {
    private val lock = Any()
    private var pending: List<FloatArray>? = blocks
    fun belongsTo(owner: Any): Boolean = owner === voiceOwner

    suspend fun replay(
        source: Any,
        text: String,
        signature: Any?,
        emit: suspend (FloatArray) -> Unit,
    ): Boolean {
        val samples = synchronized(lock) {
            val value = pending ?: return false
            pending = null
            if (source !== this.source || text != this.text || signature != this.signature ||
                (nowMs() - createdAt) !in 0 until lifetimeMs) null else value
        }
        if (samples == null) {
            onStage("tts_pcm_preparation_discarded")
            return false
        }
        currentCoroutineContext().ensureActive()
        currentCoroutineContext()[LiveConversationTtsTrace]?.pcmPreparation("tts_pcm_preparation_reused", id)
        for (block in samples) {
            currentCoroutineContext().ensureActive()
            emit(block)
        }
        return true
    }

    override fun close() {
        val discarded = synchronized(lock) { (pending != null).also { pending = null } }
        if (discarded) onStage("tts_pcm_preparation_discarded")
    }

    companion object Key : CoroutineContext.Key<CommittedLiveOpeningPcm>
}

/** No runtime and its empty snapshot apply the same pronunciation rules. */
internal fun liveOpeningPronunciationFingerprint(snapshot: SpeechQualitySnapshot?): String = snapshot?.fingerprint.orEmpty()
