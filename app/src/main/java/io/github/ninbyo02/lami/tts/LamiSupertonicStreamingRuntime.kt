package io.github.ninbyo02.lami.tts

/** Upstream sherpa ignores unknown options; require the patched native capability. */
internal object LamiSupertonicStreamingRuntime {
    val loaded: Boolean by lazy {
        runCatching {
            System.loadLibrary("sherpa-onnx-jni")
        }.isSuccess
    }

    private val streamingVersion: Int by lazy { if (loaded) runCatching { version() }.getOrDefault(0) else 0 }
    val available: Boolean get() = streamingVersion in 1..6
    val diagnosticsAvailable: Boolean get() = streamingVersion in 2..6
    val npuAvailable: Boolean get() = streamingVersion in 3..6
    val npuPreparationAvailable: Boolean get() = streamingVersion in 4..6
    val gpuAvailable: Boolean get() = streamingVersion in 5..6
    val autoLanguageAvailable: Boolean get() = streamingVersion == 6

    private external fun version(): Int
}
