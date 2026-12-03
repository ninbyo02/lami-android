package io.github.ninbyo02.lami.tts

import java.io.File

/** Runs Talker decode steps with retained LiteRT GPU buffers. */
internal class LamiQwenLiteRtTalker(
    model: File,
    runtimeDirectory: File,
    useFp16: Boolean = false,
    programCache: ProgramCache? = null,
) : LamiQwenCodeStage {
    data class ProgramCache(val directory: File, val key: String)

    private var handle: Long
    val hardwareEvidence: String

    init {
        require(model.isFile && runtimeDirectory.resolve("libLiteRt.so").isFile)
        val modelPath = model.absolutePath.encodeToByteArray()
        val runtimePath = runtimeDirectory.absolutePath.encodeToByteArray()
        handle = if (programCache == null) {
            openNative(modelPath, runtimePath, useFp16)
        } else {
            require(!useFp16)
            openCachedNative(modelPath, runtimePath, programCache.directory.path.encodeToByteArray(),
                programCache.key.encodeToByteArray())
        }
        check(handle != 0L) { "LiteRT Talker failed to open" }
        hardwareEvidence = try {
            hardwareEvidenceNative(handle)
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    @Synchronized
    override fun reset() = resetNative(openHandle())

    @Synchronized
    fun step(embedding: FloatArray, position: Int): FloatArray = stepNative(openHandle(), embedding, position)

    /** Diagnostic lane. Its KV buffers are allocated on its first step. */
    @Synchronized
    fun resetSecondary() = resetSecondaryNative(openHandle())

    @Synchronized
    fun stepSecondary(embedding: FloatArray, position: Int): FloatArray =
        stepSecondaryNative(openHandle(), embedding, position)

    override suspend fun step(hidden: FloatArray, position: Int, checkActive: suspend () -> Unit): FloatArray {
        checkActive()
        val next = step(hidden, position)
        checkActive()
        require(next.size == 1024 && next.all(Float::isFinite))
        return next
    }

    @Synchronized
    override fun close() {
        if (handle == 0L) return
        closeNative(handle)
        handle = 0L
    }

    private fun openHandle(): Long = handle.also { check(it != 0L) { "LiteRT Talker is closed" } }

    private external fun openNative(model: ByteArray, runtimeDirectory: ByteArray, useFp16: Boolean): Long
    private external fun openCachedNative(
        model: ByteArray,
        runtimeDirectory: ByteArray,
        cacheDirectory: ByteArray,
        cacheKey: ByteArray,
    ): Long
    private external fun hardwareEvidenceNative(handle: Long): String
    private external fun resetNative(handle: Long)
    private external fun stepNative(handle: Long, embedding: FloatArray, position: Int): FloatArray
    private external fun resetSecondaryNative(handle: Long)
    private external fun stepSecondaryNative(handle: Long, embedding: FloatArray, position: Int): FloatArray
    private external fun closeNative(handle: Long)

    private companion object {
        init { System.loadLibrary("lami_qwen_litert_decoder") }
    }
}
