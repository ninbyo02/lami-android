package io.github.ninbyo02.lami.tts

import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Keeps a queued stream on one engine and applies a new preference at the next playback boundary. */
internal class LamiSelectedVoiceEngine(
    selections: Flow<String>,
    private val create: (String) -> LamiVoiceEngine,
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val playback: LiveVoicePlayback = LiveVoicePlayback(),
) : LamiVoiceEngine {
    private sealed interface Command {
        data object InitialSelectionReady : Command
        data class StopForVoiceInput(val finished: kotlinx.coroutines.CompletableDeferred<Unit>) : Command
        data class Speak(val text: String, val replace: Boolean) : Command
        data class SpeakReply(val messageId: Int, val text: String) : Command
        data class AppendReply(val messageId: Int, val text: String) : Command
        data object FinishReply : Command
        data object PrepareForReply : Command
        data object ReleasePreparedModel : Command
        data object ReleaseIdlePreparedModel : Command
        data class Stop(val keepIdleVoice: Boolean) : Command
        data object Shutdown : Command
    }

    private data class Reply(
        val messageId: Int,
        val engine: LamiVoiceEngine,
        val phrases: Channel<String>?,
    )

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val preferred = MutableStateFlow<String?>(null)
    private val commands = Channel<Command>(Channel.UNLIMITED)
    private val closed = AtomicBoolean()
    private val speaking = MutableStateFlow(false)
    override val isSpeaking = speaking.asStateFlow()
    val playbackState = playback.state
    private val presentationReady = MutableStateFlow<Int?>(null)
    val replyPresentationReadyMessageId = presentationReady.asStateFlow()
    @Volatile private var delegate: LamiVoiceEngine? = null
    @Volatile private var playbackListener: (Boolean) -> Unit = {}
    private var activeModelId: String? = null
    private var queueStopped = false
    private var reply: Reply? = null

    init {
        scope.launch {
            selections.catch { failure ->
                if (failure is CancellationException || failure !is Exception) throw failure
                Logger.getLogger("LamiSelectedVoiceEngine").warning(
                    "Voice model preference read failed: ${failure.javaClass.simpleName}"
                )
                emit(ANDROID_VOICE_MODEL_ID)
            }.collect { modelId ->
                val firstSelection = preferred.value == null
                preferred.value = modelId
                if (firstSelection) commands.trySend(Command.InitialSelectionReady)
            }
        }
    }

    private val worker = scope.launch {
        val pending = ArrayDeque<Command>()
        var awaitingInitialSelection = true
        try {
            while (!closed.get()) {
                val command = if (!awaitingInitialSelection && pending.isNotEmpty()) {
                    pending.removeFirst()
                } else {
                    commands.receive()
                }
                if (closed.get()) break
                if (awaitingInitialSelection) {
                    // Preserve request order while settings load. A stop discards requests
                    // made before it, and can complete without creating a voice engine.
                    when (command) {
                        is Command.Stop, is Command.StopForVoiceInput -> pending.clear()
                        Command.InitialSelectionReady, Command.Shutdown -> Unit
                        else -> {
                            pending.addLast(command)
                            continue
                        }
                    }
                }
                when (command) {
                    Command.InitialSelectionReady -> {
                        awaitingInitialSelection = false
                        val initial = checkNotNull(preferred.value)
                        if (!closed.get() && !queueStopped && initial == ANDROID_VOICE_MODEL_ID) attach(initial)
                    }
                    is Command.Speak -> {
                        finishReply()
                        play(command)
                    }
                    is Command.SpeakReply -> {
                        finishReply()
                        playReply(command)
                    }
                    is Command.AppendReply -> appendReply(command)
                    Command.FinishReply -> finishReply()
                    Command.PrepareForReply -> prepareSelectedModel()
                    Command.ReleasePreparedModel -> {
                        finishReply()
                        (delegate as? LamiPreparedVoiceEngine)?.releaseWhenIdle()
                    }
                    Command.ReleaseIdlePreparedModel ->
                        (delegate as? LamiPreparedVoiceEngine)?.releaseWhenIdle()
                    is Command.StopForVoiceInput -> {
                        try {
                            finishReply()
                            queueStopped = true
                            val local = delegate as? LamiChatModelVoiceEngine
                            if (activeModelId == preferred.value && local?.retainPreparedGpuForVoiceInput() == true) {
                                playback.clear()
                            } else {
                                disposeDelegate()
                            }
                            publishBusy(false)
                            command.finished.complete(Unit)
                        } catch (error: Throwable) {
                            command.finished.completeExceptionally(error)
                            throw error
                        }
                    }
                    is Command.Stop -> {
                        finishReply()
                        queueStopped = true
                        delegate?.let {
                            if (command.keepIdleVoice && it is LamiChatModelVoiceEngine) it.stopForNewReply() else it.stop()
                            playback.clear()
                            publishBusy(it.isSpeaking.value)
                        }
                    }
                    Command.Shutdown -> break
                }
            }
        } finally {
            withContext(NonCancellable) {
                try {
                    finishReply()
                    disposeDelegate()
                } finally {
                    publishBusy(false)
                    commands.cancel()
                    scope.cancel()
                }
            }
        }
    }

    override fun setOnPlaybackStateChanged(listener: (Boolean) -> Unit) { playbackListener = listener }
    override fun speak(text: String) = enqueue(Command.Speak(text, replace = true))
    override fun speakQueued(text: String) = enqueue(Command.Speak(text, replace = false))
    override fun isInCooldown(): Boolean = delegate?.isInCooldown() ?: false
    override fun stop() = enqueue(Command.Stop(keepIdleVoice = false))
    override suspend fun stopForVoiceInput() {
        if (closed.get()) {
            worker.join()
            return
        }
        val finished = kotlinx.coroutines.CompletableDeferred<Unit>()
        if (commands.trySend(Command.StopForVoiceInput(finished)).isFailure) {
            worker.join()
            return
        }
        kotlinx.coroutines.selects.select<Unit> {
            finished.onAwait { }
            worker.onJoin {
                if (finished.isCompleted) finished.await()
                else check(closed.get()) { "Voice worker stopped before microphone preparation completed" }
            }
        }
    }
    fun stopForNewReply() = enqueue(Command.Stop(keepIdleVoice = true))
    fun speakForReply(messageId: Int, text: String) = enqueue(Command.SpeakReply(messageId, text))
    fun appendReplySpeech(messageId: Int, text: String) = enqueue(Command.AppendReply(messageId, text))
    fun finishReplySpeech() = enqueue(Command.FinishReply)
    fun prepareForReply() = enqueue(Command.PrepareForReply)
    fun releasePreparedModel() = enqueue(Command.ReleasePreparedModel)
    fun releaseIdlePreparedModel() = enqueue(Command.ReleaseIdlePreparedModel)

    override fun shutdown() {
        if (closed.compareAndSet(false, true)) {
            playback.clear()
            playbackListener = {}
            commands.trySend(Command.Shutdown)
        }
    }

    override suspend fun shutdownAndAwait() {
        shutdown()
        worker.join()
    }

    private fun enqueue(command: Command) {
        if (!closed.get()) commands.trySend(command)
    }

    private suspend fun play(request: Command.Speak) {
        val active = selectEngine(request.replace) ?: return
        if (request.replace) {
            playback.clear()
            active.speak(request.text)
        } else active.speakQueued(request.text)
        publishBusy(active.isSpeaking.value)
    }

    private suspend fun playReply(request: Command.SpeakReply) {
        val active = selectEngine(replace = true)
        playback.clear()
        if (active is LamiChatModelVoiceEngine) {
            active.speakForReply(request.messageId, request.text) { presentationReady.value = request.messageId }
        } else if (active != null) {
            active.speak(request.text)
            releaseAfterPlayback(active, request.messageId)
        } else {
            presentationReady.value = request.messageId
        }
        if (active != null) publishBusy(active.isSpeaking.value)
    }

    private fun releaseAfterPlayback(engine: LamiVoiceEngine, messageId: Int) {
        scope.launch {
            engine.isSpeaking.first { !it }
            presentationReady.value = messageId
        }
    }

    private suspend fun selectEngine(replace: Boolean): LamiVoiceEngine? {
        val selected = checkNotNull(preferred.value)
        val engine = delegate
        val keepQueue = !replace && !queueStopped && engine?.isSpeaking?.value == true
        val active = if (engine != null && (selected == activeModelId || keepQueue)) {
            engine
        } else {
            disposeDelegate()
            if (closed.get()) return null
            attach(selected)
        }
        queueStopped = false
        return active
    }

    private suspend fun appendReply(chunk: Command.AppendReply) {
        if (chunk.text.isBlank() && (ChatReplyPacing.breakCount(chunk.text) == 0 ||
                reply?.messageId != chunk.messageId || !activeModelId.usesShortChatPhrases())) return
        var current = reply?.takeIf { it.messageId == chunk.messageId }
        if (current == null) {
            finishReply()
            val active = selectEngine(replace = false) ?: run {
                presentationReady.value = chunk.messageId
                return
            }
            if (!activeModelId.supportsChatReplyStream() || active !is LamiReplyStreamVoiceEngine) {
                active.speakQueued(chunk.text)
                releaseAfterPlayback(active, chunk.messageId)
                publishBusy(active.isSpeaking.value)
                return
            }
            // The stream-capable engine queues this whole reply behind its playback owner.
            // A previous track still draining must not turn the next reply into per-phrase jobs.
            val phrases = Channel<String>(Channel.UNLIMITED)
            current = Reply(chunk.messageId, active, phrases)
            reply = current
            phrases.trySend(chunk.text).getOrThrow()
            if (active is LamiChatModelVoiceEngine) {
                active.speakStream(phrases, replyMessageId = chunk.messageId) {
                    presentationReady.value = chunk.messageId
                }
            } else {
                active.speakReplyStream(phrases)
                releaseAfterPlayback(active, chunk.messageId)
            }
            publishBusy(active.isSpeaking.value)
            return
        }
        if (current.phrases?.trySend(chunk.text)?.isSuccess != true) current.engine.speakQueued(chunk.text)
        publishBusy(current.engine.isSpeaking.value)
    }

    private fun finishReply() {
        reply?.phrases?.close()
        reply = null
    }

    private suspend fun prepareSelectedModel() {
        val selected = checkNotNull(preferred.value)
        if (!selected.supportsChatModelPrewarm() || reply != null || delegate?.isSpeaking?.value == true) return
        if (activeModelId != selected) disposeDelegate()
        if (closed.get()) return
        val active = delegate ?: attach(selected)
        (active as? LamiPreparedVoiceEngine)?.prewarm()
    }

    private fun attach(modelId: String): LamiVoiceEngine = create(modelId).also { engine ->
        activeModelId = modelId
        delegate = engine
        engine.setOnPlaybackStateChanged {
            if (delegate === engine) publishBusy(engine.isSpeaking.value)
        }
    }

    private suspend fun disposeDelegate() {
        val previous = delegate
        delegate = null
        activeModelId = null
        playback.clear()
        previous?.shutdownAndAwait()
    }

    private fun publishBusy(value: Boolean) {
        if (speaking.value == value) return
        speaking.value = value
        playbackListener(value)
    }
}
