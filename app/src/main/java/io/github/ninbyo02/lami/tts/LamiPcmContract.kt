package io.github.ninbyo02.lami.tts

import kotlinx.coroutines.flow.Flow

internal object LamiPcmContract {
    const val SAMPLE_RATE = 24_000

    fun validate(samples: FloatArray) {
        require(samples.isNotEmpty() && samples.size <= SAMPLE_RATE * 30) { "生成した音声の長さが範囲外です" }
        require(samples.all { it.isFinite() && it in -1f..1f }) { "生成した音声データが不正です" }
        require(samples.any { kotlin.math.abs(it) > 0.00001f }) { "音声モデルが無音を返しました" }
    }
}

internal interface LamiResidentPcmSession {
    val canReuseAfterCancellation: Boolean get() = false
    val hasPendingPrewarm: Boolean get() = false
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
