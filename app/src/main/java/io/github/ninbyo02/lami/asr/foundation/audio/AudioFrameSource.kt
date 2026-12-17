package io.github.ninbyo02.lami.asr.foundation.audio

/** Source of bounded PCM frames. Implementations must make [stop] and [close] idempotent. */
interface AudioFrameSource : AutoCloseable {
    /** A frame wait cooperates with coroutine cancellation. A returned frame belongs to the reader. */
    suspend fun read(): Pcm16Frame?

    fun stop()
}
