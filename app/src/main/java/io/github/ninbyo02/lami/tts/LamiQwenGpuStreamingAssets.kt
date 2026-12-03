package io.github.ninbyo02.lami.tts

import java.io.File

/** Production-location identities for the optional resident-state FP32 GPU waveform. */
internal class LamiQwenGpuStreamingAssets private constructor(
    val model: File,
    private val runtimeDirectory: File,
    private val cosine: File,
    private val sine: File,
    val hashes: Map<File, String>,
) {
    suspend fun open(checkActive: suspend () -> Unit): LamiQwenStreamingWaveform {
        checkActive()
        val cacheDirectory = when (System.getProperty(PROGRAM_CACHE_PROPERTY) ?: "true") {
            "true" -> checkNotNull(model.parentFile).resolve(".program-cache")
            "false" -> null
            else -> throw IllegalArgumentException("GPU program cache selection must be true or false")
        }
        val decoder = LamiQwenLiteRtStatefulDecoder(model, runtimeDirectory, cosine, sine,
            cacheDirectory = cacheDirectory)
        try {
            checkActive()
            return LamiQwenFixedBatchWaveform(
                hardwareEvidence = decoder.hardwareEvidence,
                resetDecoder = decoder::reset,
                decode = decoder::append,
                finishDecoder = { decoder.finish(); Unit },
                closeDecoder = decoder::close,
            )
        } catch (failure: Throwable) {
            runCatching { decoder.close() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    companion object {
        const val DIRECTORY_NAME = "waveform-gpu"
        internal const val PROGRAM_CACHE_PROPERTY = "lami.qwen.realtime.gpuProgramCache"
        private const val MODEL = "speech-decoder-stateful-fp32-t8.tflite"
        private const val COSINE = "rope-cos.f32"
        private const val SINE = "rope-sin.f32"
        private val models = linkedMapOf(
            MODEL to (456_295_128L to "5c6c1c84805902b6c33f97259f9c8479fc3a79fb38117e1131223cf594d252dc"),
            COSINE to (32_768L to "00b9bab732d907ca6a87b99d2ed514ca29e60de748071f2950a175df8de456d8"),
            SINE to (32_768L to "a50ce779fe749ebb5e5f3972efdb1e4758cdb634ceaca229dc43fc4528a9ae13"),
        )
        private val runtimes = linkedMapOf(
            "libLiteRt.so" to (5_629_696L to "e5b7e3413a8b428b1a1b669f368cf613058868bc7b63e10d0b9c2e6ba55c97d8"),
            "libLiteRtClGlAccelerator.so" to (3_253_032L to "c200369269a3994b646a8d0ac56ff29127c6ce742abcfd345a7d478eab3b6c6d"),
        )

        fun read(realtimeDirectory: File): LamiQwenGpuStreamingAssets {
            require(realtimeDirectory == realtimeDirectory.canonicalFile && realtimeDirectory.isDirectory)
            val directory = realtimeDirectory.resolve(DIRECTORY_NAME)
            val runtime = checkNotNull(realtimeDirectory.parentFile).resolve(LamiQwenGpuBundle.DIRECTORY_NAME)
            require(directory == directory.canonicalFile && directory.isDirectory &&
                runtime == runtime.canonicalFile && runtime.isDirectory)
            fun checked(root: File, entries: Map<String, Pair<Long, String>>) =
                entries.map { (name, identity) ->
                    val file = root.resolve(name)
                    require(file == file.canonicalFile && file.isFile && file.length() == identity.first) {
                        "The pinned GPU streaming waveform artifact is missing or invalid: $name"
                    }
                    file to identity.second
                }.toMap()
            val hashes = checked(directory, models) + checked(runtime, runtimes)
            return LamiQwenGpuStreamingAssets(directory.resolve(MODEL), runtime,
                directory.resolve(COSINE), directory.resolve(SINE), hashes)
        }
    }
}
