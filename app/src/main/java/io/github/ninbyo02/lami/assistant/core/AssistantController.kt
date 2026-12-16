package io.github.ninbyo02.lami.assistant.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext

/** ASR is intentionally replaceable while the native recognizer is under development. */
interface AssistantAsrAdapter {
    suspend fun startListening()
    suspend fun stopListening()
}

interface AssistantResponseAdapter {
    suspend fun respond(transcript: String)
    suspend fun stopResponse()
}

/** Keeps the selected input/output route alive across listening and response turns. */
interface AssistantConversationAudio {
    suspend fun startConversation()
    suspend fun stopConversation()

    companion object {
        val NONE = object : AssistantConversationAudio {
            override suspend fun startConversation() = Unit
            override suspend fun stopConversation() = Unit
        }
    }
}

enum class AssistantState { IDLE, STARTING, LISTENING, RESPONDING, STOPPING }

/** Owns the conversation lifecycle without depending on any concrete ASR/TTS engine. */
class AssistantController(
    private val asr: AssistantAsrAdapter,
    private val response: AssistantResponseAdapter,
    private val conversationAudio: AssistantConversationAudio = AssistantConversationAudio.NONE,
) {
    private val stateLock = Any()
    private var operation: Job? = null
    private var stopCompletion: CompletableDeferred<Unit>? = null

    // An adapter can acquire its resource before suspending or throwing.
    private var audioNeedsStop = false
    private var asrNeedsStop = false
    private var responseNeedsStop = false

    @Volatile
    var state: AssistantState = AssistantState.IDLE
        private set

    @Volatile
    var conversationActive: Boolean = false
        private set

    suspend fun start() = runOperation(AssistantState.IDLE, AssistantState.STARTING, AssistantState.LISTENING) {
        if (!conversationActive) {
            releaseResources()?.let { throw it }
            ensureActive()
            audioNeedsStop = true
            conversationAudio.startConversation()
            ensureActive()
            conversationActive = true
        }
        asrNeedsStop = true
        asr.startListening()
    }

    suspend fun submitTranscript(transcript: String) {
        if (transcript.isBlank()) return
        runOperation(AssistantState.LISTENING, AssistantState.RESPONDING, AssistantState.IDLE) {
            asr.stopListening()
            asrNeedsStop = false
            ensureActive()
            responseNeedsStop = true
            response.respond(transcript)
            responseNeedsStop = false
        }
    }

    suspend fun stop(): Unit = withContext(NonCancellable) {
        val thisStop = CompletableDeferred<Unit>()
        val (completion, running) = synchronized(stateLock) {
            val existing = stopCompletion
            if (existing != null) {
                existing to null
            } else {
                stopCompletion = thisStop
                state = AssistantState.STOPPING
                thisStop to operation
            }
        }
        if (completion !== thisStop) {
            completion.await()
            return@withContext
        }

        val failure = try {
            running?.cancelAndJoin()
            releaseResources()
        } catch (error: Throwable) {
            error
        }
        synchronized(stateLock) {
            operation = null
            stopCompletion = null
            state = AssistantState.IDLE
        }
        if (failure == null) {
            completion.complete(Unit)
        } else {
            completion.completeExceptionally(failure)
            throw failure
        }
    }

    private suspend fun runOperation(
        expected: AssistantState,
        active: AssistantState,
        success: AssistantState,
        block: suspend CoroutineScope.() -> Unit,
    ): Unit = coroutineScope {
        val owner = coroutineContext.job
        synchronized(stateLock) {
            if (state != expected) return@coroutineScope
            operation = owner
            state = active
        }

        var next = AssistantState.IDLE
        try {
            ensureActive()
            coroutineScope(block)
            ensureActive()
            next = success
        } catch (failure: Throwable) {
            withContext(NonCancellable) { releaseResources(failure) }
            throw failure
        } finally {
            synchronized(stateLock) {
                if (operation === owner && stopCompletion == null) {
                    operation = null
                    state = next
                }
            }
        }
    }

    // The operation owns these resources until it completes. stop() joins it before releasing them.
    private suspend fun releaseResources(cause: Throwable? = null): Throwable? {
        var failure = cause
        suspend fun release(stop: suspend () -> Unit): Boolean {
            return try {
                stop()
                true
            } catch (error: Throwable) {
                val first = failure
                if (first == null) {
                    failure = error
                } else if (first !== error) {
                    first.addSuppressed(error)
                }
                false
            }
        }

        if (responseNeedsStop && release { response.stopResponse() }) responseNeedsStop = false
        if (asrNeedsStop && release { asr.stopListening() }) asrNeedsStop = false
        if (audioNeedsStop && release { conversationAudio.stopConversation() }) audioNeedsStop = false
        conversationActive = false
        return failure
    }
}
