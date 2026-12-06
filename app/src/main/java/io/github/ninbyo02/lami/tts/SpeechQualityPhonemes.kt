package io.github.ninbyo02.lami.tts

import android.content.Context
import androidx.annotation.Keep
import java.io.File
import java.security.MessageDigest
import kotlin.math.exp
import org.json.JSONObject

@Keep
internal data class SpeechQualityPhones(val phones: String, val confidence: Float, val weakest: Float,
    val positionsMs: List<Int> = emptyList())

/** Kana supplied by the user is the reference. Never derive it from the ASR's kanji. */
internal object SpeechQualityPhonemes {
    private val table = buildMap<String, List<String>> {
        fun row(kana: String, consonants: List<String>, vowels: String = "aiueo") {
            kana.forEachIndexed { i, c -> put(c.toString(), listOf(consonants[i], vowels[i].toString()).filter(String::isNotEmpty)) }
        }
        row("アイウエオ", List(5) { "" })
        row("カキクケコ", List(5) { "k" }); row("ガギグゲゴ", List(5) { "g" })
        row("サシスセソ", listOf("s", "sh", "s", "s", "s"))
        row("ザジズゼゾ", listOf("z", "j", "z", "z", "z"))
        row("タチツテト", listOf("t", "ch", "ts", "t", "t"))
        row("ダヂヅデド", listOf("d", "j", "z", "d", "d"))
        row("ナニヌネノ", List(5) { "n" }); row("ハヒフヘホ", listOf("h", "h", "f", "h", "h"))
        row("バビブベボ", List(5) { "b" }); row("パピプペポ", List(5) { "p" })
        row("マミムメモ", List(5) { "m" }); row("ラリルレロ", List(5) { "r" })
        put("ヤ", listOf("y", "a")); put("ユ", listOf("y", "u")); put("ヨ", listOf("y", "o"))
        put("ワ", listOf("w", "a")); put("ヲ", listOf("o")); put("ヰ", listOf("i")); put("ヱ", listOf("e"))
        put("ン", listOf("N")); put("ッ", listOf("cl")); put("ヴ", listOf("v", "u"))
        for ((base, consonant) in mapOf("キ" to "ky", "ギ" to "gy", "シ" to "sh", "ジ" to "j", "チ" to "ch",
            "ヂ" to "j", "ニ" to "ny", "ヒ" to "hy", "ビ" to "by", "ピ" to "py", "ミ" to "my", "リ" to "ry")) {
            for ((small, vowel) in mapOf("ャ" to "a", "ュ" to "u", "ョ" to "o", "ェ" to "e")) put(base + small, listOf(consonant, vowel))
        }
        for ((base, consonant) in mapOf("フ" to "f", "ヴ" to "v", "ウ" to "w", "ツ" to "ts", "ト" to "t", "ド" to "d")) {
            for ((small, vowel) in mapOf("ァ" to "a", "ィ" to "i", "ゥ" to "u", "ェ" to "e", "ォ" to "o"))
                put(base + small, listOf(consonant, vowel))
        }
        put("ティ", listOf("t", "i")); put("ディ", listOf("d", "i"))
        for ((base, consonant) in mapOf("テ" to "ty", "デ" to "dy", "フ" to "fy"))
            for ((small, vowel) in mapOf("ャ" to "a", "ュ" to "u", "ョ" to "o")) put(base + small, listOf(consonant, vowel))
        for ((base, consonant) in mapOf("ク" to "kw", "グ" to "gw"))
            for ((small, vowel) in mapOf("ァ" to "a", "ィ" to "i", "ェ" to "e", "ォ" to "o", "ヮ" to "a")) put(base + small, listOf(consonant, vowel))
    }

    fun expected(canonicalMorae: String, originalKana: String? = null): String? {
        if (canonicalMorae.isBlank()) return null
        val morae = canonicalMorae.split('|')
        val literal = originalKana?.let(::literalMorae)?.takeIf { it.size == morae.size }
        val phones = morae.flatMapIndexed { index, mora ->
            val previousVowel = literal?.getOrNull(index - 1)?.let { table[it]?.lastOrNull() }
            // Japanese orthographic ei/ou can retain the second vowel or become a long vowel.
            // Keep BOTH morae. Explicit ee/oo/ー, and all other consonants/vowels, stay exact.
            when {
                mora == "エ" && literal?.get(index) == "イ" && previousVowel == "e" -> listOf("e/i")
                mora == "オ" && literal?.get(index) == "ウ" && previousVowel == "o" -> listOf("o/u")
                mora == "エ" && literal?.get(index) == "イ" -> listOf("i")
                mora == "オ" && literal?.get(index) == "ウ" -> listOf("u")
                else -> table[mora] ?: return null
            }
        }
        return phones.takeIf { it.size in 1..256 }?.joinToString(" ")
    }

    private fun literalMorae(text: String): List<String> {
        val kana = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC)
            .map { if (it in 'ぁ'..'ゖ') (it.code + 0x60).toChar() else it }
        val result = mutableListOf<String>()
        for (char in kana) when {
            char in "ァィゥェォャュョヮ" && result.isNotEmpty() -> result[result.lastIndex] += char
            char == 'ー' -> result.lastOrNull()?.let(table::get)?.lastOrNull()?.takeIf { it in listOf("a", "i", "u", "e", "o") }
                ?.let { result += mapOf("a" to "ア", "i" to "イ", "u" to "ウ", "e" to "エ", "o" to "オ").getValue(it) }
            char in 'ァ'..'ヶ' -> result += char.toString()
        }
        return result
    }

    private fun compatible(expected: String, actual: String): Boolean = actual in expected.split('/')

    fun matches(expected: String, actual: String): Boolean {
        val left = expected.split(' ').filter(String::isNotBlank); val right = actual.split(' ').filter(String::isNotBlank)
        return left.isNotEmpty() && left.size == right.size && left.indices.all { compatible(left[it], right[it]) }
    }

    fun preferred(reference: String): String = reference.split(' ').joinToString(" ") { it.substringBefore('/') }

    /** Unconstrained CTC decoding: the expected answer is never supplied to the recognizer. */
    fun decode(logits: FloatArray, vocabulary: List<String>): SpeechQualityPhones {
        require(vocabulary.size == 48 && logits.isNotEmpty() && logits.size % 48 == 0 && logits.all(Float::isFinite))
        val phones = mutableListOf<String>(); val confidence = mutableListOf<Float>(); val positions = mutableListOf<Int>()
        var previous = -1
        for (frame in 0 until logits.size / 48) {
            val offset = frame * 48
            val best = (0 until 48).maxBy { logits[offset + it] }
            if (best != previous && best != 0) {
                val token = vocabulary[best]
                if (token !in listOf("sil", "pau", "SOS", "EOS")) {
                    val maximum = logits[offset + best]
                    val probability = (1.0 / (0 until 48).sumOf { exp((logits[offset + it] - maximum).toDouble()) }).toFloat()
                    phones += when (token) { "I" -> "i"; "U" -> "u"; else -> token }
                    confidence += probability
                    // HuBERT has a 320-sample stride at 16 kHz; input has 500 ms of padding.
                    positions += (frame * 20 - 500).coerceAtLeast(0)
                }
            }
            previous = best
        }
        return SpeechQualityPhones(phones.joinToString(" "), confidence.average().toFloat().takeIf(Float::isFinite) ?: 0f,
            confidence.minOrNull() ?: 0f, positions)
    }

    fun differences(expected: String, actual: String): String {
        val left = expected.split(' ').filter(String::isNotBlank); val right = actual.split(' ').filter(String::isNotBlank)
        if (matches(expected, actual)) return ""
        val costs = Array(left.size + 1) { IntArray(right.size + 1) }
        for (i in 0..left.size) costs[i][0] = i
        for (j in 0..right.size) costs[0][j] = j
        for (i in 1..left.size) for (j in 1..right.size) costs[i][j] = minOf(costs[i - 1][j] + 1,
            costs[i][j - 1] + 1, costs[i - 1][j - 1] + if (compatible(left[i - 1], right[j - 1])) 0 else 1)
        val changes = mutableListOf<String>(); var i = left.size; var j = right.size
        while (i > 0 || j > 0) when {
            i > 0 && j > 0 && compatible(left[i - 1], right[j - 1]) -> { i--; j-- }
            i > 0 && costs[i][j] == costs[i - 1][j] + 1 -> { changes += "${i}音目 ${left[--i]} の抜けの疑い" }
            j > 0 && costs[i][j] == costs[i][j - 1] + 1 -> { changes += "${right[--j]} の追加の疑い" }
            else -> { changes += "${i}音目 ${left[--i]}→${right[--j]} の違い" }
        }
        return changes.asReversed().take(4).joinToString("、")
    }
}

/** Extra phoneme recognizer lives only in the low-priority audit process. */
@Keep
internal class SpeechQualityPhonemeRecognizer(private val context: Context, private val keepGoing: () -> Boolean) : AutoCloseable {
    private var handle = 0L
    private var vocabulary: List<String> = emptyList()

    fun recognize(pcm: FloatArray): SpeechQualityPhones {
        check(keepGoing())
        require(pcm.size in 1..24_000 * 16) { "音素検査の長さを超えています。" }
        if (handle == 0L) {
            val directory = prepare()
            val vocab = JSONObject(directory.resolve("vocab.json").readText())
            vocabulary = List(48) { id -> vocab.keys().asSequence().single { vocab.getInt(it) == id } }
            System.loadLibrary("lami_speech_phonemes")
            handle = nativeOpen(directory.resolve("model_q4.onnx").absolutePath.toByteArray(Charsets.UTF_8))
            check(handle != 0L)
        }
        val result = SpeechQualityPhonemes.decode(nativeRecognize(handle, SpeechQualityAudio.forRecognition(pcm)), vocabulary)
        check(keepGoing())
        return result
    }

    private fun prepare(): File {
        val root = "speech_quality/phonemes"
        val manifestText = context.assets.open("$root/manifest.json").bufferedReader().use { it.readText() }
        val manifest = JSONObject(manifestText); val signature = speechQualityHash(manifestText)
        val directory = context.noBackupFilesDir.resolve("speech_quality/phonemes/$signature")
        val ready = directory.resolve("ready")
        if (ready.isFile && ready.readText() == signature) return directory
        directory.mkdirs()
        val entries = manifest.getJSONArray("files")
        check(entries.length() == 2)
        for (index in 0 until entries.length()) {
            check(keepGoing())
            val row = entries.getJSONObject(index); val name = row.getString("name")
            check(name in listOf("model_q4.onnx", "vocab.json"))
            val temporary = directory.resolve("$name.part"); val digest = MessageDigest.getInstance("SHA-256")
            context.assets.open("$root/$name").use { input -> temporary.outputStream().use { output ->
                val buffer = ByteArray(256 * 1024)
                while (true) { check(keepGoing()); val count = input.read(buffer); if (count < 0) break
                    digest.update(buffer, 0, count); output.write(buffer, 0, count) }
            } }
            check(temporary.length() == row.getLong("bytes") && digest.digest().joinToString("") { "%02x".format(it) } == row.getString("sha256"))
            check(temporary.renameTo(directory.resolve(name)))
        }
        ready.writeText(signature)
        return directory
    }

    override fun close() { if (handle != 0L) nativeClose(handle); handle = 0L }
    private external fun nativeOpen(path: ByteArray): Long
    private external fun nativeRecognize(handle: Long, pcm: FloatArray): FloatArray
    private external fun nativeClose(handle: Long)
}
