package io.github.ninbyo02.lami.laya

import java.io.File
import java.util.Base64

fun main(args: Array<String>) {
    val (tokenizerPath, fixturePath) = args
    val prompt = if (args.getOrNull(2) == "appliance") layaAppliancePrompt else layaRouteV2Prompt
    var count = 0
    val model = LayaTokenizer(File(tokenizerPath))
    model.use { tokenizer ->
        File(fixturePath).forEachLine { line ->
            val (text, ids, attention, markers, mask) = line.split('\t')
            val request = String(Base64.getDecoder().decode(text), Charsets.UTF_8)
            val actual = tokenizer.encode(request, prompt)
            check(actual.inputIds.contentEquals(ids.intArray())) { "inputIds: row $count" }
            check(actual.attentionMask.contentEquals(attention.intArray())) { "attentionMask: row $count" }
            check(actual.markerPositions.contentEquals(markers.intArray())) { "markerPositions: row $count" }
            check(actual.markerMask.contentEquals(mask.intArray().map(Int::toByte).toByteArray())) {
                "markerMask: row $count"
            }
            count += 1
        }
        check(runCatching { tokenizer.encode("照明を全灯にして ".repeat(200)) }.exceptionOrNull() is IllegalArgumentException)
        check(runCatching { tokenizer.encode(" ") }.exceptionOrNull() is IllegalArgumentException)
    }
    check(runCatching { model.encode("照明を全灯にして") }.exceptionOrNull() is IllegalStateException)
    println("Kotlin/JNI vs Laya Python: $count requests × 4 tensors identical; long/blank/closed cases passed.")
}

private fun String.intArray(): IntArray = split(' ').map(String::toInt).toIntArray()
