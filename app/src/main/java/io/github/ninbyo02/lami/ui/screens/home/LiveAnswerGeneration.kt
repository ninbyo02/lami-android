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
)

internal enum class LiveAnswerWait { FIRST_TEXT, NEXT_TEXT, COMPLETION }

internal class LiveAnswerTimeoutException(val wait: LiveAnswerWait) : IOException(
    "Live answer timed out waiting for ${wait.name}",
)

internal class LiveAnswerAttempt(
    val isCurrent: () -> Boolean,
    private val onText: () -> Unit,
    private val claimRetry: (Exception) -> Boolean,
) {
    /** Counts text only when it is about to be shown or spoken. */
    fun publishText(): Boolean {
        if (!isCurrent()) return false
        onText()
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
    generate: suspend (LiveAnswerAttempt) -> T,
): T {
    val published = AtomicBoolean(false)
    val retried = AtomicBoolean(false)

    fun claimRetry(failure: Exception): Boolean {
        if (failure is CancellationException || !isCurrent() || published.get() || !retried.compareAndSet(false, true)) {
            return false
        }
        onRetry(failure)
        return true
    }

    suspend fun run() = supervisorScope {
        val textUpdates = Channel<Unit>(Channel.CONFLATED)
        val reply = async {
            if (!isCurrent()) throw CancellationException("Live answer no longer owns the turn")
            val job = currentCoroutineContext().job
            generate(LiveAnswerAttempt(
                isCurrent = { job.isActive && isCurrent() },
                onText = {
                    published.set(true)
                    textUpdates.trySend(Unit)
                },
                claimRetry = ::claimRetry,
            ))
        }
        try {
            awaitLiveAnswer(reply, textUpdates, timeouts)
        } finally {
            if (!reply.isCompleted) {
                reply.cancel()
                cancelGeneration()
            }
            textUpdates.cancel()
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
    textUpdates: Channel<Unit>,
    timeouts: LiveAnswerTimeouts,
): T = withTimeoutOrNull(timeouts.totalMs) {
    var receivedText = false
    while (true) {
        val waitMs = if (receivedText) timeouts.nextTextMs else timeouts.firstTextMs
        val moreText = withTimeoutOrNull(waitMs) {
            select<Boolean> {
                reply.onJoin { false }
                textUpdates.onReceive { true }
            }
        } ?: throw LiveAnswerTimeoutException(if (receivedText) LiveAnswerWait.NEXT_TEXT else LiveAnswerWait.FIRST_TEXT)
        if (!moreText) break
        receivedText = true
    }
    reply.await()
} ?: throw LiveAnswerTimeoutException(LiveAnswerWait.COMPLETION)
