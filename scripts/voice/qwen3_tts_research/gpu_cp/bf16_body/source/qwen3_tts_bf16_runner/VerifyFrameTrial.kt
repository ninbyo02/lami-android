package io.github.ninbyo02.lami.tts

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val CODES = 2048
private const val CODEBOOKS = 15
private const val RECORD_BYTES = (CODES + 1) * 4

fun main(args: Array<String>) {
    require(args.size == 1) { "Pass the binary token trace from --frame-trial" }
    val bytes = File(args.single()).readBytes()
    require(bytes.isNotEmpty() && bytes.size % (CODEBOOKS * RECORD_BYTES) == 0) { "Invalid token trace" }
    val records = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val sampler = LamiVoiceCodecSampler()
    val allowed = (0 until CODES).toSet()
    val logits = FloatArray(CODES)
    val frames = bytes.size / (CODEBOOKS * RECORD_BYTES)
    repeat(frames) { frame ->
        // The Talker makes one draw before the residual predictions. Its selected token
        // is already represented by the captured second input to the native benchmark.
        sampler.choose(floatArrayOf(0.0f), setOf(0))
        repeat(CODEBOOKS) { group ->
            for (code in logits.indices) logits[code] = records.float
            val expected = records.int
            val actual = sampler.choose(logits, allowed)
            check(expected == actual) { "Token mismatch in frame $frame, codebook $group: $expected vs $actual" }
        }
    }
    println("Verified ${frames * CODEBOOKS} sampled tokens with the production Kotlin sampler")
}
