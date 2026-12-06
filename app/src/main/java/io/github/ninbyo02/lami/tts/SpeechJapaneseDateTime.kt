package io.github.ninbyo02.lami.tts

import java.time.DateTimeException
import java.time.LocalDate

/** Deterministic calendar/clock readings, confined to speech; display text stays unchanged. */
internal object SpeechJapaneseDateTime {
    private const val D = "[0-9０-９]"
    private const val H = "[ \\t　]*"
    private const val START = "(?<![A-Za-zＡ-Ｚａ-ｚ0-9０-９_+＋−－/／.．-])(?<!$D[,，:：])"
    private const val END = "(?![A-Za-zＡ-Ｚａ-ｚ_]|[.,:．，：]$D)"
    private const val WRITTEN_DATE = "($D{1,4})${H}年${H}($D{1,2})${H}月${H}($D{1,2})${H}日"
    private const val SEPARATED_DATE = "($D{4})([/／－-])($D{1,2})\\2($D{1,2})"
    private const val MONTH_DAY = "($D{1,2})${H}月${H}($D{1,2})${H}日"
    private const val WRITTEN_CLOCK = "($D{1,2})${H}時${H}($D{1,2})${H}分(?:${H}($D{1,2})${H}秒)?"
    private const val COLON_CLOCK = "($D{1,2})[:：]($D{2})(?:[:：]($D{2}))?"
    private const val SHORT_DATE = "($D{1,2})[/／]($D{1,2})"
    private const val SHORT_DATE_CLOCK = "$D{1,2}[/／]$D{1,2}[ \\t　]+(?:$WRITTEN_CLOCK|$COLON_CLOCK)(?!$D)"
    private const val COUNTER = "($D{1,4})${H}(年|月|日|時|分|秒)"
    private val writtenDate = Regex(WRITTEN_DATE)
    private val separatedDate = Regex(SEPARATED_DATE)
    private val monthDay = Regex(MONTH_DAY)
    private val writtenClock = Regex(WRITTEN_CLOCK)
    private val colonClock = Regex(COLON_CLOCK)
    private val shortDateClock = Regex("$SHORT_DATE[ \\t　]+(.+)")
    private val shortDate = Regex(SHORT_DATE)
    private val counter = Regex(COUNTER)
    // A unit ends a number even when the next component immediately follows (28日22時).
    // Symbol formats still require a digit boundary, so malformed long fields stay untouched.
    private val token = Regex("$START(?:$SHORT_DATE_CLOCK|$WRITTEN_DATE|$D{4}[/／－-]$D{1,2}[/／－-]$D{1,2}(?!$D)|$MONTH_DAY|$SHORT_DATE(?!$D|[/／])|$WRITTEN_CLOCK|$COLON_CLOCK(?!$D)|$COUNTER)$END")
    private val ratioPrefix = Regex("(?:比率|割合|比)(?:は|が|を|[:：])?$H$")
    private val ratioSuffix = Regex("^(?:の(?:比|割合)|[対章節])")
    private val calendarPrefix = Regex("(?:今月|来月|先月|翌月|毎月)(?:の)?$H$|$D{1,2}月の$H$|(?:日付|開催日|締切日|誕生日|今日は)(?:は|が|[:：])?$H$")
    private val shortDateCalendarWords = listOf("日付", "予約日時", "予約日", "予定日時", "予定日", "予約", "予定", "開催日", "締切日", "誕生日", "取得時刻", "センサー記録", "終了予定", "今日", "明日", "昨日")
    private val shortDateCalendarCue = shortDateCalendarWords.sortedByDescending(String::length).joinToString("|", "(?:", ")")
    private val shortDateCalendarIntroducer = "$shortDateCalendarCue(?:は|が|を|の|[:：])?"
    private val shortDateCalendarEndings = listOf("予約", "予定", "開催", "締切", "誕生日")
    private val shortDateCalendarEnding = shortDateCalendarEndings.joinToString("|", "(?:", ")")
    private val shortDateCalendarPrefix = Regex("$shortDateCalendarIntroducer$H$")
    private val shortDateCalendarSuffix = Regex("^の$shortDateCalendarEnding")
    private val contextualShortDate = Regex("$shortDateCalendarIntroducer$H$SHORT_DATE(?!$D|[/／])")
    private val shortDateWithCalendarSuffix = Regex("$START${SHORT_DATE}の$shortDateCalendarEnding")
    private val mathematicalDatePrefix = Regex("(?:分数|比率|割合|確率|計算式|式|バージョン|型番)(?:は|が|を|の|[:：])?$H$")
    private val oneDayDuration = Regex("^(?:間|中|あたり|当たり|ごと|毎|に$D+回)")
    private val fractionSuffix = Regex("^の$D")
    private val nextClock = Regex("^$D{1,2}(?:${H}時|[:：]$D{2})")
    private val pending = Regex("$START$D{1,4}(?:${H}年${H}(?:$D{1,2}(?:${H}月${H}(?:$D{1,2}日?)?)?)?|" +
        "${H}月${H}(?:$D{1,2}日?)?|${H}時${H}(?:$D{1,2}(?:分${H}(?:$D{1,2}秒?)?)?)?|" +
        "[:：]$D{0,2}(?:[:：]$D{0,2})?)?$")
    private val pendingSymbolDate = Regex("$START$D{4}[/／－-]$D{0,2}(?:[/／－-]$D{0,2})?$")
    private val pendingShortDate = Regex("$START$D{1,2}[/／]$D{0,2}(?:[ \\t　]+$D{0,2}(?:[:：]$D{0,2}(?:[:：]$D{0,2})?|時$H$D{0,2}(?:分$H$D{0,2}秒?)?)?)?$H$")
    // Keep the short, bounded calendar cue with M/D, even across one-character LLM updates.
    // Otherwise a speech chunk beginning at 11/29 loses the context that separates it from a fraction.
    private val pendingCalendarDate = Regex("$shortDateCalendarIntroducer$H(?:$D{1,2}(?:[/／]$D{0,2})?)?$H$")
    private fun prefixes(words: List<String>): String = words.flatMap { word -> (1..word.length).map(word::take) }
        .distinct().sortedByDescending(String::length).joinToString("|", "(?:", ")") { Regex.escape(it) }
    private val pendingCalendarWord = Regex(prefixes(shortDateCalendarWords) + "$")
    private val pendingCalendarSuffix = Regex("$START${SHORT_DATE}の" + prefixes(shortDateCalendarEndings) + "?$")
    private val numbers = listOf("ぜろ", "いち", "に", "さん", "よん", "ご", "ろく", "なな", "はち", "きゅう")
    private val eraOffsets = mapOf("明治" to 1867, "大正" to 1911, "昭和" to 1925, "平成" to 1988, "令和" to 2018)
    private val months = listOf("", "いちがつ", "にがつ", "さんがつ", "しがつ", "ごがつ", "ろくがつ",
        "しちがつ", "はちがつ", "くがつ", "じゅうがつ", "じゅういちがつ", "じゅうにがつ")
    private val days = mapOf(1 to "ついたち", 2 to "ふつか", 3 to "みっか", 4 to "よっか", 5 to "いつか",
        6 to "むいか", 7 to "なのか", 8 to "ようか", 9 to "ここのか", 10 to "とおか", 14 to "じゅうよっか",
        17 to "じゅうしちにち", 19 to "じゅうくにち", 20 to "はつか", 24 to "にじゅうよっか",
        27 to "にじゅうしちにち", 29 to "にじゅうくにち")
    private val minutes = listOf("じゅっぷん", "いっぷん", "にふん", "さんぷん", "よんぷん",
        "ごふん", "ろっぷん", "ななふん", "はっぷん", "きゅうふん")
    private val spokenNumber = "(?:ぜろ|れい|いち|に|さん|よん|よ|ご|ろく|なな|はち|きゅう|しち|し|く|じゅう|じゅっ|いっ|ろっ|はっ|ひゃく|びゃく|ぴゃく|せん|ぜん)+"
    private val spokenCounter = Regex("$spokenNumber(?:ねん|がつ|にち|じ|ふん|ぷん|びょう)|" +
        days.values.distinct().sortedByDescending(String::length).joinToString("|") { Regex.escape(it) })
    private val speechClock by lazy {
        fun forms(values: List<String>) = values.distinct().sortedByDescending(String::length).joinToString("|") { Regex.escape(it) }
        val hours = forms((0..24).map(::hour))
        val minutes = forms((0..59).map(::minute))
        val seconds = forms((0..59).map { number(it) + "びょう" })
        Regex("($hours)$H($minutes)(?:$H($seconds))?(?:[ \\t　]+(?=です|でした|の|に))?")
    }
    private val speechCalendar by lazy {
        fun forms(values: List<String>) = values.distinct().sortedByDescending(String::length).joinToString("|") { Regex.escape(it) }
        Regex("(${forms(months.drop(1))})$H(${forms((1..31).map { day(it, calendar = true) })})")
    }
    private val speechCalendarClock by lazy {
        Regex("${speechCalendar.pattern}$H${speechClock.pattern}(?:$H[のに])?")
    }

    /** The mixed number/counter spelling clarifies the two date words on the accepted voice. */
    internal fun nativeCalendarInput(text: String): String = SpeechUnits.mapProse(text) { prose ->
        speechCalendar.replace(prose) { match ->
            fun numberWithUnit(value: String, unit: String): String = value.removeSuffix(unit)
                .map { if (it in 'ぁ'..'ゖ') (it.code + 0x60).toChar() else it }.joinToString("") + unit
            val month = numberWithUnit(match.groupValues[1], "がつ")
            val day = match.groupValues[2].let { if (it.endsWith("にち")) numberWithUnit(it, "にち") else it }
            "$month $day"
        }
    }

    internal fun hasCalendarReading(text: String): Boolean {
        var found = false
        SpeechUnits.mapProse(text) { prose -> found = found || speechCalendar.containsMatchIn(prose); prose }
        return found
    }

    /** Native-only word boundaries; the displayed clock and streaming source stay exact. */
    internal fun nativeClockInput(text: String): String = SpeechUnits.mapProse(text) { prose ->
        speechClock.replace(prose) { match ->
            listOf(match.groupValues[1], match.groupValues[2], match.groupValues[3]).filter(String::isNotEmpty)
                .joinToString(" ") { counter ->
                    // These compared endings retain /j/ in 七時 and 二十二時.
                    if (counter == "しちじ") "しちジ" else if (counter == "にじゅうにじ") "にじゅうにじ" else {
                        val unit = listOf("びょう", "ふん", "ぷん", "じ").first { counter.endsWith(it) }
                        counter.removeSuffix(unit).map { if (it in 'ぁ'..'ゖ') (it.code + 0x60).toChar() else it }.joinToString("") + unit
                    }
                }
        }
    }

    internal fun hasClockReading(text: String): Boolean {
        var found = false
        SpeechUnits.mapProse(text) { prose -> found = found || speechClock.containsMatchIn(prose); prose }
        return found
    }

    fun render(text: String): String {
        if (text.none { it in "年月日時分秒:/／：－-" }) return text
        val readSymbols = SpeechUnits.hasJapaneseContext(text)
        return SpeechUnits.mapProse(text) { prose -> renderProse(prose, readSymbols) }
    }

    private fun renderProse(text: String, readSymbols: Boolean): String = token.replace(text) { match ->
        val value = match.value
        val after = text.substring(match.range.last + 1)
        val before = text.substring(maxOf(0, match.range.first - 24), match.range.first)
        shortDateClock.matchEntire(value)?.let {
            val month = it.groupValues[1].number()
            val day = it.groupValues[2].number()
            val spokenClock = clockReading(it.groupValues[3])
            return@replace if (readSymbols && !mathematicalDatePrefix.containsMatchIn(before) && !ratioSuffix.containsMatchIn(after) &&
                validDate(2000, month, day) && spokenClock != null)
                months[month] + day(day, calendar = true) + " " + spokenClock else value
        }
        writtenDate.matchEntire(value)?.let {
            val year = it.groupValues[1].number()
            val month = it.groupValues[2].number()
            val day = it.groupValues[3].number()
            val eraOffset = eraOffsets.entries.firstOrNull { entry -> before.trimEnd().endsWith(entry.key) }?.value ?: 0
            return@replace if (year in 1..9999 && validDate(year + eraOffset, month, day))
                year(year) + months[month] + day(day, calendar = true) + clockBoundary(after) else value
        }
        separatedDate.matchEntire(value)?.let {
            val year = it.groupValues[1].number()
            val month = it.groupValues[3].number()
            val day = it.groupValues[4].number()
            return@replace if (readSymbols && validDate(year, month, day))
                year(year) + months[month] + day(day, calendar = true) + clockBoundary(after) else value
        }
        monthDay.matchEntire(value)?.let {
            val month = it.groupValues[1].number()
            val day = it.groupValues[2].number()
            return@replace if (validDate(2000, month, day)) months[month] + day(day, calendar = true) + clockBoundary(after) else value
        }
        shortDate.matchEntire(value)?.let {
            val month = it.groupValues[1].number()
            val day = it.groupValues[2].number()
            return@replace if (readSymbols && !mathematicalDatePrefix.containsMatchIn(before) && validDate(2000, month, day) &&
                (shortDateCalendarPrefix.containsMatchIn(before) || shortDateCalendarSuffix.containsMatchIn(after)))
                months[month] + day(day, calendar = true) else value
        }
        val clock = writtenClock.matchEntire(value) ?: colonClock.matchEntire(value)
        if (clock != null) {
            val colon = ':' in value || '：' in value
            val spoken = clockReading(value)
            return@replace if (spoken != null && (!colon || readSymbols && !ratioPrefix.containsMatchIn(before) && !ratioSuffix.containsMatchIn(after))) spoken else value
        }
        val parts = counter.matchEntire(value) ?: return@replace value
        val digits = parts.groupValues[1]
        val amount = digits.number()
        when (parts.groupValues[2]) {
            "年" -> if (amount in 1..9999) year(amount) else value
            "月" -> if (digits.length <= 2 && amount in 1..12 && !after.startsWith("間")) months[amount] else value
            "日" -> if (digits.length <= 2 && amount in 1..31)
                day(amount, calendar = (calendarPrefix.containsMatchIn(before) || after.startsWith("付")) &&
                    !oneDayDuration.containsMatchIn(after)) + clockBoundary(after) else value
            "時" -> if (digits.length <= 2 && amount in 0..24 && after.firstOrNull() !in listOf('間', '限', '点', '代')) hour(amount) else value
            "分" -> if (digits.length <= 2 && amount in 0..59 && !fractionSuffix.containsMatchIn(after) &&
                after.firstOrNull() !in listOf('割', '類', '岐', '野', '配')) minute(amount) else value
            "秒" -> if (digits.length <= 2 && amount in 0..59) number(amount) + "びょう" else value
            else -> value
        }
    }

    private fun clockReading(value: String): String? {
        val clock = writtenClock.matchEntire(value) ?: colonClock.matchEntire(value) ?: return null
        val hour = clock.groupValues[1].number()
        val minute = clock.groupValues[2].number()
        val second = clock.groups[3]?.value?.number()
        if (hour !in 0..24 || minute !in 0..59 || second != null && second !in 0..59 ||
            hour == 24 && (minute != 0 || (second ?: 0) != 0)) return null
        return hour(hour) + minute(minute) + (second?.let { number(it) + "びょう" } ?: "")
    }

    /** No dictionary initialization, synthesis or waits on the LLM streaming callback. */
    fun streamingTokenRanges(text: String): List<IntRange> =
        token.findAll(text).map { it.range }.toList() + contextualShortDate.findAll(text).map { it.range }.toList() +
            shortDateWithCalendarSuffix.findAll(text).map { it.range }.toList() + pendingRanges(text)

    private fun pendingRanges(text: String): List<IntRange> = listOf(pending, pendingSymbolDate, pendingShortDate,
        pendingCalendarDate, pendingCalendarWord, pendingCalendarSuffix).mapNotNull { it.find(text)?.range }

    fun pendingStart(text: String): Int? = pendingRanges(text).minOfOrNull { it.first }

    fun splitsReading(text: String, end: Int): Boolean = end > 0 && end <= text.length &&
        streamingTokenRanges(text).any { end > it.first && end <= it.last }

    /** The expanded kana may exceed a synthesis phrase's character budget. Keep each counter whole. */
    fun spokenTokenRanges(text: String): List<IntRange> {
        val kana = text.map { if (it in 'ァ'..'ヶ') (it.code - 0x60).toChar() else it }.joinToString("")
        // Keep a short timestamp and its following particle in one synthesis phrase.
        // Bound this extra context so an 80-character phrase can retain its native budget.
        val timestamps = speechCalendarClock.findAll(kana).map { it.range }.filter {
            kana.codePointCount(it.first, it.last + 1) <= 32
        }.toList()
        return spokenCounter.findAll(kana).map { it.range }.toList() +
            speechCalendar.findAll(kana).map { it.range }.toList() + timestamps
    }

    private fun validDate(year: Int, month: Int, day: Int): Boolean = try {
        LocalDate.of(year, month, day)
        year in 1..9999
    } catch (_: DateTimeException) { false }

    private fun String.number(): Int = fold(0) { value, digit -> value * 10 + digit.digitToInt() }
    // A spoken-only word boundary also gives long dates a natural synthesis split.
    // It adds no fixed pause and never affects the displayed timestamp.
    private fun clockBoundary(after: String): String = if (nextClock.containsMatchIn(after)) " " else ""
    // Select the compared year spelling while the numeric token is still known.
    // Inferring a year later from kana can swallow an adjacent particle such as に.
    private fun year(value: Int): String {
        val reading = if (value % 10 == 4) (if (value > 4) number(value - 4) else "") + "よねん"
            else number(value) + "ねん"
        return reading.map { if (it in 'ぁ'..'ゖ') (it.code + 0x60).toChar() else it }.joinToString("")
    }
    private fun day(value: Int, calendar: Boolean): String =
        if (value == 1 && !calendar) "いちにち" else days[value] ?: (number(value) + "にち")
    private fun hour(value: Int): String = if (value == 0) "れいじ" else when (value % 10) {
        4 -> tens(value) + "よじ"
        7 -> tens(value) + "しちじ"
        9 -> tens(value) + "くじ"
        else -> number(value) + "じ"
    }
    private fun minute(value: Int): String = when {
        value == 0 -> "ぜろふん" // The user's requested reading, including 00分.
        value % 10 != 0 -> tens(value) + minutes[value % 10]
        else -> (if (value >= 20) numbers[value / 10] else "") + minutes[0]
    }
    private fun tens(value: Int): String = when (value / 10) {
        0 -> ""
        1 -> "じゅう"
        else -> numbers[value / 10] + "じゅう"
    }
    /** Cardinal quantities retain every place before a spoken physical unit. */
    internal fun cardinal(value: Long): String {
        require(value in 0L until 1_000_000_000_000L)
        if (value == 0L) return numbers[0]
        return buildString {
            for ((place, suffix) in listOf(100_000_000L to "おく", 10_000L to "まん", 1L to "")) {
                val group = (value / place % 10_000).toInt()
                if (group > 0) append(number(group)).append(suffix)
            }
        }
    }

    private fun number(value: Int): String {
        if (value == 0) return numbers[0]
        return buildString {
            when (val thousands = value / 1000) {
                0 -> Unit
                1 -> append("せん")
                3 -> append("さんぜん")
                8 -> append("はっせん")
                else -> append(numbers[thousands] + "せん")
            }
            when (val hundreds = value / 100 % 10) {
                0 -> Unit
                1 -> append("ひゃく")
                3 -> append("さんびゃく")
                6 -> append("ろっぴゃく")
                8 -> append("はっぴゃく")
                else -> append(numbers[hundreds] + "ひゃく")
            }
            append(tens(value % 100))
            if (value % 10 != 0) append(numbers[value % 10])
        }
    }
}
