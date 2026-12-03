package io.github.ninbyo02.lami.tts

import java.io.File

internal data class LamiQwenBenchmarkTalker(
    val model: File,
    val sha256: String,
    val runtimeDirectory: File,
) {
    fun verify() {
        require(model.isFile && sha256.matches(Regex("[0-9a-f]{64}")) && benchmarkFileSha256(model) == sha256) {
            "Qwen Talker benchmark model hash mismatch"
        }
        require(runtimeDirectory.resolve("libLiteRt.so").isFile)
    }

    fun open() = LamiQwenLiteRtTalker(model, runtimeDirectory)
}
