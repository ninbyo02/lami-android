package io.github.ninbyo02.lami.tts

import java.text.Normalizer
import java.util.Locale

/** Japanese readings for common Latin names; unknown words retain their original spelling. */
internal object LamiJapaneseLoanwords {
    private val readings = mapOf(
        "google" to "グーグル", "calendar" to "カレンダー", "gmail" to "ジーメール",
        "youtube" to "ユーチューブ", "android" to "アンドロイド", "iphone" to "アイフォーン",
        "bluetooth" to "ブルートゥース", "wi-fi" to "ワイファイ", "wifi" to "ワイファイ",
        "chatgpt" to "チャットジーピーティー", "openai" to "オープンエーアイ",
        "nvidia" to "エヌビディア", "lami" to "ラミィ",
        "icl" to "アイシーエル", "lasik" to "レーシック",
        "ai" to "エーアイ", "tts" to "ティーティーエス", "api" to "エーピーアイ",
        "url" to "ユーアールエル", "pdf" to "ピーディーエフ", "usb" to "ユーエスビー",
        "pc" to "ピーシー", "cpu" to "シーピーユー", "gpu" to "ジーピーユー", "npu" to "エヌピーユー",
    )
    private val word = Regex("(?<![A-Za-zＡ-Ｚａ-ｚ0-9０-９_－-])[A-Za-zＡ-Ｚａ-ｚ]+(?:[-－][A-Za-zＡ-Ｚａ-ｚ]+)*(?![A-Za-zＡ-Ｚａ-ｚ0-9０-９_－-])")
    private val fullWidthWords = readings.keys.map { value -> value.map { char ->
        if (char in '!'..'~') (char.code + 0xFEE0).toChar() else char
    }.joinToString("") }
    private val boundary = ProtectedReadingBoundary(readings.keys + fullWidthWords + readings.values, ignoreCase = true)
    private val spoken = readings.values.distinct()

    fun render(text: String): String = SpeechUnits.mapProse(text) { prose ->
        word.replace(prose) { match ->
            readings[Normalizer.normalize(match.value, Normalizer.Form.NFKC).lowercase(Locale.ROOT)] ?: match.value
        }
    }

    fun splits(text: String, end: Int): Boolean = boundary.splits(text, end)
    fun hasReading(text: String): Boolean = spoken.any(text::contains)
}
