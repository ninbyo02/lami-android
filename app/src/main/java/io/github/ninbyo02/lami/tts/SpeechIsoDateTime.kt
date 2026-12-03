package io.github.ninbyo02.lami.tts

import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import kotlin.math.abs

/** ISO dates in chat can be read aloud without exposing their syntax to the Japanese voice. */
internal object SpeechIsoDateTime {
    private const val DATE = "[0-9]{4}-[0-9]{2}-[0-9]{2}"
    private const val TIME = "T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:Z|[+-][0-9]{2}:[0-9]{2})?"
    private val token = Regex("(?<![A-Za-z0-9_])$DATE(?:$TIME)?(?![A-Za-z0-9_:+-]|\\.[0-9])")
    private val kana = Regex("[\\p{sc=Hiragana}\\p{sc=Katakana}]")

    // A partial generated date or timestamp can end before the next digit or offset arrives.
    // Bound each component so malformed input cannot block the Qwen phrase size limit.
    private const val PARTIAL_OFFSET = "(?:Z|[+-][0-9]{0,2}(?::[0-9]{0,2})?)?"
    private const val PARTIAL_TIME = "T[0-9]{0,2}(?::[0-9]{0,2}){0,2}$PARTIAL_OFFSET"
    private val streamingToken = Regex(
        "(?<![A-Za-z0-9_])(?:[0-9]{4}-[0-9]{0,2}(?:-[0-9]{0,2}(?:$PARTIAL_TIME)?)?|[0-9]{1,4}$)",
    )

    fun usesJapaneseReading(text: String): Boolean =
        kana.containsMatchIn(text) || token.replace(text, "").none(Char::isLetter)

    fun matchesToken(text: String): Boolean = token.matches(text)

    fun readInJapanese(text: String): String = token.replace(text) { readToken(it.value) }

    fun streamingTokenRanges(text: String): List<IntRange> =
        streamingToken.findAll(text).map { it.range }.toList()

    private fun readToken(value: String): String = try {
        val date = LocalDate.parse(value.take(10))
        val spokenDate = "${date.year}年${date.monthValue}月${date.dayOfMonth}日"
        if (value.length == 10) {
            spokenDate
        } else {
            val time = LocalTime.parse(value.substring(11, 19))
            val offset = value.substring(19).takeIf(String::isNotEmpty)?.let(ZoneOffset::of)
            "$spokenDate${time.hour}時${time.minute}分${time.second}秒${readOffset(offset)}"
        }
    } catch (_: DateTimeException) {
        if (value.length == 10) value else "無効な日時"
    }

    private fun readOffset(offset: ZoneOffset?): String {
        if (offset == null) return ""
        if (offset.totalSeconds == 0) return "（協定世界時）"
        val minutes = abs(offset.totalSeconds) / 60
        val hoursText = if (minutes >= 60) "${minutes / 60}時間" else ""
        val minutesText = if (minutes % 60 != 0) "${minutes % 60}分" else ""
        val direction = if (offset.totalSeconds > 0) "進んだ" else "遅れた"
        return "（協定世界時より$hoursText$minutesText${direction}時刻）"
    }
}
