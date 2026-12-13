package io.github.ninbyo02.lami.laya

import java.io.File

internal data class LayaInputTensors(
    val inputIds: IntArray,
    val attentionMask: IntArray,
    val markerPositions: IntArray,
    val markerMask: ByteArray,
)

internal class LayaRoutingPrompt(val ids: IntArray, val markerPositions: IntArray)

internal val layaRouteV2Prompt = LayaRoutingPrompt(LayaRouteV2Prefix.ids, LayaRouteV2Prefix.markers)
internal val layaAppliancePrompt = LayaRoutingPrompt(LayaAppliancePrefix.ids, LayaAppliancePrefix.markers)

/** Native mmBERT tokenizer for the fixed 256-token Laya-LAMI v2 routing graph. */
internal class LayaTokenizer(tokenizerFile: File) : AutoCloseable {
    init {
        require(tokenizerFile.isFile) { "Laya tokenizer file does not exist: $tokenizerFile" }
        nativeLibrary
    }

    private var handle = nativeOpen(tokenizerFile.absolutePath)

    @Synchronized
    fun encode(request: String, prompt: LayaRoutingPrompt = layaRouteV2Prompt): LayaInputTensors {
        check(handle != 0L) { "Laya tokenizer is closed" }
        require(request.isNotBlank()) { "Laya routing requires a nonempty request" }
        val requestIds = nativeEncode(handle, request.replace(LayaRouteV2Prefix.maskToken, " "))
        val tokenCount = prompt.ids.size + requestIds.size + 1
        require(tokenCount <= CONTEXT_LENGTH) { "Request exceeds the fixed Laya routing input" }

        val inputIds = IntArray(CONTEXT_LENGTH) { LayaRouteV2Prefix.padTokenId }
        prompt.ids.copyInto(inputIds)
        requestIds.copyInto(inputIds, destinationOffset = prompt.ids.size)
        inputIds[tokenCount - 1] = LayaRouteV2Prefix.separatorTokenId
        val attentionMask = IntArray(CONTEXT_LENGTH)
        attentionMask.fill(1, toIndex = tokenCount)
        val markers = prompt.markerPositions.copyOf()
        return LayaInputTensors(inputIds, attentionMask, markers, ByteArray(markers.size) { 1 })
    }

    @Synchronized
    override fun close() {
        if (handle == 0L) return
        nativeClose(handle)
        handle = 0
    }

    private external fun nativeOpen(tokenizerPath: String): Long
    private external fun nativeEncode(handle: Long, text: String): IntArray
    private external fun nativeClose(handle: Long)

    private companion object {
        const val CONTEXT_LENGTH = 256
        val nativeLibrary by lazy { System.loadLibrary("lami_laya_tokenizer") }
    }
}
