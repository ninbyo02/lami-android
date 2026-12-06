package io.github.ninbyo02.lami.tts

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/**
 * Bridges synchronous sherpa JNI callbacks to a suspending PCM consumer. The
 * first chunk is handed off before decoding resumes. Subsequent chunks can be
 * decoded while the consumer resamples the current chunk, with one queued chunk.
 * Cancellation discards callbacks and waits for JNI to finish before returning.
 */
internal suspend fun <T> streamSupertonicNativePcm(
    nativeDispatcher: CoroutineDispatcher,
    generate: suspend (callback: (FloatArray) -> Unit) -> T,
    consume: suspend (FloatArray) -> Unit,
): T = coroutineScope {
    data class Chunk(val samples: FloatArray, val firstHandoff: CompletableDeferred<Unit>?)
    val chunks = Channel<Chunk>(capacity = 1, onUndeliveredElement = { it.firstHandoff?.cancel() })
    val producer = async(nativeDispatcher) {
        var first = true
        try {
            generate { samples ->
                if (samples.isNotEmpty() && isActive) {
                    // JNI owns the callback array only until return. Never throw
                    // through JNI, including when cancellation closes the channel.
                    runCatching {
                        val handoff = if (first) CompletableDeferred<Unit>() else null
                        val chunk = Chunk(samples.copyOf(), handoff)
                        first = false
                        if (handoff != null) {
                            runBlocking {
                                chunks.send(chunk)
                                // The audition's first emit waits for AudioTrack.start.
                                handoff.await()
                            }
                        } else if (!chunks.trySend(chunk).isSuccess) {
                            runBlocking { chunks.send(chunk) }
                        }
                    }
                }
            }
        } finally {
            chunks.close()
        }
    }
    try {
        for (chunk in chunks) {
            try {
                consume(chunk.samples)
            } finally {
                chunk.firstHandoff?.complete(Unit)
            }
        }
        producer.await()
    } finally {
        // Release a producer blocked in send before waiting for the native call.
        chunks.cancel()
        withContext(NonCancellable) { producer.join() }
    }
}
