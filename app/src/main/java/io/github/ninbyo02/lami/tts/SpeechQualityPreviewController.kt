package io.github.ninbyo02.lami.tts

import android.content.Context
import androidx.annotation.MainThread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

internal data class SpeechQualityPreviewState(
    val busy: Boolean = false, val source: String = "", val audioStarted: Boolean = false,
    val completed: Boolean = false, val stopped: Boolean = false, val error: String? = null,
)

/** Uses the chat PCM path and a fresh frozen dictionary, without recording a test as training data. */
@MainThread
internal class SpeechQualityPreviewController(
    context: Context,
    private val playPcm: suspend (ReceiveChannel<FloatArray>, CompletableDeferred<Long>) -> Unit = ::playVoicePcm,
    private val resolveModel: suspend () -> VoiceAuditionModel? = {
        withContext(Dispatchers.IO) {
            // Saved reading profiles already use this CPU quality route in chat,
            // including when Light5 NPU is the selected voice.
            supertonicAuditionModels(context.applicationContext, normalChatPlayback = true)
                .firstOrNull { it.id == LamiSupertonicNpuBundle.CPU_MODEL_ID }
        }
    },
) : AutoCloseable {
    private val appContext = context.applicationContext
    private val mutableState = MutableStateFlow(SpeechQualityPreviewState())
    val state = mutableState.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var recordedJob: Job? = null
    private var snapshot = SpeechQualitySnapshot.EMPTY
    private var engine: LamiChatModelVoiceEngine? = null
    private var closed = false
    private var revision = 0L
    private var unavailable: String? = null

    private fun engine(): LamiChatModelVoiceEngine = engine ?: LamiChatModelVoiceEngine(
        appContext, LamiSupertonicNpuBundle.CPU_MODEL_ID,
        fallback = { unavailableVoice() },
        resolveModel = {
            val model = resolveModel()
            unavailable = model?.unavailableReason
            model?.takeIf { it.unavailableReason == null }?.let { active ->
                active.copy(open = {
                    val session = active.open()
                    object : LamiResidentPcmSession by session {
                        override val hasPendingPrewarm = false
                        override suspend fun prewarm() = Unit
                    }
                })
            }
        },
        idleRetentionMillis = 60_000, readAheadCompleteReply = true,
        captureFactory = { _, _ -> SpeechQualityCapture(snapshot, collect = false) },
        onLocalVoiceAvailable = { ready ->
            if (!ready && !closed) mutableState.update { it.copy(error = unavailable ?: "現在の音声モデルで試聴できませんでした。") }
        },
        playPcm = { chunks, started ->
            val request = revision
            started.invokeOnCompletion { failure ->
                if (failure == null && request == revision && !closed)
                    mutableState.update { it.copy(audioStarted = true) }
            }
            playPcm(chunks, started)
        },
    ).also { voice ->
        voice.setOnPlaybackStateChanged { busy ->
            if (!closed) mutableState.update {
                if (busy) it.copy(busy = true)
                else if (it.audioStarted || it.error != null) it.copy(busy = false, completed = it.audioStarted && it.error == null)
                else it
            }
        }
        engine = voice
    }

    fun play(source: String, saved: SpeechQualitySnapshot): Boolean {
        if (closed || state.value.busy || source.isBlank()) return false
        revision++
        snapshot = saved
        unavailable = null
        mutableState.value = SpeechQualityPreviewState(busy = true, source = source)
        engine().speak(source)
        return true
    }

    /** Play the retained PCM itself. An expired recording is never silently re-synthesized. */
    fun playRecorded(task: SpeechQualityTask, store: SpeechQualityStore): Boolean {
        if (closed || state.value.busy || task.pcm == null) return false
        val request = ++revision
        mutableState.value = SpeechQualityPreviewState(busy = true, source = task.originalSource ?: task.source)
        recordedJob = scope.launch {
            val priority = SpeechQualityRuntime.prioritize()
            try {
                val samples = withContext(Dispatchers.IO) { SpeechQualityAudio.read(store.audioDirectory.resolve(task.pcm)) }
                coroutineScope {
                    val channel = Channel<FloatArray>(2)
                    val started = CompletableDeferred<Long>()
                    started.invokeOnCompletion { failure -> if (failure == null && request == revision && !closed)
                        mutableState.update { it.copy(audioStarted = true) } }
                    val feed = launch {
                        try { for (at in samples.indices step 4_800) channel.send(samples.copyOfRange(at, minOf(at + 4_800, samples.size))) }
                        finally { channel.close() }
                    }
                    try { playPcm(channel, started) }
                    finally { feed.cancelAndJoin(); channel.cancel() }
                }
                if (request == revision && !closed) mutableState.update { it.copy(busy = false, completed = true) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { if (request == revision && !closed) mutableState.update {
                it.copy(busy = false, error = "記録した音声を再生できませんでした。保存期限や音声の削除を確認してください。")
            } } finally { priority?.close() }
        }
        return true
    }

    fun stop() {
        revision++
        recordedJob?.cancel(); recordedJob = null
        engine?.stop()
        mutableState.update { it.copy(busy = false, completed = false, stopped = true) }
    }

    override fun close() {
        closed = true; revision++; scope.cancel()
        engine?.shutdown(); engine = null
    }

    suspend fun closeAndAwait() {
        closed = true; revision++; recordedJob?.cancelAndJoin(); scope.cancel()
        engine?.shutdownAndAwait(); engine = null
    }

    private fun unavailableVoice(): LamiVoiceEngine = object : LamiVoiceEngine {
        override val isSpeaking = MutableStateFlow(false)
        override fun setOnPlaybackStateChanged(listener: (Boolean) -> Unit) = Unit
        override fun speak(text: String) {
            mutableState.update { it.copy(error = unavailable ?: "現在の音声モデルで試聴できませんでした。", busy = false) }
        }
        override fun speakQueued(text: String) = speak(text)
        override fun stop() = Unit
        override fun shutdown() = Unit
    }
}
