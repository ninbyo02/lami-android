package io.github.ninbyo02.lami.tts

import java.text.Normalizer

/** Unit glyphs carry meaning even though Unicode categorizes them like decorations. */
internal object SpeechUnits {
    private val readings = mapOf(
        '㎍' to "マイクログラム", '㎎' to "ミリグラム", '㎏' to "キログラム",
        '㎕' to "マイクロリットル", '㎖' to "ミリリットル", '㎗' to "デシリットル", '㎘' to "キロリットル",
        '㎛' to "マイクロメートル", '㎜' to "ミリメートル", '㎝' to "センチメートル", '㎞' to "キロメートル",
        '㎟' to "平方ミリメートル", '㎠' to "平方センチメートル", '㎡' to "平方メートル", '㎢' to "平方キロメートル",
        '㎣' to "立方ミリメートル", '㎤' to "立方センチメートル", '㎥' to "立方メートル", '㎦' to "立方キロメートル",
        '㎐' to "ヘルツ", '㎑' to "キロヘルツ", '㎒' to "メガヘルツ", '㎓' to "ギガヘルツ",
        '㎩' to "パスカル", '㎪' to "キロパスカル", '㎫' to "メガパスカル", '㎬' to "ギガパスカル",
        '㎷' to "ミリボルト", '㎸' to "キロボルト", '㎃' to "ミリアンペア", '㎄' to "キロアンペア",
        '㎽' to "ミリワット", '㎾' to "キロワット", '㎿' to "メガワット",
        '㏄' to "シーシー", '㌔' to "キロ", '㌘' to "グラム", '㍍' to "メートル", '㍑' to "リットル",
        '°' to "度", '℃' to "度", '℉' to "度（華氏）",
    )
    private val boundary = ProtectedReadingBoundary(readings.values.distinct())
    private val protected = Regex("(`{1,3})[\\s\\S]*?\\1|(?:[a-z][a-z0-9+.-]*://|mailto:|tel:|www\\.)[^\\s`、。！？「」『』]+|" +
        "[A-Za-zＡ-Ｚａ-ｚ_][A-Za-zＡ-Ｚａ-ｚ0-9０-９_]*[°℃℉\\u3300-\\u33FF][A-Za-zＡ-Ｚａ-ｚ0-9０-９_]+", RegexOption.IGNORE_CASE)
    private val celsius = Regex("°[ \\t　]*[CcＣｃ]")
    private val fahrenheit = Regex("°[ \\t　]*[FfＦｆ]")
    private val japanese = Regex("[\\p{sc=Han}\\p{sc=Hiragana}\\p{sc=Katakana}]")
    private val latin = Regex("[A-Za-zＡ-Ｚａ-ｚ]")
    private val pendingQuantity = Regex(
        "(?<![A-Za-zＡ-Ｚａ-ｚ0-9０-９_.])(?:[A-Za-zＡ-Ｚａ-ｚ_][A-Za-zＡ-Ｚａ-ｚ0-9０-９_]*|" +
            "[+＋−－-]?[ \\t　]*[0-9０-９]+(?:[.,．，][0-9０-９]*)?)" +
            "(?:[ \\t　]*(?:°[ \\t　]*[CcFfＣｃＦｆ]?|[℃℉\\u3300-\\u33FF])[A-Za-zＡ-Ｚａ-ｚ0-9０-９_]*)?[ \\t　]*$",
    )

    /** A later unit or identifier suffix must not change a number already queued for speech. */
    fun completePrefix(text: String, final: Boolean): String {
        if (final) return text
        val match = pendingQuantity.find(text) ?: return text
        return text.substring(0, match.range.first)
    }

    fun hasJapaneseContext(text: String): Boolean {
        val context = fahrenheit.replace(celsius.replace(text, ""), "")
        return japanese.containsMatchIn(text) || !latin.containsMatchIn(context)
    }

    fun render(text: String, normalizeDegrees: Boolean = true): String {
        if (text.none { it in '\u3300'..'\u33FF' || it == '°' || it == '℃' || it == '℉' }) return text
        return mapProse(text) { renderUnits(it, normalizeDegrees) }
    }

    internal fun mapProse(text: String, transform: (String) -> String): String = buildString {
            var cursor = 0
            for (span in protected.findAll(text)) {
                append(transform(text.substring(cursor, span.range.first)))
                append(span.value)
                cursor = span.range.last + 1
            }
            append(transform(text.substring(cursor)))
    }

    private fun renderUnits(text: String, normalizeDegrees: Boolean): String = buildString {
        val source = if (normalizeDegrees) fahrenheit.replace(celsius.replace(text, "℃"), "℉") else text
        for (char in source) {
            val unit = readings[char]
            when {
                !normalizeDegrees && char in "°℃℉" -> append(char)
                unit != null -> append(unit)
                char in '\u3300'..'\u33FF' -> append(Normalizer.normalize(char.toString(), Normalizer.Form.NFKC))
                else -> append(char)
            }
        }
    }

    fun splitsReading(text: String, end: Int): Boolean = boundary.splits(text, end)
}
