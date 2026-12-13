package io.github.ninbyo02.lami.tts

import kotlinx.coroutines.flow.Flow

internal object LamiPcmContract {
    const val SAMPLE_RATE = 24_000
    const val STARTUP_PREBUFFER_MS = 50
    data class StartupPrebufferPlan(
        val prebufferSamples: Int,
        val minimumBufferSamples: Int,
        val bufferSamples: Int,
    )


    fun validate(samples: FloatArray) {
        require(samples.isNotEmpty() && samples.size <= SAMPLE_RATE * 30) { "生成した音声の長さが範囲外です" }
        require(samples.all { it.isFinite() && it in -1f..1f }) { "生成した音声データが不正です" }
        require(samples.any { kotlin.math.abs(it) > 0.00001f }) { "音声モデルが無音を返しました" }
    }
    fun startupPrebufferSamples(totalSamples: Int, minBufferBytes: Int): Int {
        return startupPrebufferPlan(totalSamples, minBufferBytes).prebufferSamples
    }

    fun startupPrebufferPlan(totalSamples: Int, minBufferBytes: Int): StartupPrebufferPlan {
        require(totalSamples > 0) { "PCM sample count must be positive" }
        require(minBufferBytes > 0) { "AudioTrack minimum buffer must be positive" }
        val minimumBufferSamples = (minBufferBytes + Float.SIZE_BYTES - 1) / Float.SIZE_BYTES
        val targetSamples = SAMPLE_RATE * STARTUP_PREBUFFER_MS / 1000
        val prebufferSamples = maxOf(minimumBufferSamples, targetSamples).coerceAtMost(totalSamples)
        return StartupPrebufferPlan(
            prebufferSamples = prebufferSamples,
            minimumBufferSamples = minimumBufferSamples,
            bufferSamples = maxOf(prebufferSamples, minimumBufferSamples),
        )
    }
}

internal interface LamiResidentPcmSession {
    val canReuseAfterCancellation: Boolean get() = false
    val hasPendingPrewarm: Boolean get() = false
    /** PCM held before streaming playback; a successful short EOS releases it early. */
    val streamingStartupBufferMs: Int get() = 0
    /** Yield optional prewarming between native calls, retaining the prepared session. */
    fun requestSpeechPriority() = Unit
    suspend fun prewarm() = Unit
    suspend fun synthesize(text: String): FloatArray
    suspend fun stream(text: String, emit: suspend (FloatArray) -> Unit) { emit(synthesize(text)) }
    suspend fun streamReply(phrases: Flow<String>, emit: suspend (FloatArray) -> Unit) {
        phrases.collect { stream(it, emit) }
    }
    fun cancel() = Unit
    suspend fun close()
}
