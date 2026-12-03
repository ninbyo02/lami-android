package io.github.ninbyo02.lami.tts

import android.os.Build
import android.os.SystemClock
import android.util.Log
import io.github.ninbyo02.lami.BuildConfig
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** The SM8750 payload used for the Voice Lab INT8 Talker comparison. */
internal class LamiQwenGpuBundle private constructor(
    private val directory: File,
    private val assets: Map<File, String>,
    private val cacheDir: File?,
) {
    suspend fun verify(checkActive: suspend () -> Unit) = verifyQwenAssets(directory, assets, checkActive)

    suspend fun verifiedCpuPredictor(batched: Boolean, checkActive: suspend () -> Unit): File? {
        return if (batched) verifyPredictor(
            BATCHED_PREDICTOR_DIRECTORY, BATCHED_PREDICTOR, BATCHED_PREDICTOR_BYTES, BATCHED_PREDICTOR_HASH, checkActive,
        ) else verifyPredictor(PREDICTOR_DIRECTORY, PREDICTOR, PREDICTOR_BYTES, PREDICTOR_HASH, checkActive)
    }

    suspend fun verifiedInt8DiagnosticPredictor(checkActive: suspend () -> Unit): File = checkNotNull(
        verifyPredictor(INT8_PREDICTOR_DIRECTORY, INT8_PREDICTOR, INT8_PREDICTOR_BYTES, INT8_PREDICTOR_HASH, checkActive),
    ) { "The pinned INT8 Qwen Code Predictor is missing" }

    suspend fun verifiedBf16Predictor(checkActive: suspend () -> Unit): File? = verifyPredictor(
        BF16_PREDICTOR_DIRECTORY, BF16_PREDICTOR, BF16_PREDICTOR_BYTES, BF16_PREDICTOR_HASH, checkActive,
    )

    suspend fun verifiedBf16PairPredictor(checkActive: suspend () -> Unit): File? = verifyPredictor(
        BF16_PAIR_DIRECTORY, BF16_PAIR_PREDICTOR, BF16_PAIR_BYTES, BF16_PAIR_HASH, checkActive,
    )

    private suspend fun verifyPredictor(
        directoryName: String, fileName: String, bytes: Long, hash: String, checkActive: suspend () -> Unit,
    ): File? {
        val root = checkNotNull(directory.parentFile).resolve(directoryName)
        val file = root.resolve(fileName)
        if (!file.exists()) return null
        require(file.canonicalFile == file && file.isFile && file.length() == bytes) {
            "Qwen3-TTS の Code Predictor を再配置してください"
        }
        verifyQwenAssets(root, mapOf(file to hash), checkActive)
        return file
    }

    suspend fun openTalker(): LamiQwenLiteRtTalker {
        val model = directory.resolve(TALKER)
        if (BuildConfig.DEBUG && cacheDir != null && Build.SOC_MODEL.equals("SM8750", ignoreCase = true) &&
            Log.isLoggable("LamiQwenTalkerCache", Log.DEBUG)
        ) {
            val cached = openCachedTalker(model, cacheDir)
            if (cached != null) return cached
            currentCoroutineContext().ensureActive()
        }
        return LamiQwenLiteRtTalker(model, directory)
    }

    private fun openCachedTalker(model: File, appCache: File): LamiQwenLiteRtTalker? {
        val started = SystemClock.elapsedRealtime()
        val attempt = runCatching {
            val root = appCache.canonicalFile.resolve("lami-qwen-talker-program-cache")
            val key = talkerProgramCacheKey()
            val cache = root.resolve(key)
            require(cache.canonicalFile == cache && (cache.mkdirs() || cache.isDirectory)) {
                "Cannot prepare the app-private LiteRT program cache"
            }
            val before = programCacheBytes(cache)
            Log.i(TAG, "qwen_talker_cache stage=requested program_cache_present=${before > 0} program_bytes=$before")
            val talker = LamiQwenLiteRtTalker(model, directory,
                programCache = LamiQwenLiteRtTalker.ProgramCache(cache, key))
            val after = runCatching { programCacheBytes(cache) }.getOrDefault(-1L)
            Log.i(TAG, "qwen_talker_cache stage=opened program_bytes_before=$before program_bytes_after=$after")
            talker
        }
        return attempt.getOrElse { failure ->
            if (failure !is Exception && failure !is LinkageError) throw failure
            Log.w(TAG, "qwen_talker_cache stage=fallback failure=${failure.javaClass.simpleName} " +
                "elapsed_ms=${SystemClock.elapsedRealtime() - started}")
            null
        }
    }

    fun openWaveform() = LamiQwenLiteRtDecoder(
        model = directory.resolve(WAVEFORM),
        accelerator = "gpu",
        runtimeDirectory = directory,
        frames = WAVEFORM_FRAMES,
        requireFullGpuDelegation = true,
    )

    private val statefulWaveformFile: File
        get() = checkNotNull(directory.parentFile).resolve(STATEFUL_WAVEFORM_DIRECTORY)
            .resolve(LamiQwenStatefulWaveform.FILE_NAME)

    fun hasStatefulWaveform(): Boolean = statefulWaveformFile.exists()

    suspend fun openStatefulWaveform(checkActive: suspend () -> Unit): LamiQwenStatefulWaveform? {
        val file = statefulWaveformFile
        if (!file.exists()) return null
        return LamiQwenStatefulWaveform.open(file, checkActive)
    }

    companion object {
        const val DIRECTORY_NAME = "lami-cute-gpu"
        const val WAVEFORM_FRAMES = 40
        const val PREDICTOR_CAPACITY = 16
        private const val STATEFUL_WAVEFORM_DIRECTORY = "lami-cute-gpu-stateful-waveform"
        private const val PREDICTOR_DIRECTORY = "lami-cute-gpu-predictor"
        private const val PREDICTOR = "cp-fp32-cache16-grouped-delta.pte"
        private const val PREDICTOR_BYTES = 314_723_712L
        private const val PREDICTOR_HASH = "fa0fc342d2d4079e91fa0aab787aba1708851228e786f4121282507f23585ea5"
        private const val BF16_PREDICTOR_DIRECTORY = "lami-cute-gpu-predictor-bf16"
        private const val BF16_PREDICTOR = "cp-bf16-storage-fp32.pte"
        private const val BF16_PREDICTOR_BYTES = 157_441_968L
        private const val BF16_PREDICTOR_HASH = "150c7d9da98596acc4e6c8d90cb81e89c8a9a44c9093b4b3eb692aa8697c015c"
        private const val BF16_PAIR_DIRECTORY = "lami-cute-gpu-predictor-bf16-pair"
        private const val BF16_PAIR_PREDICTOR = "cp-bf16-independent-2.pte"
        private const val BF16_PAIR_BYTES = 157_480_624L
        private const val BF16_PAIR_HASH = "f201d2a577818b71e8bef7e292da60f0c6505863b1e2079cf2ea831c538f3c78"
        private const val BATCHED_PREDICTOR_DIRECTORY = "lami-cute-gpu-predictor-t2"
        private const val BATCHED_PREDICTOR = "cp-fp32-cache16-grouped-delta-t2.pte"
        private const val BATCHED_PREDICTOR_BYTES = 314_754_432L
        private const val BATCHED_PREDICTOR_HASH = "6f495358804173bf7f1adc7f7a8c6cb1207a83b31af834fe73c0dd4d94a40d9f"
        private const val INT8_PREDICTOR_DIRECTORY = "lami-cute-gpu-predictor-int8"
        private const val INT8_PREDICTOR = "cp-int8-cache16-grouped-dynamic.pte"
        private const val INT8_PREDICTOR_BYTES = 79_085_952L
        private const val INT8_PREDICTOR_HASH = "3ff373ef9e94c6f6ebf4f914d5e5d6995ce14f2bcafb59e17a9b891fe362ee28"
        private const val TALKER = "talker-w8-decode-only.tflite"
        private const val WAVEFORM = "codec_decoder_fp32.tflite"
        private const val TAG = "LamiQwenTts"
        private const val PROGRAM_CACHE_SUFFIX = "_mldrift_compiled_cache.bin"

        private val entries = mapOf(
            TALKER to (456_497_776L to "d2356cf5a22f7a0f7c0503592284c223f62811ddcd584602448babd29a036ac0"),
            WAVEFORM to (457_272_972L to "0fc9357526bd812f08bbb33c118ecbfbe2412d5886be55d3c1bfbb960edd625f"),
            "libLiteRt.so" to (5_629_696L to "e5b7e3413a8b428b1a1b669f368cf613058868bc7b63e10d0b9c2e6ba55c97d8"),
            "libLiteRtClGlAccelerator.so" to (3_253_032L to "c200369269a3994b646a8d0ac56ff29127c6ce742abcfd345a7d478eab3b6c6d"),
        )

        private fun talkerProgramCacheKey(): String {
            val identity = buildList {
                add("qwen-talker-opencl-fp32-programs-v1")
                for (name in listOf(TALKER, "libLiteRt.so", "libLiteRtClGlAccelerator.so")) {
                    add(entries.getValue(name).second)
                }
                add(Build.FINGERPRINT)
                add(Build.SOC_MODEL)
                addAll(Build.SUPPORTED_ABIS)
                for (partition in Build.getFingerprintedPartitions().sortedBy { it.name }) {
                    add("${partition.name}=${partition.fingerprint}")
                }
            }.joinToString("\n").encodeToByteArray()
            return MessageDigest.getInstance("SHA-256").digest(identity).toHexString()
        }

        private fun programCacheBytes(cache: File): Long {
            val files = checkNotNull(cache.listFiles()) { "Cannot inspect the LiteRT program cache" }
            return files.filter { it.name.endsWith(PROGRAM_CACHE_SUFFIX) }.sumOf {
                require(it.isFile && it.canonicalFile == it) { "Invalid LiteRT program cache file" }
                it.length()
            }
        }

        fun read(directory: File, cacheDir: File? = null): LamiQwenGpuBundle {
            require(directory.canonicalFile == directory && directory.isDirectory) {
                "Qwen3-TTS GPU 最適化モデルを配置してください"
            }
            val assets = entries.entries.associate { (name, entry) ->
                val (size, hash) = entry
                val file = directory.resolve(name)
                require(file.canonicalFile == file && file.isFile && file.length() == size) {
                    "Qwen3-TTS GPU のファイルを再配置してください ($name)"
                }
                file to hash
            }
            return LamiQwenGpuBundle(directory, assets, cacheDir)
        }
    }
}
