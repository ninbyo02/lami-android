package io.github.ninbyo02.lami.ui.screens.home

import java.math.BigDecimal
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

private enum class ForecastField(val marker: String, val label: String, val englishLabel: String) {
    PLACE("[地域]", "地域", "location"),
    DATE("[日付]", "日付", "date"),
    WEATHER("[天気]", "天気", "conditions"),
    HIGH("[最高気温]", "最高気温", "high"),
    LOW("[最低気温]", "最低気温", "low"),
    PROBABILITY("[降水確率]", "降水確率", "chance of precipitation"),
}

internal fun localWeatherPromptInstructions(forecast: LocalWeatherForecast, userPrompt: String): String {
    val facts = forecastFields(forecast, englishWeatherPrompt(userPrompt))
    val requested = requestedFields(userPrompt).filter { it in facts }
    return buildString {
        appendLine("ユーザーの希望する口調で、短く自然な文章にしてください。")
        appendLine("予報の内容は書き直さず、この目印を文章に織り込んでください。アプリが実際の値に置き換えます。")
        appendLine("必須の目印: ${requested.joinToString("、") { it.marker }}")
        appendLine("使える目印と取得値:")
        facts.forEach { (field, value) -> appendLine("${field.marker} = $value") }
        appendLine("気温と降水確率の目印にはラベルも含まれます。同じ目印は一度だけ使ってください。")
        if (ForecastField.WEATHER in facts) appendLine("会話文に入れる例: [地域]の[日付]は[天気]だよ。")
        appendLine("質問に合えば、取得値を参考に持ち物や服装の提案を添えられます。")
        appendLine("取得値にない予報や時間帯は付け加えないでください。")
    }
}

internal fun groundedLocalWeatherReply(
    reply: String,
    forecast: LocalWeatherForecast,
    request: LocalWeatherRequest,
    userPrompt: String,
): String {
    val english = englishWeatherPrompt(userPrompt)
    val facts = forecastFields(forecast, english)
    val requested = requestedFields(userPrompt)
    val text = reply.trim().replace("「[天気]」", "[天気]")
    val modelReply = if (FORECAST_MARKER.containsMatchIn(text)) text else correctLocalWeatherReply(text, forecast)
    val masked = maskExactForecastFacts(modelReply, forecast, request)
    val mentioned = FORECAST_MARKER.findAll(masked).map { it.value }.toList()
    val supported = facts.keys.map(ForecastField::marker)
    val otherText = FORECAST_MARKER.replace(masked, "")
    val usesFacts = requested.filter { it in facts }.all { it.marker in mentioned }
    val body = if (usesFacts && mentioned.size == mentioned.distinct().size &&
        mentioned.all { it in supported } && !UNANCHORED_FORECAST.containsMatchIn(otherText)
    ) {
        facts.entries.fold(modelReply) { text, (field, value) -> text.replace(field.marker, value) }
    } else {
        forecastFallback(facts, requested, userPrompt, english)
    }
    val missing = requested.filter { it !in facts }
    if (missing.isEmpty()) return body
    val notice = if (english) {
        "Unavailable: ${missing.joinToString(", ") { it.englishLabel }}."
    } else {
        "${missing.joinToString("と") { it.label }}は確認できませんでした。"
    }
    return "$body\n\n$notice"
}

private fun forecastFields(forecast: LocalWeatherForecast, english: Boolean): Map<ForecastField, String> = buildMap {
    put(ForecastField.PLACE, forecast.place)
    put(ForecastField.DATE, forecast.date.format(if (english) ENGLISH_FORECAST_DATE else JAPANESE_FORECAST_DATE))
    forecast.conditions?.takeIf(String::isNotBlank)?.let {
        val conditions = forecastConditionForDisplay(it)
        put(ForecastField.WEATHER, if (english) conditions else "「$conditions」")
    }
    forecast.highCelsius?.takeIf(Double::isFinite)?.let {
        val value = BigDecimal.valueOf(it).stripTrailingZeros().toPlainString()
        put(ForecastField.HIGH, if (english) "a high of ${value}°C" else "最高気温は${value}℃")
    }
    forecast.lowCelsius?.takeIf(Double::isFinite)?.let {
        val value = BigDecimal.valueOf(it).stripTrailingZeros().toPlainString()
        put(ForecastField.LOW, if (english) "a low of ${value}°C" else "最低気温は${value}℃")
    }
    (forecast.dailyPrecipitationPercent ?: forecast.maxPrecipitationPercent)?.let {
        val maximum = forecast.dailyPrecipitationPercent == null
        val label = if (english) {
            if (maximum) "maximum chance of precipitation" else "chance of precipitation"
        } else {
            if (maximum) "最大降水確率は" else "降水確率は"
        }
        put(ForecastField.PROBABILITY, if (english) "a $label of $it%" else "$label$it%")
    }
}

private fun requestedFields(prompt: String): List<ForecastField> = buildList {
    add(ForecastField.PLACE)
    add(ForecastField.DATE)
    val high = REQUESTED_HIGH.containsMatchIn(prompt)
    val low = REQUESTED_LOW.containsMatchIn(prompt)
    val temperature = REQUESTED_TEMPERATURE.containsMatchIn(prompt)
    val probability = REQUESTED_PROBABILITY.containsMatchIn(prompt)
    if (REQUESTED_CONDITIONS.containsMatchIn(prompt) || !(temperature || high || low || probability)) {
        add(ForecastField.WEATHER)
    }
    if (high || temperature && !low) add(ForecastField.HIGH)
    if (low || temperature && !high) add(ForecastField.LOW)
    if (probability) add(ForecastField.PROBABILITY)
}

private fun maskExactForecastFacts(reply: String, forecast: LocalWeatherForecast, request: LocalWeatherRequest): String {
    // Identical source wording and already-correct labeled numbers are valid as well as markers.
    var text = reply
    forecast.conditions?.takeIf(String::isNotBlank)?.let { source ->
        val variants = setOf(source, forecastConditionForDisplay(source), source.filterNot(Char::isWhitespace))
        variants.sortedByDescending(String::length).forEach { text = text.replace(it, ForecastField.WEATHER.marker) }
    }
    listOfNotNull(forecast.place, request.place).filter(String::isNotBlank).distinct().sortedByDescending(String::length)
        .forEach { text = text.replace(it, ForecastField.PLACE.marker, ignoreCase = true) }
    text = exactForecastDate(forecast).replace(text, ForecastField.DATE.marker)
    RELATIVE_FORECAST_DATES.getOrNull(request.dayOffset)?.let { text = it.replace(text, ForecastField.DATE.marker) }
    text = TEMPERATURE.replace(text) { match ->
        val high = match.groupValues[1].startsWith("最高")
        val expected = if (high) forecast.highCelsius else forecast.lowCelsius
        val field = if (high) ForecastField.HIGH else ForecastField.LOW
        if (expected == match.groupValues[2].asciiWeatherNumber().toDoubleOrNull()) field.marker else match.value
    }
    return PRECIPITATION.replace(text) { match ->
        val maximum = match.groupValues[1] == "最大降水確率"
        val expected = if (maximum) forecast.maxPrecipitationPercent else forecast.dailyPrecipitationPercent
        if (expected == match.groupValues[2].asciiWeatherNumber().toIntOrNull()) {
            ForecastField.PROBABILITY.marker
        } else {
            match.value
        }
    }
}

private fun forecastFallback(
    facts: Map<ForecastField, String>,
    requested: List<ForecastField>,
    userPrompt: String,
    english: Boolean,
): String {
    val place = facts.getValue(ForecastField.PLACE)
    val date = facts.getValue(ForecastField.DATE)
    val fields = requested.filterNot { it == ForecastField.PLACE || it == ForecastField.DATE }
    val available = fields.filter { it in facts }.ifEmpty {
        facts.keys.filter { it != ForecastField.PLACE && it != ForecastField.DATE }
    }
    val casual = WEATHER_CASUAL_STYLE.containsMatchIn(userPrompt)
    if (english) return "$place on $date: ${available.joinToString(", ") { facts.getValue(it) }}."
    val ending = if (casual) "だよ。" else "です。"
    return buildString {
        append("${place}の${date}は、")
        if (ForecastField.WEATHER in available) {
            append(facts.getValue(ForecastField.WEATHER) + "の予報" + ending)
        }
        val measurements = available.filterNot { it == ForecastField.WEATHER }
        if (measurements.isNotEmpty()) append(measurements.joinToString("、") { facts.getValue(it) } + ending)
    }
}

private fun forecastConditionForDisplay(source: String): String =
    FORECAST_CLAUSE_BOUNDARY.replace(source.trim().replace('　', ' '), "、").replace(FORECAST_JAPANESE_SPACING, "")

private fun exactForecastDate(forecast: LocalWeatherForecast): Regex {
    val day = forecast.date
    val weekday = day.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.JAPAN).first()
    return Regex("""(?<!\p{Nd})(?:${day.year}年)?${day.monthValue}月${day.dayOfMonth}日""" +
        """(?:[（(]$weekday(?:曜日|曜)?[）)])?(?![（(][月火水木金土日])""")
}

private fun englishWeatherPrompt(prompt: String): Boolean = !JAPANESE_TEXT.containsMatchIn(prompt)

private val JAPANESE_TEXT = Regex("[\\p{IsHiragana}\\p{IsKatakana}\\p{IsHan}]")
private val ENGLISH_FORECAST_DATE = DateTimeFormatter.ofPattern("MMMM d, uuuu", Locale.ENGLISH)
private val JAPANESE_FORECAST_DATE = DateTimeFormatter.ofPattern("M月d日", Locale.JAPAN)
private val REQUESTED_HIGH = Regex("""最高|何度まで(?:上[がりる]|上昇)|\b(?:high(?:est)?|max(?:imum)?)\b""", RegexOption.IGNORE_CASE)
private val REQUESTED_LOW = Regex("""最低|\b(?:low(?:est)?|min(?:imum)?)\b""", RegexOption.IGNORE_CASE)
private val REQUESTED_TEMPERATURE = Regex("""気温|何度|\b(?:temperature|temp)s?\b""", RegexOption.IGNORE_CASE)
private val REQUESTED_PROBABILITY = Regex(
    """降水確率|(?:雨|雪)(?:の)?確率|\b(?:chance|probability)\b""", RegexOption.IGNORE_CASE,
)
private val REQUESTED_CONDITIONS = Regex(
    """天気|傘|(?:雨|雪)(?:が|は)?降|\b(?:weather|forecast|umbrella|rain|snow)\b""", RegexOption.IGNORE_CASE,
)
private val WEATHER_CASUAL_STYLE = Regex("友達|タメ口|ため口|だよ|フランク|くだけた")
private val FORECAST_MARKER = Regex("""\[(?:地域|日付|天気|最高気温|最低気温|降水確率)]""")
private val FORECAST_CLAUSE_BOUNDARY = Regex(
    """(?<=[れり雨雪霧])\s+(?=(?:所により|ところにより|明け方|朝|昼|夕方|夜|午前|午後|日中))""",
)
private val FORECAST_JAPANESE_SPACING = Regex("""(?<=[^\p{ASCII}]) +(?=[^\p{ASCII}])""")
private val RELATIVE_FORECAST_DATES = listOf(
    Regex("""今日|本日|\btoday\b""", RegexOption.IGNORE_CASE),
    Regex("""明日|\btomorrow\b""", RegexOption.IGNORE_CASE),
    Regex("""明後日|あさって|\b(?:the )?day after tomorrow\b""", RegexOption.IGNORE_CASE),
)
private val UNANCHORED_FORECAST = Regex(
    """[\p{Nd}%％℃]|晴|くもり|曇|(?:雨|雪)(?!具)|降(?:る|ら|り|っ)|雷|霧|風速|強風|暴風|台風|湿度|警報|注意報|""" +
        """明け方|夕方|午前|午後|朝|昼|夜|時々|一時|一日中|今日|本日|明日|明後日|昨日|あさって|""" +
        """じゃない|ではない|じゃありません|ではありません|ことはない|違う|出典|https?://|""" +
        """\b(?:sunny|clear|cloudy|overcast|showers?|rains?|snow|fog|storms?|windy|morning|noon|afternoon|""" +
        """evening|night|today|tomorrow|yesterday|not|except)\b""", RegexOption.IGNORE_CASE,
)

internal fun correctLocalWeatherReply(reply: String, forecast: LocalWeatherForecast): String {
    val temperatures = TEMPERATURE.replace(reply) { match ->
        val expected = if (match.groupValues[1].startsWith("最高")) forecast.highCelsius else forecast.lowCelsius
        match.replaceWeatherNumber(2, expected)
    }
    val precipitation = PRECIPITATION.replace(temperatures) { match ->
        val labeledMaximum = match.groupValues[1].startsWith("最大")
        val daily = forecast.dailyPrecipitationPercent
        val maximum = forecast.maxPrecipitationPercent
        val expected = if (labeledMaximum) maximum else daily ?: maximum
        val corrected = match.replaceWeatherNumber(2, expected?.toDouble())
        if (!labeledMaximum && daily == null && maximum != null) "最大$corrected" else corrected
    }
    val weekday = forecast.date.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.JAPAN).first()
    val dates = DATE_WEEKDAY.replace(precipitation) { match ->
        val year = match.groupValues[1].asciiWeatherNumber().toIntOrNull()
        val month = match.groupValues[2].asciiWeatherNumber().toIntOrNull()
        val day = match.groupValues[3].asciiWeatherNumber().toIntOrNull()
        if ((year == null || year == forecast.date.year) && month == forecast.date.monthValue && day == forecast.date.dayOfMonth) {
            match.replaceWeatherGroup(4, weekday.toString())
        } else {
            match.value
        }
    }
    val conditions = forecast.conditions?.takeIf { it.length in 1..40 && it.none { char -> char in "\r\n:：" } }
        ?: return dates
    val weatherText = if (WEATHER_TIME_WORD.containsMatchIn(conditions)) dates else UNSOURCED_DAY_PART.replace(dates, "\$1")
    val quoted = QUOTED_CONDITIONS.replace(weatherText) { it.replaceWeatherConditions(conditions) }
    val corrected = PLAIN_CONDITIONS.replace(quoted) { match ->
        match.replaceWeatherConditions(conditions.replace(" ", ""))
    }
    return DUPLICATE_FORECAST_CONDITION.replace(corrected) { it.removeRepeatedForecastCondition(conditions) }
}

private fun MatchResult.removeRepeatedForecastCondition(expected: String): String {
    val verified = expected.weatherDescriptionKey()
    val mainCondition = checkNotNull(groups["condition"]).value
    val repeated = checkNotNull(groups["repeat"]).value.weatherDescriptionKey()
    val repeatsTiming = verified.endsWith(repeated) && TIMED_WEATHER_CONDITION.containsMatchIn(repeated)
    if (mainCondition.weatherDescriptionKey() != verified || (repeated != verified && !repeatsTiming)) return value

    val prefix = checkNotNull(groups["prefix"]).value
    val quoteEnd = checkNotNull(groups["quoteEnd"]).value
    val suffix = checkNotNull(groups["suffix"]).value
    val redundantForecastWord = prefix.startsWith("天気予報") && suffix == "の予報"
    return prefix + mainCondition.filterNot(Char::isWhitespace) + quoteEnd + if (redundantForecastWord) "" else suffix
}

private fun MatchResult.replaceWeatherConditions(expected: String): String {
    val original = groupValues[1]
    if (!WEATHER_CONDITION_WORD.containsMatchIn(original) || original.weatherDescriptionKey() == expected.weatherDescriptionKey()) {
        return value
    }
    return replaceWeatherGroup(1, expected)
}

private fun String.weatherDescriptionKey(): String = filterNot(Char::isWhitespace)
    .replace("曇り", "くもり")
    .replace("くもりで", "くもり")
    .replace("一時的に", "一時")
    .replace("ときどき", "時々")

private fun MatchResult.replaceWeatherNumber(index: Int, expected: Double?): String {
    val original = groupValues[index]
    if (expected == null || !expected.isFinite() || original.asciiWeatherNumber().toDoubleOrNull() == expected) return value
    val corrected = BigDecimal.valueOf(expected).stripTrailingZeros().toPlainString()
    val styled = if (original.any { it in '０'..'９' }) {
        corrected.map { if (it in '0'..'9' || it == '.' || it == '-') it + 0xfee0 else it }.joinToString("")
    } else {
        corrected
    }
    return replaceWeatherGroup(index, styled)
}

private fun MatchResult.replaceWeatherGroup(index: Int, replacement: String): String {
    val range = requireNotNull(groups[index]).range
    return value.replaceRange(range.first - this.range.first, range.last - this.range.first + 1, replacement)
}

private fun String.asciiWeatherNumber(): String = map { char ->
    when (char) {
        in '０'..'９', '．', '＋', '－' -> char - 0xfee0
        '−' -> '-'
        else -> char
    }
}.joinToString("")

private const val WEATHER_NUMBER = "[+＋−－-]?[0-9０-９]+(?:[.．][0-9０-９]+)?"
private const val FIELD_SEPARATOR = "[ \\t　]*(?:は|が|:|：)?[ \\t　]*"
private const val NOT_RANGE = "(?![ \\t　]*(?:から|[〜～－-])[ \\t　]*[0-9０-９])"

private val TEMPERATURE = Regex(
    """(最高(?:気温)?|最低(?:気温)?)$FIELD_SEPARATOR($WEATHER_NUMBER)[ \t　]*(?:℃|°[CcＣｃ]|度)$NOT_RANGE""",
)
private val PRECIPITATION = Regex(
    """(最大降水確率|降水確率)$FIELD_SEPARATOR($WEATHER_NUMBER)[ \t　]*(?:[%％]|パーセント)$NOT_RANGE""",
)
private val DATE_WEEKDAY = Regex(
    """(?:(\d{4}|[０-９]{4})年)?([0-9０-９]{1,2})月([0-9０-９]{1,2})日[ \t　]*[（(][ \t　]*([月火水木金土日])(?:曜日|曜)?[ \t　]*[）)]""",
)
private const val WEATHER_CONDITION = "晴|くもり|曇|雨|雪|雷|霧|みぞれ"
private const val WEATHER_PLACE = "[\\p{sc=Han}\\p{sc=Hiragana}\\p{sc=Katakana}ー]{1,24}"
private const val WEATHER_DAY_SUBJECT = "(?:明後日|明日|今日)(?:(?:の|[ \\t　、,]+)$WEATHER_PLACE)?(?:では|は)"
private const val WEATHER_SUBJECT = "(?:天気予報|天気)[ \\t　]*(?:は|:|：)"
private const val WEATHER_TIME = "(?:午前中?|午後|朝|昼|日中|夕方|夜|深夜|明け方|一日中|終日)"
private const val WEATHER_TIME_PREFIX = "(?:$WEATHER_TIME(?:に|は|から|ごろ)?[ \\t　]*)?"
private val WEATHER_TIME_WORD = Regex(WEATHER_TIME)
private val UNSOURCED_DAY_PART = Regex(
    """(明後日|明日|今日)の$WEATHER_TIME(?=(?:の天気|[ \t　]*は[ \t　、]*(?:[「『]|$WEATHER_CONDITION)))""",
)
private val QUOTED_CONDITIONS = Regex(
    """(?:$WEATHER_SUBJECT|$WEATHER_DAY_SUBJECT)[ \t　、]*[「『]([^」』\r\n]{1,40})[」』]""",
)
private val PLAIN_CONDITIONS = Regex(
    """(?:$WEATHER_SUBJECT[ \t　、]*|$WEATHER_DAY_SUBJECT[ \t　、]*(?=$WEATHER_TIME_PREFIX(?:一時的[なに]|一時|時々)?(?:$WEATHER_CONDITION)))""" +
        """([^「『」』、。！？\r\n]{1,55}?)""" +
        """(?=[ \t　]*(?:が予想|が見込|の見込み|となる|になる|です|でしょう|で[、。]|[。！？]))""",
)
private val WEATHER_CONDITION_WORD = Regex(WEATHER_CONDITION)
private val TIMED_WEATHER_CONDITION = Regex("""^(?:一時|時々|のち|ところにより).*(?:晴れ?|くもり|曇り?|雨|雪|雷|霧|みぞれ)$""")
private val DUPLICATE_FORECAST_CONDITION = Regex(
    """(?<prefix>(?:$WEATHER_SUBJECT|$WEATHER_DAY_SUBJECT)[ \t　、]*[「『])(?<condition>[^」』\r\n]{1,40})(?<quoteEnd>[」』])""" +
        """[ \t　]*で[ \t　、]*[「『](?<repeat>[^」』\r\n]{1,40})[」』](?<suffix>の予報|の見込み)(?=です|でしょう|となっています)""",
)
