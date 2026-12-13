package io.github.ninbyo02.lami.tts

import java.text.Normalizer

internal val speechLiteralSpans = Regex(
    "(`{1,3})[\\s\\S]*?\\1|(?:[a-z][a-z0-9+.-]*://|mailto:|tel:|www\\.)[^\\s`、。！？「」『』]+",
    RegexOption.IGNORE_CASE,
)

/** Unicode spelling for the JIS X 0213:2004 forms we pass to speech engines. */
internal object JisX0213SpeechText {
    private const val VOICING_BASES = "うかきくけこさしすせそたちつてとはひふへほゝウカキクケコサシスセソタチツテトハヒフヘホワヰヱヲヽ"
    private const val SEMIVOICING_BASES = "はひふへほハヒフヘホかきくけこカキクケコセツトㇷ"
    private val halfWidthKana = Regex("[\uFF61-\uFF9F]+")
    private val spacingVoicing = Regex("([$VOICING_BASES])゛")
    // The extra kana at JIS rows 4–6 include decomposed handakuten (か゚, セ゚, ㇷ゚).
    private val spacingSemiVoicing = Regex("([$SEMIVOICING_BASES])゜")
    private val variants = Regex("髙|𠮷|﨑|𠮟")
    private val kanjiVariation = Regex("(\\p{sc=Han})[\\uFE00-\\uFE0F\\x{E0100}-\\x{E01EF}]+")

    fun normalize(text: String, forSynthesis: Boolean = false): String = buildString(text.length) {
        var start = 0
        for (literal in speechLiteralSpans.findAll(text)) {
            append(normalizeRun(text.substring(start, literal.range.first), forSynthesis))
            append(literal.value)
            start = literal.range.last + 1
        }
        append(normalizeRun(text.substring(start), forSynthesis))
    }

    private fun normalizeRun(text: String, forSynthesis: Boolean): String {
        val kana = halfWidthKana.replace(text) { Normalizer.normalize(it.value, Normalizer.Form.NFKC) }
        val marks = spacingSemiVoicing.replace(spacingVoicing.replace(kana, "\$1\u3099"), "\$1\u309A")
        val canonical = Normalizer.normalize(marks, Normalizer.Form.NFC)
        return if (!forSynthesis) canonical else variants.replace(kanjiVariation.replace(canonical, "\$1")) { match ->
            when (match.value) {
                "髙" -> "高"
                "𠮷" -> "吉"
                "﨑" -> "崎"
                else -> "叱"
            }
        }
    }

    fun joinsSpacingMark(base: Int, mark: Int): Boolean {
        if (base > Char.MAX_VALUE.code) return false
        return when (mark) {
            0x309B -> base.toChar() in VOICING_BASES
            0x309C -> base.toChar() in SEMIVOICING_BASES
            0xFF9E, 0xFF9F -> base in 0xFF66..0xFF9D
            else -> false
        }
    }

    /** Match dictionary spelling while retaining offsets in the original phrase. */
    fun placeKey(point: Int): Int = when (point) {
        'ヶ'.code -> 'ケ'.code
        'ヵ'.code -> 'カ'.code
        '髙'.code -> '高'.code
        '﨑'.code -> '崎'.code
        0x20BB7 -> '吉'.code
        0x20B9F -> '叱'.code
        in 0xFF10..0xFF19, in 0xFF21..0xFF3A, in 0xFF41..0xFF5A -> point - 0xFEE0
        else -> point
    }
}
