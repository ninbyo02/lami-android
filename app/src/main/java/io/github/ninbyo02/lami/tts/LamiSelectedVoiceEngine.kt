package io.github.ninbyo02.lami.tts

import io.github.ninbyo02.lami.assistant.WakeWordStandby
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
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
        data class Speak(val text: String, val replace: Boolean, val authorization: SpeechOutputAuthorization? = null) : Command
        data class SpeakReply(val messageId: Int, val text: String) : Command
        data class ReadAlong(val speech: ChatReadAlongSpeech) : Command
        data class StopReadAlong(val speech: ChatReadAlongSpeech) : Command
        data class AppendReply(val messageId: Int, val text: String) : Command
        data object FinishReply : Command
        data object PrepareForReply : Command
        data class PrepareBackchannel(
            val text: String,
            val maxDurationMs: Int,
            val expectedModelId: String?,
            val finished: CompletableDeferred<FloatArray?>,
        ) : Command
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
    private val commands = Channel<Command>(Channel.UNLIMITED, onUndeliveredElement = ::discard)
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
    private var readAlong: ChatReadAlongSpeech? = null
    private var wakePlayback: Closeable? = null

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
                if (closed.get()) {
                    discard(command)
                    break
                }
                if (awaitingInitialSelection) {
                    // Preserve request order while settings load. A stop discards requests
                    // made before it, including backchannel callers awaiting a result.
                    when (command) {
                        is Command.Stop, is Command.StopForVoiceInput -> {
                            pending.forEach { request ->
                                if (request is Command.PrepareBackchannel) request.finished.complete(null)
                                discard(request)
                            }
                            pending.clear()
                        }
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
                        if (command.replace) readAlong = null
                        play(command)
                    }
                    is Command.SpeakReply -> {
                        finishReply()
                        readAlong = null
                        playReply(command)
                    }
                    is Command.ReadAlong -> {
                        finishReply()
                        playReadAlong(command.speech)
                    }
                    is Command.StopReadAlong -> {
                        if (readAlong === command.speech) {
                            readAlong = null
                            delegate?.stop()
                        }
                    }
                    is Command.AppendReply -> appendReply(command)
                    Command.FinishReply -> finishReply()
                    Command.PrepareForReply -> prepareSelectedModel()
                    is Command.PrepareBackchannel -> prepareBackchannel(command)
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
                        readAlong = null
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
            pending.forEach(::discard)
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
    fun speakOnOutput(text: String, authorization: SpeechOutputAuthorization) =
        enqueue(Command.Speak(text, replace = true, authorization = authorization))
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
    fun speakReadAlong(speech: ChatReadAlongSpeech) = enqueue(Command.ReadAlong(speech))
    fun stopReadAlong(speech: ChatReadAlongSpeech) {
        if (speech.state.value == ChatReadAlongPlayback.Ended) return
        speech.finish()
        enqueue(Command.StopReadAlong(speech))
    }
    fun appendReplySpeech(messageId: Int, text: String) = enqueue(Command.AppendReply(messageId, text))
    fun finishReplySpeech() = enqueue(Command.FinishReply)
    fun prepareForReply() = enqueue(Command.PrepareForReply)
    suspend fun prepareBackchannel(text: String, maxDurationMs: Int = 1_200, expectedModelId: String? = null): FloatArray? {
        if (closed.get()) return null
        val finished = CompletableDeferred<FloatArray?>()
        if (commands.trySend(Command.PrepareBackchannel(text, maxDurationMs, expectedModelId, finished)).isFailure) return null
        return try {
            kotlinx.coroutines.selects.select {
                finished.onAwait { it }
                worker.onJoin { if (finished.isCompleted) finished.await() else null }
            }
        } finally {
            finished.cancel()
        }
    }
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
        if (closed.get() || commands.trySend(command).isFailure) discard(command)
    }

    private fun discard(command: Command) {
        when (command) {
            is Command.Speak -> command.authorization?.revoke()
            is Command.ReadAlong -> command.speech.finish()
            else -> Unit
        }
    }

    private suspend fun play(request: Command.Speak) {
        val active = selectEngine(request.replace) ?: run { request.authorization?.revoke(); return }
        if (request.replace) {
            playback.clear()
            val authorization = request.authorization
            if (authorization == null) active.speak(request.text)
            else when (active) {
                is AndroidTtsController -> active.speakOnOutput(request.text, authorization)
                is LamiChatModelVoiceEngine -> active.speakOnOutput(request.text, authorization)
                else -> authorization.revoke()
            }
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

    private suspend fun playReadAlong(request: ChatReadAlongSpeech) {
        if (request.state.value == ChatReadAlongPlayback.Ended) return
        val active = selectEngine(replace = true)
        playback.clear()
        readAlong = request
        when (active) {
            is AndroidTtsController -> active.speakReadAlong(request)
            is LamiChatModelVoiceEngine -> active.speakReadAlong(request)
            else -> request.finish()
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

    private suspend fun prepareBackchannel(command: Command.PrepareBackchannel): Unit = supervisorScope {
        if (!command.finished.isActive || reply != null || delegate?.isSpeaking?.value == true) {
            command.finished.complete(null)
            return@supervisorScope
        }
        val preparation = async(start = CoroutineStart.LAZY) {
            val selected = checkNotNull(preferred.value)
            if (command.expectedModelId != null && selected != command.expectedModelId) return@async null
            if (selected == ANDROID_VOICE_MODEL_ID && command.expectedModelId == null) return@async null
            val active = selectEngine(replace = true) ?: return@async null
            if (activeModelId != selected) return@async null
            val samples = when (active) {
                is LamiPreparedVoiceEngine -> active.prepareBackchannel(command.text, command.maxDurationMs)
                is AndroidTtsController -> active.prepareWakeReply(command.text, command.maxDurationMs)
                else -> null
            }
            if (command.expectedModelId != null && preferred.value != selected) {
                samples?.fill(0f)
                null
            } else samples
        }
        val cancellation = command.finished.invokeOnCompletion { failure ->
            if (failure != null) preparation.cancel()
        }
        try {
            val samples = preparation.await()
            if (!command.finished.complete(samples)) samples?.fill(0f)
        } catch (cancelled: CancellationException) {
            command.finished.cancel(cancelled)
            currentCoroutineContext().ensureActive()
        } catch (failure: Exception) {
            command.finished.completeExceptionally(failure)
        } catch (failure: LinkageError) {
            command.finished.completeExceptionally(failure)
        } finally {
            cancellation.dispose()
        }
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
        readAlong = null
        activeModelId = null
        playback.clear()
        previous?.shutdownAndAwait()
    }

    @Synchronized
    private fun publishBusy(value: Boolean) {
        if (speaking.value == value) return
        if (value) {
            wakePlayback = WakeWordStandby.pauseForPlayback()
        } else {
            wakePlayback?.close()
            wakePlayback = null
        }
        speaking.value = value
        playbackListener(value)
    }
}
