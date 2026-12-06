package io.github.ninbyo02.lami.geniex

import com.geniex.sdk.bean.LlmStreamResult
import com.geniex.sdk.bean.ProfilingData
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.withContext

internal suspend fun consumeGenieXStream(
    stream: Flow<LlmStreamResult>,
    maxTokens: Int,
    stopStream: suspend () -> Unit,
    onToken: suspend (String) -> Unit,
): ProfilingData? = coroutineScope {
    // GenieX 0.10.0 uses trySend for tokens and completion. Reserve space for
    // the entire bounded generation even when the UI or Binder consumer stalls.
    val events = stream.buffer(maxTokens + 2).produceIn(this)
    var completion: LlmStreamResult.Completed? = null
    try {
        for (event in events) {
            when (event) {
                is LlmStreamResult.Token -> onToken(event.text)
                is LlmStreamResult.Completed -> completion = event
                is LlmStreamResult.Error -> throw IllegalStateException(
                    "GenieX streaming failed", event.throwable
                )
            }
        }
    } catch (failure: Throwable) {
        if (completion == null) {
            // The producer can still be inside a blocking JNI call. Request
            // stop before leaving the scope, which joins the producer.
            withContext(NonCancellable) {
                try {
                    stopStream()
                } catch (stopFailure: Throwable) {
                    if (stopFailure !== failure) failure.addSuppressed(stopFailure)
                }
            }
        }
        throw failure
    } finally {
        events.cancel()
    }
    checkNotNull(completion) { "GenieX stream ended without a completion event" }.profile
}
