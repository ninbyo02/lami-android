package io.github.ninbyo02.lami.asr.foundation.wake

import io.github.ninbyo02.lami.tts.JapaneseMorphology
import io.github.ninbyo02.lami.tts.SpeechQualityPhonemes
import io.github.ninbyo02.lami.tts.SpeechQualityReading
import java.text.Normalizer
import java.util.Locale

internal const val DEFAULT_WAKE_WORD = "オッケー、ラミィ"

internal data class WakeWordConfiguration(
    val enabled: Boolean = false,
    val phrase: String = DEFAULT_WAKE_WORD,
    val reading: String = "",
)

/** An empty command means the caller should open the usual voice-input session. */
internal data class WakeWordDetection(val command: String? = null)

/** Compiles a Japanese pronunciation into the phone inventory of the bundled KWS model. */
internal class JapaneseWakeWord private constructor(
    val phrase: String,
    val reading: String,
    private val completePronunciations: Set<List<String>>,
    private val pronunciations: Set<List<String>>,
) {
    private val matcher = WakeWordMatcher(phrase, 1..64)

    fun keywordGraph(): String = pronunciations
        .flatMap(::devoicedVariants)
        .distinct()
        .joinToString("\n", postfix = "\n") { it.joinToString(" ") + " @wake" }

    /** Candidate spellings for a modest contextual bias in the second ASR pass. */
    fun recognitionSpellings(): List<String> = listOf(phrase, reading, SpeechQualityReading.hiragana(reading))
        .map { Normalizer.normalize(it, Normalizer.Form.NFKC).filterNot(::isSeparator) }
        .filter { it.isNotBlank() }.distinct()

    /** The independent ASR must hear the wake word at the beginning of the utterance. */
    fun confirm(transcript: String): WakeWordDetection? {
        val text = transcript.trim()
        if (text.isEmpty()) return null
        if (matches(text)) return WakeWordDetection()

        // Token and punctuation boundaries prevent a short wake word from matching the
        // beginning of an unrelated word, e.g. ラミ inside ラミネート.
        val boundaries = JapaneseMorphology.tokenize(text).map { it.position + it.surface.length }.toMutableSet()
        text.indices.filter { isSeparator(text[it]) }.forEach(boundaries::add)
        val last = minOf(text.lastIndex, MAX_PREFIX_LENGTH)
        val completePhraseIsDistinctive = completePronunciations.all { it.size >= 6 }
        for (end in last downTo 1) {
            val prefix = text.substring(0, end)
            if (end in boundaries) {
                if (!matches(prefix)) continue
            } else {
                // A recognizer can merge consecutive katakana words. A full distinctive
                // pronunciation is sufficient even when the tokenizer cannot separate them;
                // the optional shortened name still requires a real word boundary.
                if (!completePhraseIsDistinctive || !matches(prefix, completePronunciations)) continue
            }
            val command = text.substring(end).trimStart(::isSeparator).trim()
            return WakeWordDetection(command.takeIf(String::isNotEmpty))
        }
        return null
    }

    /** Background speech before the spotted phrase can justify a fresh input session only. */
    fun confirmTrailingWakeWord(transcript: String): Boolean {
        val text = transcript.trim()
        if (text.isEmpty()) return false
        if (matches(text)) return true
        val starts = JapaneseMorphology.tokenize(text).map { it.position }.toMutableSet()
        text.indices.filter { isSeparator(text[it]) }.forEach { starts.add(it + 1) }
        return starts.any { start ->
            start in 1 until text.length && text.length - start <= MAX_PREFIX_LENGTH && matches(text.substring(start))
        }
    }

    private fun matches(text: String, accepted: Set<List<String>> = pronunciations): Boolean {
        if (matcher.matches(text)) return true
        val kana = suggestReading(text) ?: return false
        val phones = phones(kana) ?: return false
        return phones in accepted
    }

    companion object {
        private const val MAX_PREFIX_LENGTH = 64
        private val latinOk = Regex("(?<![A-Za-z])OK(?![A-Za-z])", RegexOption.IGNORE_CASE)
        private val latinLami = Regex("(?<![A-Za-z])LAMI(?![A-Za-z])", RegexOption.IGNORE_CASE)
        private val smallVowels = mapOf('ァ' to "a", 'ィ' to "i", 'ゥ' to "u", 'ェ' to "e", 'ォ' to "o")
        private val voiceless = setOf("k", "ky", "kw", "s", "sh", "t", "ts", "ch", "h", "hy", "f", "fy", "p", "py")
        private val punctuationTypes = setOf(
            Character.CONNECTOR_PUNCTUATION.toInt(), Character.DASH_PUNCTUATION.toInt(),
            Character.START_PUNCTUATION.toInt(), Character.END_PUNCTUATION.toInt(),
            Character.INITIAL_QUOTE_PUNCTUATION.toInt(), Character.FINAL_QUOTE_PUNCTUATION.toInt(),
            Character.OTHER_PUNCTUATION.toInt(),
        )

        fun compile(phrase: String, reading: String = ""): JapaneseWakeWord {
            WakeWordMatcher(phrase, 1..64)
            val kana = if (reading.isBlank()) suggestReading(phrase) else asKana(reading)
            require(!kana.isNullOrEmpty()) { "呼びかけ語の読みをひらがな・カタカナで入力してください。" }
            val variants = linkedSetOf(kana)
            if ("オッケー" in kana) variants += kana.replace("オッケー", "オーケー")
            if ("オーケー" in kana) variants += kana.replace("オーケー", "オッケー")
            val complete = variants.mapNotNull(::phones).filter { it.size >= 2 }.toSet()
            require(complete.isNotEmpty()) { "呼びかけ語の読みを認識できません。読みを確認してください。" }
            // ASR and speakers can shorten the final vowel in LAMI's name.
            variants.toList().forEach { variant ->
                if (variant.endsWith("ラミィ") || variant.endsWith("ラミー")) {
                    variants += variant.dropLast(1)
                }
            }
            val pronunciations = variants.mapNotNull(::phones).filter { it.size >= 2 }.toSet()
            require(pronunciations.isNotEmpty()) { "呼びかけ語の読みを認識できません。読みを確認してください。" }
            return JapaneseWakeWord(phrase.trim(), kana, complete, pronunciations)
        }

        /** Use the existing IPADIC analyzer; unusual names can supply their exact kana reading. */
        fun suggestReading(text: String): String? {
            val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC)
                .replace(latinOk, "オッケー").replace(latinLami, "ラミィ")
            return buildString {
                for (word in JapaneseMorphology.tokenize(normalized)) {
                    if (word.surface.all(::isSeparator)) continue
                    val reading = word.pronunciation.takeUnless { it.isNullOrBlank() || it == "*" }
                        ?: word.reading.takeUnless { it.isNullOrBlank() || it == "*" }
                        ?: word.surface
                    append(asKana(reading) ?: return null)
                }
            }.takeIf(String::isNotEmpty)
        }

        private fun asKana(value: String): String? {
            val kana = Normalizer.normalize(value, Normalizer.Form.NFKC)
                .filterNot(::isSeparator)
                .map { if (it in 'ぁ'..'ゖ') (it.code + 0x60).toChar() else it }
                .joinToString("")
            return kana.takeIf { it.length in 1..128 && it.all { c -> c in 'ァ'..'ヶ' || c == 'ー' } }
        }

        private fun phones(kana: String): List<String>? {
            val morae = SpeechQualityReading.canonical(kana).split('|')
            val result = mutableListOf<String>()
            for (mora in morae) {
                val mapped = SpeechQualityPhonemes.expected(mora)?.split(' ')
                if (mapped != null) {
                    result += mapped
                    continue
                }
                // For spellings such as ミィ, retain both voiced vowel frames.
                val vowel = smallVowels[mora.lastOrNull()] ?: return null
                if (mora.length != 2) return null
                val base = SpeechQualityPhonemes.expected(mora.first().toString())?.split(' ') ?: return null
                if (base.lastOrNull() == vowel) result += base + vowel
                else if (base.size == 2) result += listOf(base.first(), vowel)
                else return null
            }
            return result.takeIf { it.isNotEmpty() }
        }

        private fun devoicedVariants(phones: List<String>): List<List<String>> {
            val positions = phones.indices.filter { index ->
                phones[index] in listOf("i", "u") &&
                    phones.getOrNull(index - 1) in voiceless &&
                    (index == phones.lastIndex || phones.getOrNull(index + 1) in voiceless)
            }
            if (positions.isEmpty()) return listOf(phones)
            fun devoice(indices: Set<Int>) = phones.mapIndexed { index, phone ->
                if (index in indices) phone.uppercase(Locale.ROOT) else phone
            }
            return (listOf(phones, devoice(positions.toSet())) + positions.take(6).map { devoice(setOf(it)) }).distinct()
        }

        private fun isSeparator(char: Char): Boolean = char.isWhitespace() || Character.getType(char) in punctuationTypes
    }
}
