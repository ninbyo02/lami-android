package io.github.ninbyo02.lami.tts

import android.os.Build
import android.os.Process
import java.io.File

/** Separately verified realtime artifacts; no selected path requires the old GPU Talker payload. */
internal class LamiQwenRealtimeAssets private constructor(
    val referenceRoot: File,
    val talkers: List<File>,
    val talkerVariant: String,
    val predictor: File,
    val waveform: File,
    val waveformPrecision: String,
    val waveformSelector: String,
    val gpuWaveform: LamiQwenGpuStreamingAssets?,
    private val hashes: Map<File, String>,
) {
    suspend fun verify(checkActive: suspend () -> Unit) =
        verifyQwenAssets(checkNotNull(referenceRoot.parentFile), hashes, checkActive)

    companion object {
        const val DIRECTORY_NAME = "lami-cute-realtime"
        // Validated production defaults; diagnostic overrides remain process-local.
        internal const val DEFAULT_TALKER_VARIANT = "delta"
        internal const val DEFAULT_WAVEFORM_SELECTOR = "gpu_fp32"
        internal const val WAVEFORM_PROPERTY = "lami.qwen.realtime.waveform"
        internal const val TALKER_PROPERTY = "lami.qwen.realtime.talker"
        internal val TALKER_IDENTITIES = linkedMapOf(
            64 to (248_818_816L to "b34300262cdfc0000e05f2735d2e635320ac8746461d677239a9249c257d426b"),
            128 to (248_819_072L to "75734fade97696c781da407793aed86d4713c94f4d1fa22cb44245ac1d4a8d6c"),
            256 to (248_819_328L to "3feda3e5abeee83c02fd027ad2202e1dc45027d21108d278b497267cff90dc90"),
        )
        internal val DELTA_TALKER_IDENTITIES = linkedMapOf(
            64 to (248_819_328L to "5f623450a2951c64a5a8c238312d1326b644de690ceac7195bd166238ba896c7"),
            128 to (248_819_328L to "e241ff605584118c0c3feb9171e8b52ba8a781fba3ad5a092a128dfb85ed9307"),
            256 to (248_819_328L to "3f1aed9898a2d97af84e3e7f5420cbaeb9ccbfd3da2d6abf22b11bedcdc688de"),
        )
        private const val PREDICTOR_SHA = "150c7d9da98596acc4e6c8d90cb81e89c8a9a44c9093b4b3eb692aa8697c015c"

        fun read(referenceRoot: File, directory: File): LamiQwenRealtimeAssets {
            require(Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_64_BIT_ABIS &&
                Build.SOC_MODEL.equals("SM8750", ignoreCase = true)) { "SM8750 搭載端末で利用できます" }
            require(referenceRoot.canonicalFile == referenceRoot && directory.canonicalFile == directory &&
                directory.isDirectory && referenceRoot.parentFile == directory.parentFile) {
                "Qwen3-TTS 高速版のモデルを配置してください"
            }
            val parent = checkNotNull(directory.parentFile)
            fun checked(file: File, bytes: Long): File = file.also {
                require(it.canonicalFile == it && it.isFile && it.length() == bytes) {
                    "Qwen3-TTS 高速版のファイルを再配置してください (${it.name})"
                }
            }
            val talkerVariant = System.getProperty(TALKER_PROPERTY) ?: DEFAULT_TALKER_VARIANT
            val talkerIdentities = when (talkerVariant) {
                "full" -> TALKER_IDENTITIES
                "delta" -> DELTA_TALKER_IDENTITIES
                else -> throw IllegalArgumentException("Unknown Qwen realtime Talker variant")
            }
            val talkers = talkerIdentities.map { (capacity, identity) ->
                val model = if (talkerVariant == "delta") {
                    directory.resolve("stateless-28-int4-delta-cache${capacity}-et14.pte")
                } else {
                    (if (capacity == 256) referenceRoot else directory)
                        .resolve("stateless-28-int4-cache${capacity}-et14.pte")
                }
                checked(model, identity.first)
            }
            val predictor = checked(parent.resolve("lami-cute-gpu-predictor-bf16/cp-bf16-storage-fp32.pte"),
                157_441_968L)
            val quantCache = File(predictor.path + ".quant-cache")
            require(quantCache.canonicalFile == quantCache && quantCache.isDirectory) {
                "Qwen3-TTS 高速版の量子化キャッシュを配置してください"
            }
            val waveformSelector = System.getProperty(WAVEFORM_PROPERTY) ?: DEFAULT_WAVEFORM_SELECTOR
            val gpuWaveform = if (waveformSelector == "gpu_fp32")
                LamiQwenGpuStreamingAssets.read(directory) else null
            val waveform: File
            val waveformPrecision: String
            val waveformHashes: Map<File, String>
            if (gpuWaveform != null) {
                waveform = gpuWaveform.model
                waveformPrecision = "fp32"
                waveformHashes = gpuWaveform.hashes
            } else {
                val waveformIdentity = when (waveformSelector) {
                    "fp32" -> LamiQwenStatefulWaveform.FP32_IDENTITY
                    "fp16" -> LamiQwenStatefulWaveform.FP16_IDENTITY
                    else -> throw IllegalArgumentException("Unknown Qwen realtime waveform precision")
                }
                val waveformDirectory = if (waveformIdentity == LamiQwenStatefulWaveform.FP16_IDENTITY)
                    directory else parent.resolve("lami-cute-gpu-stateful-waveform")
                waveform = checked(waveformDirectory.resolve(waveformIdentity.fileName), waveformIdentity.bytes)
                waveformPrecision = waveformIdentity.precision
                waveformHashes = mapOf(waveform to waveformIdentity.sha256)
            }
            val hashes = talkers.zip(talkerIdentities.values.map { it.second }).toMap() +
                mapOf(predictor to PREDICTOR_SHA) + waveformHashes
            return LamiQwenRealtimeAssets(referenceRoot, talkers, talkerVariant, predictor, waveform,
                waveformPrecision, waveformSelector, gpuWaveform, hashes)
        }
    }
}
