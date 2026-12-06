package io.github.ninbyo02.lami.laya

import androidx.annotation.Keep
import java.io.File

/** Runs the fixed Laya decision graph in the dedicated HTP service process. */
internal class LayaHtpSession private constructor(private var handle: Long) : AutoCloseable {
    @Synchronized
    fun run(
        inputIds: IntArray,
        attentionMask: IntArray,
        markerPositions: IntArray,
        markerMask: BooleanArray,
    ): FloatArray {
        check(handle != 0L) { "Laya HTP session is closed" }
        require(inputIds.size == 256 && attentionMask.size == 256) { "Laya expects 256 tokens" }
        require(markerPositions.size == 5 && markerMask.size == 5) { "Laya expects five markers" }
        return LayaHtpNative.run(handle, inputIds, attentionMask, markerPositions, markerMask)
    }

    @Synchronized
    override fun close() {
        val openHandle = handle
        handle = 0L
        if (openHandle != 0L) LayaHtpNative.close(openHandle)
    }

    companion object {
        fun open(contextFile: File, runtimeDirectory: File): LayaHtpSession {
            val handle = LayaHtpNative.open(contextFile.absolutePath, runtimeDirectory.absolutePath)
            check(handle != 0L) { "Could not open the Laya HTP session" }
            return LayaHtpSession(handle)
        }
    }
}

@Keep
private object LayaHtpNative {
    init {
        System.loadLibrary("lami_laya_htp_jni")
    }

    external fun open(contextPath: String, runtimePath: String): Long

    external fun run(
        handle: Long,
        inputIds: IntArray,
        attentionMask: IntArray,
        markerPositions: IntArray,
        markerMask: BooleanArray,
    ): FloatArray

    external fun close(handle: Long)
}
