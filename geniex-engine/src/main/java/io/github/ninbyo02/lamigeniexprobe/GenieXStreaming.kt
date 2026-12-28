package io.github.ninbyo02.lamigeniexprobe

import com.geniex.sdk.bean.LlmStreamResult
import com.geniex.sdk.bean.ProfilingData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

private const val STOP_COMPLETION_TIMEOUT_MS = 5_000L

internal suspend fun consumeGenieXStream(
    stream: Flow<LlmStreamResult>,
    maxTokens: Int,
    stop: Deferred<Unit>,
    stopStream: suspend () -> Result<Unit>,
    onToken: (String) -> Unit,
): ProfilingData? = supervisorScope {
    // The SDK uses trySend for both tokens and completion. Keep room for the full response.
    val events = stream.buffer(maxTokens + 2).produceIn(this)
    val consumer = async {
        var completion: LlmStreamResult.Completed? = null
        for (event in events) {
            when (event) {
                is LlmStreamResult.Token -> if (!stop.isCompleted) onToken(event.text)
                is LlmStreamResult.Completed -> completion = event
                is LlmStreamResult.Error -> throw IllegalStateException("GenieX streaming failed", event.throwable)
            }
        }
        checkNotNull(completion) { "The native stream stopped without a completion event" }.profile
    }

    var stopRequested = false
    suspend fun requestStop() {
        stopRequested = true
        withContext(NonCancellable) { stopStream().getOrThrow() }
    }

    try {
        select {
            stop.onAwait {
                try {
                    requestStop()
                    // An accepted stop can race JNI startup. Require the terminal callback as well.
                    withTimeout(STOP_COMPLETION_TIMEOUT_MS) { consumer.await() }
                } catch (failure: Throwable) {
                    throw CancellationException("GenieX request stopped", failure)
                }
            }
            consumer.onAwait { it }
        }
    } catch (failure: Throwable) {
        if (!stopRequested) {
            try {
                requestStop()
            } catch (stopFailure: Throwable) {
                if (stopFailure !== failure) failure.addSuppressed(stopFailure)
            }
        }
        throw failure
    } finally {
        // The scope joins the producer, including its blocking JNI call, before the handle can be closed or reset.
        consumer.cancel()
        events.cancel()
    }
}
