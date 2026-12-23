package io.github.ninbyo02.lami.ui.screens.home

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull

internal const val LIVE_ANSWER_FAILED = "返答を作れませんでした。続けて話せます。"

internal data class LiveAnswerTimeouts(
    val firstTextMs: Long = 25_000L,
    val nextTextMs: Long = 8_000L,
    val totalMs: Long = 45_000L,
) {
    companion object {
        // A GPU gateway may queue for two minutes before loading the selected model.
        val REMOTE_TEXT = LiveAnswerTimeouts(firstTextMs = 180_000L, nextTextMs = 20_000L, totalMs = 240_000L)
        val REMOTE_MEDIA = LiveAnswerTimeouts(firstTextMs = 240_000L, nextTextMs = 30_000L, totalMs = 300_000L)

        fun forRemote(hasMedia: Boolean): LiveAnswerTimeouts = if (hasMedia) REMOTE_MEDIA else REMOTE_TEXT
    }
}

internal enum class LiveAnswerWait { FIRST_TEXT, NEXT_TEXT, COMPLETION }

internal class LiveAnswerTimeoutException(val wait: LiveAnswerWait) : IOException(
    "Live answer timed out waiting for ${wait.name}",
)

internal class LiveAnswerAttempt(
    val isCurrent: () -> Boolean,
    val timeouts: LiveAnswerTimeouts,
    private val onProgress: (visibleText: Boolean) -> Unit,
    private val claimRetry: (Exception) -> Boolean,
) {
    /** Counts text only when it is about to be shown or spoken. */
    fun publishText(): Boolean {
        if (!isCurrent()) return false
        onProgress(true)
        return true
    }

    /** Reasoning or yet-unpublished tokens keep the stream alive without committing a reply. */
    fun reportProgress(): Boolean {
        if (!isCurrent()) return false
        onProgress(false)
        return true
    }

    fun retryAfter(failure: Exception): Boolean = isCurrent() && claimRetry(failure)
}

/** Runs answer generation only. The caller keeps ownership of the transcript, history and search results. */
internal suspend fun <T : Any> generateLiveAnswer(
    isCurrent: () -> Boolean,
    onRetry: (Exception) -> Unit = {},
    cancelGeneration: suspend () -> Unit = {},
    timeouts: LiveAnswerTimeouts = LiveAnswerTimeouts(),
    shouldRetry: (Exception) -> Boolean = { true },
    generate: suspend (LiveAnswerAttempt) -> T,
): T {
    val published = AtomicBoolean(false)
    val retried = AtomicBoolean(false)

    fun claimRetry(failure: Exception): Boolean {
        if (failure is CancellationException || !isCurrent() || published.get() || !shouldRetry(failure) ||
            !retried.compareAndSet(false, true)) {
            return false
        }
        onRetry(failure)
        return true
    }

    suspend fun run() = supervisorScope {
        val progressUpdates = Channel<Unit>(Channel.CONFLATED)
        val reply = async {
            if (!isCurrent()) throw CancellationException("Live answer no longer owns the turn")
            val job = currentCoroutineContext().job
            generate(LiveAnswerAttempt(
                isCurrent = { job.isActive && isCurrent() },
                timeouts = timeouts,
                onProgress = { visibleText ->
                    if (visibleText) published.set(true)
                    progressUpdates.trySend(Unit)
                },
                claimRetry = ::claimRetry,
            ))
        }
        try {
            awaitLiveAnswer(reply, progressUpdates, timeouts)
        } finally {
            if (!reply.isCompleted) {
                reply.cancel()
                cancelGeneration()
            }
            progressUpdates.cancel()
        }
    }

    return try {
        run()
    } catch (failure: Exception) {
        currentCoroutineContext().ensureActive()
        if (!claimRetry(failure)) throw failure
        run()
    }
}

private suspend fun <T : Any> awaitLiveAnswer(
    reply: Deferred<T>,
    progressUpdates: Channel<Unit>,
    timeouts: LiveAnswerTimeouts,
): T = withTimeoutOrNull(timeouts.totalMs) {
    var receivedProgress = false
    while (true) {
        val waitMs = if (receivedProgress) timeouts.nextTextMs else timeouts.firstTextMs
        val moreProgress = withTimeoutOrNull(waitMs) {
            select<Boolean> {
                reply.onJoin { false }
                progressUpdates.onReceive { true }
            }
        } ?: throw LiveAnswerTimeoutException(if (receivedProgress) LiveAnswerWait.NEXT_TEXT else LiveAnswerWait.FIRST_TEXT)
        if (!moreProgress) break
        receivedProgress = true
    }
    reply.await()
} ?: throw LiveAnswerTimeoutException(LiveAnswerWait.COMPLETION)
