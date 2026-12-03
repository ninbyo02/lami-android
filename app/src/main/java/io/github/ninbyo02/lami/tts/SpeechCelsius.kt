package io.github.ninbyo02.lami.tts

private const val WORD_CHAR = "A-Za-zＡ-Ｚａ-ｚ0-9０-９_"
private const val DIGIT = "[0-9０-９]"
private val celsiusTemperature = Regex(
    "(?<![$WORD_CHAR.+＋−－-])(?:([+＋−－-])[ \\t　]*)?($DIGIT+(?:[.．]$DIGIT+)?)[ \\t　]*" +
        "(?:℃|°[ \\t　]*[CcＣｃ])(?![$WORD_CHAR])",
)
private val japaneseCharacters = Regex("[\\p{sc=Han}\\p{sc=Hiragana}\\p{sc=Katakana}]")

internal fun readCelsiusForJapaneseSpeech(text: String): String = readCelsius(text, forceJapanese = false)

/** The app's Japanese voice must not revise an earlier unit when later prose changes language. */
internal fun readCelsiusForJapaneseVoice(text: String): String {
    if (!celsiusTemperature.containsMatchIn(text)) return text
    return SpeechUnits.mapProse(text) { readCelsius(it, forceJapanese = true) }
}

private fun readCelsius(text: String, forceJapanese: Boolean): String {
    if (!celsiusTemperature.containsMatchIn(text)) return text
    if (!forceJapanese && !japaneseCharacters.containsMatchIn(text) && celsiusTemperature.replace(text, "").any(Char::isLetter)) return text
    return celsiusTemperature.replace(text) { match ->
        val sign = when (match.groupValues[1]) {
            "" -> ""
            "+", "＋" -> "プラス"
            else -> "マイナス"
        }
        val amount = match.groupValues[2].map { char ->
            when (char) {
                in '０'..'９' -> char - 0xfee0
                '．' -> '.'
                else -> char
            }
        }.joinToString("")
        "$sign${amount}度"
    }
}
