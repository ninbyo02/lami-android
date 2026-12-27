package io.github.ninbyo02.lami.ui.screens.home

import java.text.Normalizer
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

internal data class LocalWeatherRequest(
    val place: String?,
    val dayOffset: Int,
    val targetDate: LocalDate? = null,
    val previousForecast: LocalWeatherTurnMemory? = null,
    val publicationOnly: Boolean = false,
)

internal data class LocalWeatherTurnMemory(
    val place: String?,
    val date: LocalDate,
    val timeZone: ZoneId,
    val awaitingPlace: Boolean = false,
    val publicationTimes: List<OffsetDateTime> = emptyList(),
    val checkedAt: Instant? = null,
)

/** Only call with context produced by the immediately preceding weather tool turn. */
internal fun localWeatherFollowupRequest(
    prompt: String,
    memory: LocalWeatherTurnMemory,
    now: Instant,
): LocalWeatherRequest? {
    val previousPlace = memory.place
    if (previousPlace != null && !memory.awaitingPlace) {
        val question = prompt.trim()
        val publicationOnly = WEATHER_PUBLICATION_FOLLOWUP.matches(question)
        if (publicationOnly || WEATHER_REFRESH_FOLLOWUP.matches(question)) {
            return memory.onSameDate(previousPlace, now).copy(
                previousForecast = memory,
                publicationOnly = publicationOnly,
            )
        }
    }
    val text = forecastLookupText(prompt) ?: return null

    val lead = WEATHER_FOLLOWUP_LEAD.find(text)
    val body = text.substring(lead?.range?.last?.plus(1) ?: 0).trim()
    val correction = withoutWeatherFollowupFiller(body)
    if (memory.awaitingPlace) {
        val place = forecastPlaceReply(PLACE_REPLY_ASIDE.replace(correction, "")) ?: return null
        return memory.onSameDate(place, now)
    }
    if (previousPlace == null) return null
    if (UNSUPPORTED_ENGLISH_DAY_ONLY.matches(body)) {
        return LocalWeatherRequest(previousPlace, forecastDayOffset(body))
    }
    val revisedDate = forecastDateRevisionText(correction)
    memory.withChangedDay(revisedDate, previousPlace, now)?.let { return it }
    if (WEATHER_FOLLOWUP_DETAILS.matches(body)) return memory.onSameDate(previousPlace, now)

    correctedWeatherPlace(correction)?.let { return memory.onSameDate(it, now) }
    WEATHER_FOLLOWUP_PLACE_CHANGE.matchEntire(body)?.let { match ->
        val day = match.groups["day"]?.value
        val place = forecastPlaceReply(match.groups["place"]?.value.orEmpty()) ?: return null
        return if (day == null) memory.onSameDate(place, now) else
            LocalWeatherRequest(place, forecastDayOffset(day))
    }
    ENGLISH_FOLLOWUP_PLACE_CHANGE.matchEntire(body)?.let { match ->
        val place = forecastPlaceReply("in ${match.groupValues[1]}") ?: return null
        return memory.onSameDate(place, now)
    }
    if (lead == null) return null
    val comparedPlace = WEATHER_FOLLOWUP_PLACE_QUESTION.replace(body, "")
    if (PLACE_REPLY_PREFIX.containsMatchIn(comparedPlace) ||
        ENGLISH_WEATHER_COMPARISON.containsMatchIn(lead.value) ||
        comparedPlace.any { it.code > 0x7f && !it.isWhitespace() }
    ) {
        forecastPlaceReply(comparedPlace, requireProperCase = true)?.let { return memory.onSameDate(it, now) }
    }
    if (!looksLikeWeatherQuestion(body)) return null
    val explicit = weatherToolArguments(body) ?: return null
    val explicitDay = JAPANESE_DAY.containsMatchIn(body) || ENGLISH_DAY.containsMatchIn(body) ||
        UNSUPPORTED_DATE.containsMatchIn(body)
    return when {
        explicitDay && explicit.place == null -> explicit.copy(place = previousPlace)
        !explicitDay -> memory.onSameDate(explicit.place ?: previousPlace, now)
        else -> null
    }
}

private fun forecastDateRevisionText(text: String): String {
    val request = WEATHER_FOLLOWUP_LEAD.replaceFirst(text, "")
    SAME_FORECAST_PLACE_PREFIX.find(request)?.let { note ->
        return JAPANESE_SAME_PLACE_WEATHER_REQUEST.replace(request.drop(note.value.length), "")
    }
    val withoutPlaceNote = SAME_FORECAST_PLACE_NOTE.replace(request, "")
    val lastSentence = lastWeatherSentence(withoutPlaceNote)?.second
    val dateRequest = lastSentence?.takeIf { DATE_REVISION_REQUEST.containsMatchIn(it) } ?: withoutPlaceNote
    return SAME_FORECAST_PLACE_INLINE.replace(dateRequest, "")
}

private fun lastWeatherSentence(text: String): Pair<String, String>? {
    val boundary = text.trimEnd { it.isWhitespace() || it in "。.!！？?" }.indexOfLast { it in "。.!！？?" }
    if (boundary < 0) return null
    return text.substring(0, boundary).trim() to text.substring(boundary + 1).trim()
}

private fun withoutWeatherFollowupFiller(text: String): String {
    val body = WEATHER_FOLLOWUP_FILLER.replaceFirst(text, "").trim()
    val lead = WEATHER_FOLLOWUP_LEAD.find(body)?.takeUnless { ENGLISH_WEATHER_COMPARISON.containsMatchIn(it.value) }
    return body.drop(lead?.value?.length ?: 0).trim()
}

private fun correctedWeatherPlace(text: String): String? {
    val precedingDayNote = SAME_FORECAST_DAY_PREFIX.find(text)
    val afterPrefix = text.drop(precedingDayNote?.value?.length ?: 0)
    val followingDayNote = SAME_FORECAST_DAY_NOTE.find(afterPrefix) ?: SAME_FORECAST_DAY_INLINE.find(afterPrefix)
    val correction = afterPrefix.substring(0, followingDayNote?.range?.first ?: afterPrefix.length).trim()
    val keepsDay = precedingDayNote != null || followingDayNote != null
    JAPANESE_PLACE_CORRECTION.matchEntire(correction)?.let { match ->
        return forecastPlaceReply(match.groupValues[1], requireProperCase = true)
    }
    ENGLISH_PLACE_CORRECTION.matchEntire(correction)?.let { match ->
        if (!keepsDay && match.groups["geographic"] == null) return null
        return forecastPlaceReply(match.groups["place"]?.value.orEmpty(), requireProperCase = true)
    }
    if (keepsDay) {
        JAPANESE_SAME_DAY_PLACE.matchEntire(correction)?.let { match ->
            return forecastPlaceReply(match.groupValues[1], requireProperCase = true)
        }
        ENGLISH_SAME_DAY_PLACE.matchEntire(correction)?.let { match ->
            val place = match.groups["place"]?.value ?: return null
            if (match.groups["geographic"] == null && ' ' in place) return null
            return forecastPlaceReply(place, requireProperCase = true)
        }
    }
    val (plan, request) = lastWeatherSentence(text) ?: return null
    if (!ENGLISH_SAME_DAY_THERE.matches(request)) return null
    val destination = ENGLISH_CHANGED_DESTINATION.find(plan)?.groupValues?.get(1) ?: return null
    return forecastPlaceReply(destination, requireProperCase = true)
}

private fun LocalWeatherTurnMemory.withChangedDay(text: String, place: String, now: Instant): LocalWeatherRequest? {
    val shift = JAPANESE_DATE_SHIFT.matchEntire(text)?.groups?.get("direction")?.value
        ?: ENGLISH_DATE_SHIFT.matchEntire(text)?.groups?.get("direction")?.value
    if (shift != null) {
        val days = if (shift == "前" || shift.equals("earlier", ignoreCase = true)) -1L else 1L
        return copy(date = date.plusDays(days)).onSameDate(place, now)
    }
    val day = JAPANESE_FOLLOWUP_DATE.matchEntire(text)?.groups?.get("day")?.value
        ?: ENGLISH_FOLLOWUP_DATE.matchEntire(text)?.let { revision ->
            (revision.groups["clarified"] ?: revision.groups["day"] ?: revision.groups["relative"])?.value
        }
        ?: return null
    return when {
        FOLLOWUP_NEXT_DAY.matches(day) -> copy(date = date.plusDays(1)).onSameDate(place, now)
        FOLLOWUP_PREVIOUS_DAY.matches(day) -> copy(date = date.minusDays(1)).onSameDate(place, now)
        else -> LocalWeatherRequest(place, forecastDayOffset(day))
    }
}

private fun LocalWeatherTurnMemory.onSameDate(place: String, now: Instant): LocalWeatherRequest {
    val today = now.atZone(timeZone).toLocalDate()
    val offset = ChronoUnit.DAYS.between(today, date)
    return LocalWeatherRequest(place, if (offset in 0..2) offset.toInt() else -1, targetDate = date)
}

internal fun localWeatherRequest(
    prompt: String,
    previousUserPrompt: String? = null,
    previousAssistantReply: String? = null,
): LocalWeatherRequest? {
    val text = forecastLookupText(prompt) ?: return null

    parseWeatherQuestion(text)?.let { return it }
    if (JAPANESE_DAY.containsMatchIn(text) && FORECAST_ADVICE_QUESTION.containsMatchIn(text)) {
        return weatherToolArguments(text)
    }

    return pendingLocalWeatherLocationRequest(prompt, previousUserPrompt, previousAssistantReply)
}

internal fun localWeatherRequestAfterLaya(
    prompt: String,
    previousUserPrompt: String? = null,
    previousAssistantReply: String? = null,
): LocalWeatherRequest? =
    pendingLocalWeatherLocationRequest(prompt, previousUserPrompt, previousAssistantReply)
        ?: weatherToolArguments(prompt)

internal fun pendingLocalWeatherLocationRequest(
    prompt: String,
    previousUserPrompt: String?,
    previousAssistantReply: String?,
): LocalWeatherRequest? {
    if (previousAssistantReply?.startsWith("${LocalWeatherFailureKind.LOCATION_REQUIRED.statusText}\n") != true ||
        !ASKS_FOR_PLACE.containsMatchIn(previousAssistantReply)
    ) return null
    val text = forecastLookupText(prompt) ?: return null
    val prior = previousUserPrompt?.let(::weatherToolArguments) ?: return null
    if (prior.place != null || prior.dayOffset !in 0..2) return null
    val place = forecastPlaceReply(PLACE_REPLY_ASIDE.replace(withoutWeatherFollowupFiller(text), "")) ?: return null
    return prior.copy(place = place)
}

private fun weatherToolArguments(prompt: String): LocalWeatherRequest? {
    val text = forecastLookupText(prompt) ?: return null
    parseWeatherQuestion(text)?.let { return it }
    if (!WEATHER_PLANNING_CUE.containsMatchIn(text) || !looksLikeWeatherQuestion(text)) return null
    val place = forecastPlace(text) ?: forecastPlanningPlace(text)
    return LocalWeatherRequest(place = place, dayOffset = forecastDayOffset(text))
}

private fun forecastPlanningPlace(text: String): String? {
    val withoutDay = JAPANESE_DAY.replace(text, " ")
    return JAPANESE_ADVICE_PLACE.findAll(withoutDay)
        .firstNotNullOfOrNull { plausiblePlanningPlace(it.groupValues[1]) }
        ?: JAPANESE_FORECAST_DESTINATION.findAll(withoutDay)
            .firstNotNullOfOrNull { plausiblePlanningPlace(it.groupValues[1].substringAfterLast("から")) }
}

private fun plausiblePlanningPlace(candidate: String): String? =
    plausiblePlace(JAPANESE_PLANNING_TIME_LEAD.replaceFirst(candidate, ""))

private fun forecastLookupText(prompt: String): String? {
    val fullText = prompt.trim()
    if (fullText.length !in 1..MAX_WEATHER_PROMPT_LENGTH || fullText.first() in QUOTE_OPENERS ||
        NO_LOOKUP_REQUEST.containsMatchIn(fullText) || NON_FORECAST_ACTION.containsMatchIn(fullText)
    ) return null
    val questionWithoutFiller = withoutWeatherFollowupFiller(fullText)
    if (PREVIOUS_FORECAST_EXCERPT.containsMatchIn(questionWithoutFiller) ||
        FORECAST_METADATA_FRAGMENT.matches(questionWithoutFiller)
    ) return null

    val text = JAPANESE_FORECAST_THEN_DETAILS.matchEntire(fullText)?.groupValues?.get(1)
        ?: ENGLISH_FORECAST_THEN_DETAILS.matchEntire(fullText)?.groupValues?.get(1)
        ?: weatherQuestionWithDetails(fullText)
        ?: FORECAST_AFTER_METADATA.matchEntire(fullText)
            ?.takeIf { FORECAST_METADATA_QUESTION.containsMatchIn(it.groupValues[1]) }
            ?.groupValues?.get(2)
        ?: fullText
    if (NON_LOOKUP.containsMatchIn(text) || FORECAST_TEXT_EDIT.containsMatchIn(text) || FORECAST_VALUE_MEANING.containsMatchIn(text) ||
        FORECAST_METADATA_QUESTION.containsMatchIn(text)
    ) return null
    return text
}

private fun weatherQuestionWithDetails(text: String): String? {
    val (question, details) = WEATHER_QUESTION_AND_DETAILS.matchEntire(text)?.destructured ?: return null
    if (question.endsWith('。') && !JAPANESE_SPOKEN_QUESTION_END.containsMatchIn(question)) return null
    if (!WEATHER_WORD.containsMatchIn(question) && !WEATHER_PLANNING_CUE.containsMatchIn(question)) return null
    return question.takeIf {
        FORECAST_METADATA_QUESTION.containsMatchIn(details) || WEATHER_QUESTION_DETAILS.containsMatchIn(details)
    }
}

private fun forecastPlaceReply(text: String, requireProperCase: Boolean = false): String? {
    val candidate = text.trim().replace(PLACE_REPLY_POLITE_SENTENCE, "").replace(PLACE_REPLY_END, "").trim()
    val locationPrefix = PLACE_REPLY_PREFIX.find(candidate)
    val label = candidate.drop(locationPrefix?.value?.length ?: 0)
    val place = Normalizer.normalize(label, Normalizer.Form.NFC)
    if (NON_PLACE_REPLY.containsMatchIn(place) || FORECAST_METADATA_FRAGMENT.matches(place) ||
        JAPANESE_FOLLOWUP_DATE.matches(place) || ENGLISH_FOLLOWUP_DATE.matches(place) ||
        ENGLISH_DAY.matches(place) || UNSUPPORTED_ENGLISH_DAY_ONLY.matches(place)
    ) return null
    if (requireProperCase && ENGLISH_PLACE.matches(place) && locationPrefix == null && !place.first().isUpperCase()) return null
    return plausiblePlace(place)
}

private fun parseWeatherQuestion(text: String): LocalWeatherRequest? {
    val simpleWeather = SIMPLE_WEATHER.matches(text)
    val datedWeatherAdvice = ENGLISH_DAY.containsMatchIn(text) &&
        (ENGLISH_WEATHER_ADVICE_QUESTION.containsMatchIn(text) || ENGLISH_TEMPERATURE_QUESTION.containsMatchIn(text))
    val datedForecastRetrieval = JAPANESE_DATED_FORECAST_TOPIC.containsMatchIn(text) ||
        (JAPANESE_DAY.containsMatchIn(text) && JAPANESE_FORECAST_COMMAND.containsMatchIn(text))
    val refreshesWeatherOutlook = ENGLISH_WEATHER_OUTLOOK_REQUEST.containsMatchIn(text) &&
        ENGLISH_REPORTED_WEATHER_CONDITION.containsMatchIn(text)
    val hasForecastSubject = WEATHER_WORD.containsMatchIn(text) || JAPANESE_FORECAST_REFRESH.containsMatchIn(text) ||
        datedWeatherAdvice || datedForecastRetrieval || refreshesWeatherOutlook
    if (!simpleWeather && (!hasForecastSubject || !looksLikeWeatherQuestion(text))) return null

    val dayOffset = forecastDayOffset(text)
    val place = forecastPlace(text) ?: forecastPlanningPlace(text)
    return LocalWeatherRequest(place, dayOffset)
}

private fun looksLikeWeatherQuestion(text: String): Boolean =
    WEATHER_QUESTION.containsMatchIn(text) || WEATHER_SUBJECT.containsMatchIn(text) ||
        WEATHER_SEARCH_COMMAND.containsMatchIn(text) || ENGLISH_FORECAST_COMMAND.containsMatchIn(text)

private fun forecastDayOffset(text: String): Int {
    if (UNSUPPORTED_DATE.containsMatchIn(text)) return -1
    val dayAfter = DAY_AFTER_TOMORROW.containsMatchIn(text)
    val tomorrow = TOMORROW.containsMatchIn(DAY_AFTER_TOMORROW.replace(text, " "))
    if ((dayAfter && tomorrow) || ((dayAfter || tomorrow) && TODAY.containsMatchIn(text))) return -1
    return when {
        dayAfter -> 2
        tomorrow -> 1
        else -> 0
    }
}

private fun forecastPlace(text: String): String? {
    val query = JAPANESE_PREVIOUS_FORECAST_LEAD.replaceFirst(WEATHER_FOLLOWUP_LEAD.replaceFirst(text, ""), "")
    val withoutStyle = ENGLISH_RESPONSE_STYLE.replace(query, "")
    val withoutEnglishDay = ENGLISH_PLACE_DATE_MODIFIER.replace(withoutStyle, " ").replace(ENGLISH_PLACE_POLITENESS, "")
    val withoutDay = JAPANESE_DAY.replace(withoutEnglishDay, " ")
    val japanese = JAPANESE_PLACE_BEFORE_WEATHER.findAll(withoutDay)
        .firstNotNullOfOrNull { plausiblePlace(it.groupValues[1]) }
    if (japanese != null) return japanese
    val datedPlace = JAPANESE_PLACE_BESIDE_DAY.findAll(query).firstNotNullOfOrNull { match ->
        plausiblePlace(match.groups[1]?.value ?: match.groupValues[2])
    }
    if (datedPlace != null) return datedPlace
    JAPANESE_DATED_EVENT_PLACE.findAll(query).map { it.groupValues[1] }
        .firstOrNull { !NON_PLACE_JAPANESE.containsMatchIn(it) && !GENERAL_EVENT_LOCATION.matches(it) }
        ?.let { return it }
    englishForecastPlace(withoutDay)?.let { return it }
    val (datedContext, question) = ENGLISH_DATED_FORECAST_CONTEXT.matchEntire(query)?.destructured ?: return null
    if (!looksLikeWeatherQuestion(question)) return null
    val contextWithoutQualifier = ENGLISH_DATED_CONTEXT_QUALIFIER.split(datedContext, limit = 2).first()
    val contextWithoutDay = ENGLISH_PLACE_DATE_MODIFIER.replace(contextWithoutQualifier, " ")
    return englishForecastPlace(contextWithoutDay)
        ?: ENGLISH_TRAVEL_PLACE.find(contextWithoutDay)?.groupValues?.get(1)
            ?.takeIf { it.first().isUpperCase() }?.let(::plausiblePlace)
}

private fun englishForecastPlace(text: String): String? =
    ENGLISH_PLACE_AFTER_WEATHER.find(text)?.groupValues?.get(1)?.let(::plausiblePlace)
        ?: ENGLISH_REPORTED_PROBABILITY_PLACE.find(text)?.groupValues?.get(1)?.let(::plausiblePlace)

private fun plausiblePlace(candidate: String): String? {
    val text = candidate.trim().trimEnd('.')
    if (text in COMMON_JAPANESE_PLACES ||
        (JAPANESE_LOCALITY.matches(text) && !NON_PLACE_JAPANESE.containsMatchIn(text))
    ) return text
    if (text.length > 36 || !ENGLISH_PLACE.matches(text) || NON_PLACE_WORD.containsMatchIn(text) ||
        ENGLISH_RESPONSE_LANGUAGE.matches(text) || ENGLISH_RESPONSE_TEMPERATURE_UNIT.matches(text)
    ) return null
    return text.replace(Regex(" +"), " ")
}

private const val MAX_WEATHER_PROMPT_LENGTH = 180
private const val JAPANESE_WEATHER = "(?:天気(?:予報)?|降水(?:確率)?|(?:最高|最低)?気温|雨量|雨|雪)"
private const val ENGLISH_WEATHER = "(?:weather|forecast|temperature|rain|snow|precipitation)"
private const val JAPANESE_LABEL = "[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}々ヶヵー・]{1,24}"
private const val LATIN_PLACE_WORD = """\p{IsLatin}[\p{IsLatin}\p{M}'’.-]*"""
private const val ENGLISH_LABEL = "$LATIN_PLACE_WORD(?: +$LATIN_PLACE_WORD){0,3}"
private const val ENGLISH_FORECAST_DAY = "(?:(?:the )?day after tomorrow|today|tomorrow|now|tonight)"
private val QUOTE_OPENERS = setOf('「', '『', '“', '‘', '"', '\'', '`')

private val WEATHER_WORD = Regex(
    """(?:天気|降水|気温|雨量|風速|風向(?:き)?|風(?:が|は)?(?:強|弱|吹く|吹きそう)|""" +
        """(?:雨|雪)(?:(?:が|は)?(?:降|ありそう|ですか|かな|(?=[?？]))|になりそう|の(?:確率|可能性)))|\b$ENGLISH_WEATHER\b""",
    RegexOption.IGNORE_CASE,
)
private val WEATHER_QUESTION = Regex(
    """[?？]|(?:教え|知りたい|調べ|聞かせ|見(?:て|せて)|答えて|表にして|確認|お願い|降る|降ります|降りそう|ありそう(?:かな|ですか)|どうなりそう|になりそう|何度|""" +
        """(?:傘|上着|雨具)(?:は|が|って)?(?:いる|いります|要る|必要)|(?:大丈夫|よさ|でき)そう|(?:寒|暑)いかな)|""" +
        """(?:^|[,.!][ \t]*)(?:(?:can|could|would) you\s+)?(?:please\s+)?""" +
        """\b(?:what|how|will|show|tell|check|look up|pull up|see (?:what|whether|if)|let me know|do i|should i|is it)\b""",
    RegexOption.IGNORE_CASE,
)
private val WEATHER_SEARCH_COMMAND = Regex(
    """(?:天気(?:予報)?|降水確率|(?:最高|最低)?気温)(?:を|は)?[、\s]*(?:(?:インターネット|ネット|ウェブ)(?:検索)?で)?検索して""",
)
private val ENGLISH_FORECAST_COMMAND = Regex(
    """^(?:(?:can|could|would) you\s+)?(?:please\s+)?(?:get|find|fetch|retrieve)\s+(?:me\s+)?""" +
        """(?:(?:the|latest|current|today['’]s|tomorrow['’]s|tonight['’]s)\s+){0,3}""" +
        """(?:weather|forecast|(?:high|low) temperature|chance of (?:rain|snow|precipitation))\b""",
    RegexOption.IGNORE_CASE,
)
private val JAPANESE_FORECAST_COMMAND = Regex(
    """(?<!地震の)(?<!津波の)(?<!地震)(?<!津波)予報(?:を|も)(?:調べ|確認|見(?:て|たい|せ)|教え|聞かせ|取得)""",
)
private val JAPANESE_DATED_FORECAST_TOPIC = Regex(
    """${JAPANESE_FOLLOWUP_DAY}の予報(?:は|って)?(?:どう(?:ですか|かな)?)?[。！？!?]*$""",
)
private val ENGLISH_TEMPERATURE_QUESTION = Regex(
    """\bhow\s+(?:warm|hot|cold|cool)\s+(?:will|is|does)\b""",
    RegexOption.IGNORE_CASE,
)
private val ENGLISH_WEATHER_OUTLOOK_REQUEST = Regex(
    """\b(?:get|check|look up|pull up|find|fetch|show)\s+(?:me\s+)?(?:the\s+)?""" +
        """(?:latest|updated|current|fresh)\s+(?:weather\s+)?outlook\b""",
    RegexOption.IGNORE_CASE,
)
private val ENGLISH_REPORTED_WEATHER_CONDITION = Regex(
    """\b(?:said|says?|looks?|looked|stays?|remains?)\s+(?:mostly\s+)?(?:dry|wet|sunny|cloudy|windy|rainy|snowy)\b""",
    RegexOption.IGNORE_CASE,
)
private val JAPANESE_FORECAST_REFRESH = Regex(
    """(?:さっき|先ほど|先程|前回)の(?:天気)?予報[^。！？!?]{0,45}(?:今も同じ|変わった|変わりました)|""" +
        """(?:最新の|新しい)(?:天気)?予報を(?:調べ直|取り直|もう一度確認)|""" +
        """(?:天気)?予報(?:が|は|[、,])\s*(?:変わった|変わってい(?:る|ない)|変わってた)か[^。！？!?]{0,12}(?:調べ|確認)""",
)
private val WEATHER_SUBJECT = Regex(
    """(?:$JAPANESE_WEATHER|(?<!地震の)予報)(?:は|を)?[。！!]*$|""" +
        """^$ENGLISH_WEATHER(?:\s+(?:forecast|outlook))?(?:\s+$ENGLISH_FORECAST_DAY)?""" +
        """(?:\s+(?:in|at|for|near)\s+$ENGLISH_LABEL)?(?:\s+$ENGLISH_FORECAST_DAY)?(?:,?\s+please)?[.!]*$""",
    RegexOption.IGNORE_CASE,
)
private val SIMPLE_WEATHER = Regex("(?:$JAPANESE_WEATHER(?:は|を)?|$ENGLISH_WEATHER)", RegexOption.IGNORE_CASE)
private val NO_LOOKUP_REQUEST = Regex(
    """(?:調べ|検索し|取得し|確認し)(?:なくて(?:いい|よい|大丈夫|構わない)|ないで)|(?:調べ|検索せ|取得せ)ずに|""" +
        """(?:天気)?予報(?:を|は)出さなくて(?:いい|よい|大丈夫|構わない)|""" +
        """(?:今の|今回の|実際の|具体的な)(?:天気)?予報は(?:大丈夫|不要|いりません|要らない)[。！？!? ]*\s*$|""" +
        """(?:天気)?予報(?:は|を)(?:自分で|こちらで)(?:見ます|確認します|調べます)|""" +
        """\b(?:do not|don['’]t|no need to|without)(?:\s+actually)?\s+(?:look(?:ing)? (?:it|that) up|""" +
        """look(?:ing)? up\b|(?:check(?:ing)?|search(?:ing)?) (?:online|the web|the internet)|""" +
        """(?:fetch(?:ing)?|check(?:ing)?) (?:it|that|the (?:weather )?forecast))\b|""" +
        """\b(?:i|we)(?:['’]ll| will)\s+(?:do (?:the )?actual checking|""" +
        """(?:check|look (?:(?:it|that) )?up)(?:\s+[^.!?]{0,42}\b(?:weather|forecast)\b[^.!?]{0,42})?\s+(?:myself|ourselves))\b""",
    RegexOption.IGNORE_CASE,
)
private const val ENGLISH_PRONUNCIATION_QUESTION =
    """(?:how (?:(?:do|can|should|would) (?:you|i)|to) pronounce|(?:can|could|would) you (?:please )?pronounce|""" +
        """what(?:['’]s| is) (?:the )?pronunciation of)"""
private const val ENGLISH_QUOTED_TEXT = """[‘“'\"][^’”'\"]{1,75}[’”'\"]"""
private val NON_LOOKUP = Regex(
    """(?:翻訳|英訳|和訳|言い換え|例文|小説|物語|脚本|架空|創作|俳句|作文|想像|描写|用例|意味|とは|測り方|計算式|使い方|実装|題名|文法|校正|""" +
        """読み方|仕組み|測りかた|干し方|選び方|の代わりに|なぜ|例年|平年)""" +
        """|\b(?:translat(?:e|ed|ing|ion)|paraphrase|rephrase|rewrite|reword(?:ed|ing)?|proofread(?:s|ing)?|fiction(?:al)?|novel|example|""" +
        """(?:sample|hypothetical) (?:scenario|forecast)|define|implement|code|body|oven|thermometer|why)\b""" +
        """|(?:ラジオドラマ|台詞|セリフ).{0,20}(?:作って|書いて|考えて)|\b(?:write|compose|draft|create)\b.{0,24}""" +
        """\b(?:haiku|poem|story|song|radio drama|script|scene)\b""" +
        """|\b$ENGLISH_PRONUNCIATION_QUESTION\b""" +
        """|\bwhat (?:does|do) [^.!?]{1,90}\bmean\b|\b(?:difference between|meaning of)\b""" +
        """|[「『][^」』]{1,20}[」』]と[「『][^」』]{1,20}[」』][^。！？!?]{0,15}(?:違い|何が違|どう違)""",
    RegexOption.IGNORE_CASE,
)
private const val ENGLISH_PERCENTAGE = """\d+(?:\.\d+)?\s*(?:%|percent\b)"""
private const val ENGLISH_VALUE_INTERPRETATION = "(?:means?|measures?|represents?|indicates?|refers? to)"
private const val ENGLISH_TEMPERATURE_UNIT = """(?:(?:degrees?\s+)?(?:Celsius|Fahrenheit|centigrade)|°\s*[CF])"""
private const val ENGLISH_TEMPERATURE_OUTPUT_REQUEST =
    """(?:(?:(?:can|could|would) you\s+)?(?:give(?: me)?|include|show(?: me)?|report|list|express)\s+""" +
        """(?:(?:the|both|high|low|expected|forecast)\s+){0,3}temperatures?|""" +
        """i(?:(?:['’]d| would) (?:like|prefer)| (?:want|prefer))\s+(?:the\s+)?(?:answer|reply|response|temperatures?))""" +
        """\s+in\s+$ENGLISH_TEMPERATURE_UNIT"""
private const val JAPANESE_TEMPERATURE_VALUE = """[+\-−－]?[0-9０-９]+(?:[.．][0-9０-９]+)?\s*(?:度|℃|℉|°\s*[CF])"""
private const val ENGLISH_TEMPERATURE_VALUE = """[+\-−]?\d+(?:\.\d+)?\s*(?:°\s*[CF]|degrees?(?:\s+(?:Celsius|Fahrenheit))?)"""
private val FORECAST_VALUE_MEANING = Regex(
    """降水確率(?:が|は)?\s*[0-9０-９]+(?:[.．][0-9０-９]+)?\s*(?:[%％]|パーセント)(?:なら|だと|って)""" +
        """[^。！？!?]{0,46}(?:という|って)(?:こと|意味)|\b(?:does|do)\s+[^.!?]{0,32}$ENGLISH_PERCENTAGE""" +
        """[^.!?]{0,65}\b$ENGLISH_VALUE_INTERPRETATION\b|""" +
        """$JAPANESE_TEMPERATURE_VALUE(?:(?:を|は)?[、\s]*|[^。！？!?]{0,30}[。.!！]\s*(?:(?:それ|この(?:気温|数値))(?:は|を))?)""" +
        """(?:華氏|摂氏)(?:(?:では|で|だと|にすると)\s*(?:何度|いくつ)|に(?:換算|変換|直し))|""" +
        """$ENGLISH_TEMPERATURE_VALUE[^.!?]{0,36}[.!]\s*(?:(?:what(?:['’]s| is)|convert|express) (?:that|this|it) (?:in|to) )""" +
        """$ENGLISH_TEMPERATURE_UNIT\b""",
    RegexOption.IGNORE_CASE,
)
private val NON_FORECAST_ACTION = Regex(
    """(?:アプリ|サイト|画面|ページ).{0,14}(?:開(?:いて|く)|起動|表示)|(?:メール|メッセージ|通知|アラーム|予定).{0,15}(?:探|送|書|作|投稿|登録|設定)|""" +
        """(?:予定|タスク|やることリスト|TODO)(?:を|に).{0,15}(?:入れ|追加|登録|設定|作成)|""" +
        """(?:今は|今のところは)(?:メモ|記録|控え)(?:する)?だけ|""" +
        """リマイン(?:ド|ダー)|""" +
        """通知.{0,12}(?:ミュート|止め|無効|有効|オフ|オン|切って|消して)|""" +
        """(?:スクリーンショット|スクショ|画像|写真|動画|カメラロール|ギャラリー|アルバム|履歴|アーカイブ).{0,20}""" +
        """(?:探|開|検索|見つけ|表示|整理|消して|削除|書き出)|""" +
        """(?:毎朝|毎晩|毎日|毎週).{0,26}(?:天気|予報).{0,12}(?:教えて|知らせて|送って|通知|配信)|""" +
        """(?:天気予報|予報(?:結果|データ|文)?)(?:を|の|だけ).{0,12}(?:保存|削除|エクスポート|転送)|""" +
        """\b(?:open|launch|install|display|configure)\b.{0,30}\b(?:app|site|page|dashboard)\b|""" +
        """\b(?:remind|notify) me\b|\b(?:draft|send|write|schedule|set)\b.{0,30}\b(?:email|message|alarm|reminder|event)\b|""" +
        """\b(?:schedule|set|add|create)\b.{0,30}\b(?:tasks?|to[- ]?dos?|timers?)\b|""" +
        """\b(?:add|put|save|write)\b.{0,95}\b(?:to|on|in)\s+(?:(?:my|the|a)\s+)?(?:to[- ]?do|task)\s+list\b|""" +
        """\b(?:mute|silence|disable|turn off)\b.{0,30}\b(?:notifications?|alerts?)\b|""" +
        """\b(?:find|search|open|look for|restore|delete|export)\b.{0,32}\b(?:screenshots?|camera roll|gallery|album|photos?|archives?|history)\b""",
    RegexOption.IGNORE_CASE,
)
private val FORECAST_TEXT_EDIT = Regex(
    """(?:という|といった|っていう|この|その|上の|前の|今の|先ほどの|さっきの)""" +
        """(?:問い|質問|(?:天気)?予報(?:文|結果)?|文(?:章)?|表現|言い方|セリフ|台詞)(?:を|は|も|[、,\s]+)[^。！？!?]{0,22}""" +
        """(?:書|直|変|整|訳|要約|まとめ|にして|短くして)|""" +
        """\bmake that sound\b|\b(?:format|summarize|rewrite|reword|make|change|put|render|polish) """ +
        """(?:(?:that|the|this|previous) (?:question|sentence|wording|text|phrase|forecast text)|""" +
        """(?:that|this|the (?:earlier|previous|provided|saved)) (?:weather )?forecast)\b|""" +
        """\b(?:make|create|format|render|build)\b[^.!?]{0,30}\b(?:from|using|based on)\s+""" +
        """(?:these|those|the (?:given|following|provided|supplied))\s+(?:figures?|numbers?|data|values?|readings?|measurements?)\b|""" +
        """\bturn\s+(?:these|those|the (?:given|following|provided|supplied))\s+(?:figures?|numbers?|data|values?|readings?|notes?)\s+into\b|""" +
        """\b(?:does|would)\s+$ENGLISH_QUOTED_TEXT\s+sound\s+(?:right|correct|natural|grammatical)\b|""" +
        """\bis\s+$ENGLISH_QUOTED_TEXT\s+(?:natural|correct|idiomatic|good|proper)\s+(?:$ENGLISH_LANGUAGE_NAME|wording|phrasing)\b|""" +
        """(?:手元の|提示(?:した|された)|書いてある)(?:天気)?予報[^!?！？]{0,60}[「『][^」』]{1,18}[」』](?:って|は)""" +
        """[^。！？!?]{0,30}(?:だっけ|ということ|を指す)|""" +
        """(?:と|って)(?:メモ|記録)(?:した|してある)[^。！？!?]{0,12}。[\s、]*(?:この|その)""" +
        """(?:内容|情報|数字|数値|[0-9０-９一二三四五六七八九十]+つ)を[^。！？!?]{0,28}(?:文|行|表)に""",
    RegexOption.IGNORE_CASE,
)
private val PREVIOUS_FORECAST_EXCERPT = Regex(
    """(?:前の|前回の|前に|先ほどの?|さっきの?)[^。！？!?]{0,35}(?:出典|情報源|どのサイト|回答の一部)""" +
        """[^。！？!?]{0,24}(?:だけ|もう一度|再掲|引用|思い出)|""" +
        """^(?:前の|前回の|先ほどの|さっきの|この|その)[^。！？!?]{0,20}(?:天気予報|予報)(?:の|[、,\s]+)""" +
        """(?:出典|情報源|発表元)(?:を|は|って|が|[、,\s])|""" +
        """\b(?:repeat|quote|recall|remind me of|read back)\b[^.!?]{0,28}\b(?:source(?: label| name)?|excerpt)\b""" +
        """[^.!?]{0,72}\b(?:earlier|previous(?:ly)?|you (?:gave|shared|mentioned|used)|last (?:answer|reply))\b|""" +
        """^(?:what(?:['’]s| is| was)|(?:(?:can|could|would) you )?(?:tell|give) me) (?:the )?source """ +
        """(?:of|for|behind) (?:your|the (?:earlier|previous)) (?:weather )?forecast\b|""" +
        """^(?:(?:can|could|would) you )?(?:please )?(?:cite|quote) (?:the|your) (?:weather )?forecast\s+""" +
        """(?:that\s+)?you\s+(?:just\s+)?(?:gave|shared|mentioned|used)\b""",
    RegexOption.IGNORE_CASE,
)
private val FORECAST_METADATA_FRAGMENT = Regex(
    """(?:just |only )?(?:the )?(?:source(?: label| name| link)?|citation|link|URL|(?:release|publication) time)""" +
        """(?: only| again)?(?:,? please)?[.!?]*""",
    RegexOption.IGNORE_CASE,
)
private const val JAPANESE_FORECAST_PUBLICATION = "(?:更新|発表|配信|公開|掲載)"
private const val PUBLICATION_TIME = "(?:いつ|何時(?:間)?(?:に|ごと)?|何回|どのくらい)"
private const val ENGLISH_FORECAST_PUBLICATION = "(?:update|refresh|publication|release|posting|issue)"
private const val ENGLISH_PUBLICATION_SCHEDULE =
    "(?:normal|usual|regular|typical|standard|scheduled) $ENGLISH_FORECAST_PUBLICATION times?"
private const val ENGLISH_PUBLICATION_ACTION =
    "(?:updated?|refresh(?:ed)?|publish(?:ed)?|posted?|issued?|released?|revised?|put(?:s|ting)? (?:up|out)|come out|go live)"
private val FORECAST_METADATA_QUESTION = Regex(
    """(?:$PUBLICATION_TIME|一日に?何度|ど(?:のくらい|れくらい)の頻度)[^。！？!?]{0,32}$JAPANESE_FORECAST_PUBLICATION(?:され|する|している)|""" +
        """$PUBLICATION_TIME[、\s]*$JAPANESE_FORECAST_PUBLICATION(?:なん(?:だろう|ですか|でしょうか)|なの(?:か|かな|ですか)|ですか|でしょうか)|""" +
        """$JAPANESE_FORECAST_PUBLICATION(?:の)?(?:頻度|回数|間隔|周期|スケジュール)|""" +
        """$JAPANESE_FORECAST_PUBLICATION(?:される|する|している)?(?:の)?(?:は|が|って)(?:一日(?:に)?|毎日)?$PUBLICATION_TIME|""" +
        """(?:(?:毎朝|毎晩|毎日|毎週)[^。！？!?]{0,8}$PUBLICATION_TIME(?:から|ごろ|頃|に)?[^。！？!?]{0,14}|""" +
        """$PUBLICATION_TIME(?:から|ごろ|頃|に)[、\s]*(?:新しい|最新の|次の))""" +
        """(?:天気予報|予報)(?:が|を|は)(?:見(?:られ|れ)|確認(?:でき|出来)|読め|チェック(?:でき|出来))|""" +
        """(?:天気予報|予報)(?:は|が)[、\s]*(?:毎朝|毎晩|毎日|毎週)$PUBLICATION_TIME(?:に|ごろ|頃)?(?:出る|出ます)|""" +
        """(?:天気予報|予報)(?:は|が)(?:次に)?(?:${JAPANESE_FORECAST_PUBLICATION}される|出る)(?:時間|時刻)|""" +
        """(?:画面|表示|項目|アイコン|マーク|欄).{0,36}(?:どうして|どう違|何が違|違い|違(?:う|っている)の[はを？?]|異なる理由|""" +
        """(?:載(?:る|せる)|表示(?:される|する)|出(?:る|す)|記載(?:される|する)).{0,10}(?:理由|わけ|なんで|なぜ))|""" +
        """(?:どうして|どう違|何が違).{0,30}(?:画面|表示|項目|アイコン|マーク|欄)|""" +
        """\b(?:how often|how many times|(?:when|what times?) (?:is|are|do|does|will))\b[^.!?]{0,56}""" +
        """\b$ENGLISH_PUBLICATION_ACTION\b|""" +
        """\bforecast\b[^.!?]{0,52}\b(?:come out|go live)\b[^.!?]{0,30}\b(?:at the same time|each day|every day)\b|""" +
        """\b(?:$ENGLISH_FORECAST_PUBLICATION\s+(?:schedule|cycle|frequency|interval)|$ENGLISH_PUBLICATION_SCHEDULE)\b|""" +
        """\bwhen (?:the )?(?:next|usual) (?:forecast )?(?:update|release|bulletin) is due\b|""" +
        """\b(?:when|what time) to (?:update|refresh|publish|post|issue|release)\b""",
    RegexOption.IGNORE_CASE,
)
private val JAPANESE_FORECAST_THEN_DETAILS = Regex(
    """(.+?(?:を|も)(?:教え|調べ|確認し|見せ)(?:て|た(?:うえ|上)で))(?:から|[、。]|(?<=で))[、\s]*""" +
        """(?:(?:あわせて|併せて|それと|また)[、\s]*)?(?:(?:その)?(?:結果|数字|数値|割合|確率|言葉|用語|予報|気温)""" +
        """(?:(?:の意味)?|(?:が|は)(?:どういう意味|何を意味する)(?:か)?)(?:も|を)(?:説明|解説)して|""" +
        """(?:この|その)?(?:予報が)?(?:$PUBLICATION_TIME${JAPANESE_FORECAST_PUBLICATION}された(?:もの)?か|""" +
        """${JAPANESE_FORECAST_PUBLICATION}された時刻|(?:次の|次回の)$JAPANESE_FORECAST_PUBLICATION(?:は|が)$PUBLICATION_TIME(?:か)?)(?:も|を)""" +
        """(?:(?:分かる|わかる)範囲で)?(?:書いて|教えて|添えて|載せて|説明して)|""" +
        """(?:(?:この|その)?(?:天気)?予報(?:結果)?を)?(?:短く|一言で|簡潔に)?(?:要約|整理)して)(?:ください)?[。！!]*""",
)
private val ENGLISH_FORECAST_THEN_DETAILS = Regex(
    """(.+?)(?:(?<=[.!?])\s+|,?\s+(?:and(?: then)?|then)\s+)(?:please\s+)?(?:also\s+)?(?:""" +
        """explain\s+(?:what .+? $ENGLISH_VALUE_INTERPRETATION|(?:the meaning of|the difference between) .+?)|""" +
        """(?:explain|tell me) how to (?:interpret|read|understand) (?:the|that) (?:number|value|percentage|probability|odds)|""" +
        """what (?:does|do) [^.!?]{0,32}$ENGLISH_PERCENTAGE[^.!?]{0,65}\b$ENGLISH_VALUE_INTERPRETATION|""" +
        """what (?:does|do) (?:that|this|the) (?:percentage|probability|number|value|chance) (?:$ENGLISH_VALUE_INTERPRETATION|tell us)|""" +
        """(?:tell me|include|note|show|write)\s+(?:when|what time)\b[^.!?]{0,72}\b$ENGLISH_PUBLICATION_ACTION|""" +
        """(?:tell me|include|note|show|write)\s+(?:the\s+)?$ENGLISH_PUBLICATION_SCHEDULE|""" +
        """(?:which|what) (?:source|site|provider) (?:did|do) you (?:use|consult|check)|""" +
        """$ENGLISH_TEMPERATURE_OUTPUT_REQUEST|""" +
        """$ENGLISH_PRONUNCIATION_QUESTION\s+(?:the (?:name|word|place name)\s+)?(?:$ENGLISH_LABEL|$ENGLISH_QUOTED_TEXT)|""" +
        """(?:present|put|show|format|give|display|summari[sz]e)\b[^.!?]{0,70}\b(?:in|as)\s+""" +
        """(?:(?:a|an|one|two|three|four|\d+)\s+)?(?:table|columns?|bullet points?|lines?|sentences?)|""" +
        """keep (?:the|your) (?:answer|response) (?:short|brief|concise))[.!?]*""",
    RegexOption.IGNORE_CASE,
)
private val WEATHER_QUESTION_AND_DETAILS = Regex("""(.+?[?？。])\s*(.+)""")
private val JAPANESE_SPOKEN_QUESTION_END = Regex("""(?:かな|でしょうか|ですか|ますか|どれくらい|どうなりそう)。$""")
private val WEATHER_QUESTION_DETAILS = Regex(
    """^(?:この|その)?(?:パーセント|数字|数値|割合|確率|用語)の(?:意味|読み方|見方)(?:も|を)""" +
        """[^。！？!?]{0,22}(?:説明|解説|教えて|知りたい)|""" +
        """^(?:a|an)\s+[^.!?]{0,48}\b(?:table|summary|bullet list)\s+would be (?:plenty|enough|fine|great)\b|""" +
        """^(?:give me|use|make it|keep it to)\s+(?:just\s+)?(?:one|two|three|a)\s+(?:line|sentence)s?\b|""" +
        """^(?:check|look up) (?:the )?(?:weather )?forecast (?:and|then)\b[^.!?]{0,55}\b(?:next|upcoming) (?:update|release|bulletin)\b|""" +
        """^(?:(?:can|could|would) you )?(?:check|verify|look up) (?:it|that) again[.!?]*$""",
    RegexOption.IGNORE_CASE,
)
private val FORECAST_AFTER_METADATA = Regex(
    """(.+?[。！？!?])\s*(?:(?:あと|それと|あわせて|併せて)[、,\s]*|(?:also|and)\b[,\s]+)(.+)""",
    RegexOption.IGNORE_CASE,
)
private const val JAPANESE_WEATHER_PLANNING =
    "(?:傘|洗濯物|外干し|部屋干し|レインコート|雨具|上着|コート|薄着|厚着|寒(?:い|く)|暑(?:い|く)|冷え|暖か|蒸し暑|" +
        "雨(?:が|は|に)?(?:やむ|止む|上がる|降られ|濡れ)|雪(?:が|は|に)?(?:積も|降り|当た|降られ)|どしゃ降り|霜が降|" +
        "晴(?:れ|れる)か|布団(?:を|が|は)?[^。！？!?]{0,8}(?:外(?:に|で)?|ベランダ(?:に|で)?)干|(?<!地震の)予報)"
private val WEATHER_PLANNING_CUE = Regex(
    """$JAPANESE_WEATHER_PLANNING|\b(?:umbrella|raincoat|jacket|laundry|showers?|cold|hot|chilly|warm)\b""",
    RegexOption.IGNORE_CASE,
)
private val ENGLISH_WEATHER_ADVICE_QUESTION = Regex(
    """\b(?:need|wear|pack|bring|take)\s+(?:(?:a|an|my|some)\s+)?(?:umbrella|raincoat|rain gear)\b""",
    RegexOption.IGNORE_CASE,
)
private val FORECAST_ADVICE_QUESTION = Regex(
    """晴(?:れ)?(?:かどうか|れますか|れるかな)|布団.{0,16}外.{0,10}干.{0,28}(?:そう|大丈夫|よい|いい|？|\?)""",
)
private val DAY_AFTER_TOMORROW = Regex("""明後日|あさって|\b(?:the )?day after tomorrow\b""", RegexOption.IGNORE_CASE)
private val TOMORROW = Regex("""明日(?![香菜])|あした|あす(?=$|[\s、。？?!はのに])|\btomorrow\b""", RegexOption.IGNORE_CASE)
private val TODAY = Regex("""今日(?!子)|本日|きょう|\btoday\b""", RegexOption.IGNORE_CASE)
private const val ENGLISH_RELATIVE_DURATION = """(?:hours?|days?|weeks?|months?|years?)\s+(?:ago|earlier|back|from now)"""
private val UNSUPPORTED_DATE = Regex(
    """(?:先[日週月年]|この間|昨[日年]|一昨日|おととい|きのう|去年|過去|来[週月年]|週末|週間|明々後日|しあさって|今[週月年]|今度)""" +
        """|[0-9０-９]{1,2}月[0-9０-９]{1,2}日|[0-9]{4}[-/][0-9]{1,2}[-/][0-9]{1,2}|[0-9０-９一二三四五六七八九十]+日(?:前|後)""" +
        """|\b(?:yesterday|last\s+\w+|next\s+(?:week|month|year)|weekend|$ENGLISH_RELATIVE_DURATION|(?:on|next)\s+(?:Monday|Tuesday|Wednesday|Thursday|Friday|Saturday|Sunday))\b""",
    RegexOption.IGNORE_CASE,
)
private val JAPANESE_DAY = Regex("""(?:今日(?!子)|本日|きょう|明後日|あさって|明日(?![香菜])|あした|あす(?=$|[\s、。？?!はのに])|現在|今朝|今夜|いま(?=の|は)|今(?=の|は))(?:の|は|に)?""")
private val JAPANESE_PREVIOUS_FORECAST_LEAD = Regex("""^(?:さっき|先ほど|先程|前回)の""")
private val ENGLISH_DAY = Regex("""\b(?:for\s+)?$ENGLISH_FORECAST_DAY\b""", RegexOption.IGNORE_CASE)
private val JAPANESE_PLACE_BEFORE_WEATHER = Regex(
    """($JAPANESE_LABEL?)(?:[ \t]*(?:の|は|では|で)[ \t、]*|[ \t、]+)(?=$JAPANESE_WEATHER)""",
)
private val JAPANESE_PLACE_BESIDE_DAY = Regex(
    """($JAPANESE_LABEL?)(?:の|は|では|で|、)[ \t]*(?=$JAPANESE_FOLLOWUP_DAY)|""" +
        """$JAPANESE_FOLLOWUP_DAY(?:の|は|に)?[ \t、]*($JAPANESE_LABEL?)(?=(?:の|は|では|で|、|[ \t]))""",
)
private val JAPANESE_DATED_EVENT_PLACE = Regex(
    """$JAPANESE_FOLLOWUP_DAY(?:に|は)?[ \t、]*([\p{IsHan}々]{2,8})で[ \t、]*""" +
        """(?:${JAPANESE_LABEL}の)?(?:試合|大会|会議|練習|公演|行事|イベント)(?:があ[るりっ]|を(?:する|し|行う))""",
)
private val GENERAL_EVENT_LOCATION = Regex("""(?:屋内|屋外|室内|会場|近所|地元|国内|海外|職場|自宅|学校|会社|公園)""")
private val JAPANESE_ADVICE_PLACE = Regex(
    """($JAPANESE_LABEL?)(?:[ \t]*(?:の|は|では|で|なら)[ \t、]*|[ \t、]+)(?=$JAPANESE_WEATHER_PLANNING)""",
)
private val JAPANESE_PLANNING_TIME_LEAD = Regex("""^(?:午前中|午前|午後|朝|昼|夕方|深夜|夜)(?:に|は|(?:ごろ|頃)に?)""")
private val JAPANESE_FORECAST_DESTINATION = Regex(
    """($JAPANESE_LABEL?)(?:(?:に|へ)[ \t、]*(?:(?:徒歩|車|自転車|電車|バス|飛行機|新幹線)で)?(?:行|向か|着|寄|出かけ|出張|旅行)|""" +
        """で[ \t、]*(?:用事|予定|仕事|会議|待ち合わせ|イベント|出かけ))""",
)
private val ENGLISH_PLACE_AFTER_WEATHER = Regex(
    """\b(?:in|for|at)\s+(?!(?:in|for|at)\b)($ENGLISH_LABEL)(?=[\s?!.,。？！]*$)""",
    RegexOption.IGNORE_CASE,
)
private val ENGLISH_REPORTED_PROBABILITY_PLACE = Regex(
    """\b(?:odds|chance|probability) of (?:rain|snow|precipitation)\b[^.!?]{0,32}\b""" +
        """(?:giving|forecasting|predicting)\s+(?:for\s+)?($ENGLISH_LABEL)(?=[\s?!.,。？！]*$)""",
    RegexOption.IGNORE_CASE,
)
private val ENGLISH_DATED_FORECAST_CONTEXT = Regex(
    """([^.!?]{1,85}?\b$ENGLISH_FORECAST_DAY\b[^.!?]{0,52})[.!]\s+([^.!?]{1,90}[.!?]?)""",
    RegexOption.IGNORE_CASE,
)
private val ENGLISH_DATED_CONTEXT_QUALIFIER = Regex("""(?:,\s*|\s+)(?:but|though|although|yet)\b""", RegexOption.IGNORE_CASE)
private val ENGLISH_TRAVEL_PLACE = Regex(
    """\b(?:(?:ferry|flight|train|bus|boat|ship|plane)\b[^.!?]{0,24}\b(?:leaves?|departs?|arrives?|reaches?|to)\s+""" +
        """(?:(?:from|in|at)\s+)?|(?:head(?:ing|ed)|travell?ing|going|driving|flying)\s+to\s+)""" +
        """($ENGLISH_LABEL)(?=[\s?!.,]*$)""",
    RegexOption.IGNORE_CASE,
)
private val ENGLISH_PLACE_POLITENESS = Regex("""(?:,?\s+please)(?=[.!?]*\s*$)""", RegexOption.IGNORE_CASE)
private const val ENGLISH_DAYPART = "(?:morning|afternoon|evening|night)"
private val ENGLISH_PLACE_DATE_MODIFIER = Regex(
    """\b(?:(?:for\s+)?$ENGLISH_FORECAST_DAY(?:['’]s)?(?:\s+$ENGLISH_DAYPART)?|this\s+$ENGLISH_DAYPART)\b""",
    RegexOption.IGNORE_CASE,
)
private val ENGLISH_PLACE = Regex(ENGLISH_LABEL)
private const val ENGLISH_LANGUAGE_NAME =
    "(?:Japanese|English|Chinese|Mandarin|Korean|French|Spanish|German|Italian|Portuguese|Russian|Arabic|Hindi)"
private const val ENGLISH_LANGUAGE_STYLE =
    """(?:(?:simple|polite|plain|natural|clear|easy|casual|formal|friendly|American|British|Brazilian|simplified|traditional)\s+){0,3}$ENGLISH_LANGUAGE_NAME"""
private val ENGLISH_RESPONSE_LANGUAGE = Regex(ENGLISH_LANGUAGE_STYLE, RegexOption.IGNORE_CASE)
private val ENGLISH_RESPONSE_TEMPERATURE_UNIT = Regex(ENGLISH_TEMPERATURE_UNIT, RegexOption.IGNORE_CASE)
private val ENGLISH_RESPONSE_STYLE = Regex(
    """(?:\b(?:(?:please|can you|could you)\s+)?(?:answer|reply|respond)\s+)?""" +
        """\bin\s+(?:$ENGLISH_LANGUAGE_STYLE|$ENGLISH_TEMPERATURE_UNIT)(?=(?:,?\s+please)?[.!?]*\s*$)""",
    RegexOption.IGNORE_CASE,
)
private val JAPANESE_LOCALITY = Regex("$JAPANESE_LABEL(?:市|区|町|村|県|府|都|郡)")
private val NON_PLACE_JAPANESE = Regex("""私|秘密|取引|会社|プロジェクト|顧客|の""")
private val NON_PLACE_WORD = Regex(
    """\b(?:i|my|you|your|our|the|a|an|is|are|here|there|around|near|area|region|place|city|town|home|office|client|project|secret|please|what|when|with|weather|tomorrow)\b""",
    RegexOption.IGNORE_CASE,
)
private val ASKS_FOR_PLACE = Regex(
    """(?:市区町村|都道府県|地域|場所|都市|地名).{0,35}(?:教え|指定|ですか|どこ)|ど(?:の|こ).{0,8}(?:市区町村|都道府県|地域|場所|都市|地名)""" +
        """|\b(?:(?:which|what)\s+(?:city|area|region|location)|where.{0,35}(?:weather|forecast))\b""",
    RegexOption.IGNORE_CASE,
)
private val PLACE_REPLY_END = Regex(
    """(?:(?:のこと(?:です|でした)|です|でお願いします|をお願いします|で)|,?\s+please)?[。.!！?？]*$""",
    RegexOption.IGNORE_CASE,
)
private val PLACE_REPLY_POLITE_SENTENCE = Regex("""(?<=[。.!！])\s*お願いします[。.!！]*$""")
private val PLACE_REPLY_PREFIX = Regex("""^(?:(?:that|it)(?:['’]s|\s+is)\s+)?(?:in|for|at)\s+""", RegexOption.IGNORE_CASE)
private val NON_PLACE_REPLY = Regex(
    """^(?:どうも|ありがとう|はい|いいえ|おはよう|こんにちは)$|""" +
        """^(?:thanks?|yes|no|ok(?:ay)?|sure|fine|hello|good\s+(?:morning|evening|night)|bye|case|check|show|tell|next|continue|""" +
        """do|go|stop|it|what|how|when|where|why|will|rain|sunny|snow|cold|hot|call|play|open|close|set|turn|buy|order|""" +
        """cancel|forget|never mind|let['’]s|send|write|compose|summarize|find|search|delete|restart|change|switch|read|explain)\b""",
    RegexOption.IGNORE_CASE,
)
private val WEATHER_FOLLOWUP_LEAD = Regex(
    """^(?:(?:じゃあ|じゃ[、,]|では|それでは|それじゃ(?:あ)?|それなら|次は|ちなみに)[、,\s]*|""" +
        """(?:and\b|then\b|what about\b|how about\b)[ ,\s]*)""",
    RegexOption.IGNORE_CASE,
)
private val WEATHER_FOLLOWUP_FILLER = Regex(
    """^(?:(?:あっ?|ええと|えっと|えーと|そうそう|そうでした|ごめん(?:なさい)?|すみません|いや|やっぱ(?:り)?|訂正|""" +
        """ah|oh(?:\s+wait)?|um+|uh+|wait|actually|sorry|no)[、,。.!！\s]+)+""",
    RegexOption.IGNORE_CASE,
)
private val PLACE_REPLY_ASIDE = Regex("""[,]?\s+(?:if that helps|i think|sorry)[.!?]*$""", RegexOption.IGNORE_CASE)
private const val SAME_AS_PREVIOUS_FORECAST = "(?:そのまま|(?:さっき|先ほど|前回)と?(?:のまま|同じ))"
private const val ENGLISH_SAME_FORECAST_DAY = "(?:(?:the )?same (?:day|date)(?: as before)?|keep (?:the )?(?:same )?(?:day|date))"
private val SAME_FORECAST_DAY_PREFIX = Regex(
    """^$ENGLISH_SAME_FORECAST_DAY[,.;:–—\s]+(?:but\s+)?""",
    RegexOption.IGNORE_CASE,
)
private val SAME_FORECAST_DAY_NOTE = Regex(
    """(?<=[。.!！？?])\s*(?:(?:日付|日にち|日)(?:は|も)$SAME_AS_PREVIOUS_FORECAST""" +
        """(?:です|で(?:お願い(?:します)?)?)?|$ENGLISH_SAME_FORECAST_DAY)[。.!！？?]*$""",
    RegexOption.IGNORE_CASE,
)
private val SAME_FORECAST_DAY_INLINE = Regex(
    """[,\s]+(?:for|on)\s+(?:the |that )?same (?:day|date)(?: as before)?[.!?]*$""",
    RegexOption.IGNORE_CASE,
)
private val SAME_FORECAST_PLACE_PREFIX = Regex(
    """^(?:(?:同じ(?:場所|地域|市区町村)で|(?:場所|地域|地名)はそのまま(?:で)?)[、,\s]+|""" +
        """(?:the )?same (?:place|town|city|location)[,;:\s]+(?:but\s+)?)""",
    RegexOption.IGNORE_CASE,
)
private val JAPANESE_SAME_PLACE_WEATHER_REQUEST = Regex(
    """の(?:天気予報|天気|予報)を(?:見せて|見て|教えて|調べて|確認して)(?:ください)?(?=[。.!！?？]*$)""",
)
private val SAME_FORECAST_PLACE_NOTE = Regex(
    """(?<=[。.!！？?])\s*(?:(?:地域|場所|地名)(?:は|も)$SAME_AS_PREVIOUS_FORECAST""" +
        """(?:で(?:お願い(?:します)?)?)?|(?:still )?(?:the )?same (?:town|city|place|location))[。.!！？?]*$""",
    RegexOption.IGNORE_CASE,
)
private val SAME_FORECAST_PLACE_INLINE = Regex(
    """\s+for (?:the |that )?same (?:place|town|city|location)(?=[.!?]*$)""",
    RegexOption.IGNORE_CASE,
)
private val DATE_REVISION_REQUEST = Regex(
    """(?:見|調べ|確認)(?:られますか|できますか|てもらえますか)|""" +
        """\b(?:can|could|would)\s+(?:you|we)\s+(?:do|check|make|switch|move)\b""",
    RegexOption.IGNORE_CASE,
)
private val JAPANESE_PLACE_CORRECTION = Regex(
    """(?:(?:地域|場所|地名)(?:は|が)[、\s]*)?($JAPANESE_LABEL?)(?:の)?(?:ほう|方)だ(?:った|と思います)[。.!！？?]*""",
)
private val ENGLISH_PLACE_CORRECTION = Regex(
    """i meant\s+(?:(?<geographic>in|the (?:city|town) of)\s+)?(?<place>$ENGLISH_LABEL?)(?:,?\s+sorry)?[.!?]*""",
    RegexOption.IGNORE_CASE,
)
private val ENGLISH_SAME_DAY_PLACE = Regex(
    """(?:(?:can|could|would)\s+(?:you|we)\s+)?(?:do|try|use|check|look up|switch to|change (?:it|the location) to|(?:what|how) about)\s+""" +
        """(?:(?<geographic>in|for|at)\s+)?(?<place>$ENGLISH_LABEL?)(?:\s+instead)?(?:,?\s+please)?[.!?]*""",
    RegexOption.IGNORE_CASE,
)
private val JAPANESE_SAME_DAY_PLACE = Regex(
    """(?:(?:場所|地域|地名)(?:だけ|のみ)(?:を)?(?:変更で|変えて)[、,\s]+)?""" +
        """($JAPANESE_LABEL?)で(?:調べ|見|確認し)て(?:もらえますか|いただけますか|ください)?[。.!！？?]*""",
)
private val ENGLISH_SAME_DAY_THERE = Regex(
    """(?:(?:can|could|would)\s+(?:you|we)\s+)?(?:check|look(?: it)? up)\s+there\s+(?:for|on)\s+""" +
        """(?:the |that )?same (?:day|date)[.!?]*""",
    RegexOption.IGNORE_CASE,
)
private val ENGLISH_CHANGED_DESTINATION = Regex(
    """\b(?:trip|destination)\s+(?:is|will be)\s+(?:actually\s+|now\s+)?(?:to|in)\s+($ENGLISH_LABEL)$""",
    RegexOption.IGNORE_CASE,
)
private const val JAPANESE_FOLLOWUP_DAY =
    "(?:今日|きょう|本日|明日|あした|あす|明後日|あさって|昨日|きのう|先日|来週|週末)"
private const val ENGLISH_FOLLOWUP_DAY = "(?:(?:the )?day after tomorrow|tomorrow|today|yesterday|next week|this weekend)"
private const val RELATIVE_NEXT_DAY = """(?:(?:その)?翌日|(?:the )?(?:next|following) day|the day after that)"""
private const val RELATIVE_PREVIOUS_DAY = """(?:(?:その)?前日|(?:the )?previous day|the day before that)"""
private const val ENGLISH_DAY_INSTEAD = """(?:\s+(?:instead(?:\s+of\s+$ENGLISH_FOLLOWUP_DAY)?|rather than\s+$ENGLISH_FOLLOWUP_DAY))?"""
private val FOLLOWUP_NEXT_DAY = Regex(RELATIVE_NEXT_DAY, RegexOption.IGNORE_CASE)
private val FOLLOWUP_PREVIOUS_DAY = Regex(RELATIVE_PREVIOUS_DAY, RegexOption.IGNORE_CASE)
private val JAPANESE_DATE_SHIFT = Regex(
    """(?:(?:日付|日にち)(?:を|は)[、,\s]*)?(?:一|1|１)日(?:分|だけ)?[、,\s]*(?<direction>前|後ろ)(?:に|へ)""" +
        """(?:ずら(?:す|して(?:ください|もらえますか)?|せますか)|変更して(?:ください)?)[。.!！?？]*""",
)
private val ENGLISH_DATE_SHIFT = Regex(
    """(?:(?:can|could|would)\s+(?:we|you)\s+)?(?:move|shift|make)\s+(?:it|that|the (?:day|date))\s+""" +
        """(?:by\s+)?(?:one|a|1)\s+day\s+(?<direction>earlier|later)(?:,?\s+please)?[.!?]*""",
    RegexOption.IGNORE_CASE,
)
private val JAPANESE_FOLLOWUP_DATE = Regex(
    """(?:(?:$JAPANESE_FOLLOWUP_DAY(?:の(?:予報)?)?)?(?:じゃ|では|で)なく(?:て(?:さ)?)?[、,\s]*)?""" +
        """(?<day>$JAPANESE_FOLLOWUP_DAY|$RELATIVE_NEXT_DAY|$RELATIVE_PREVIOUS_DAY)""" +
        """(?:(?:の(?:ほう|方))?(?:なら|だったら|に(?:すると|したら|して|変更して)|""" +
        """で(?:お願い(?:します)?|(?:見|調べ|確認し)てもらって(?:も)?いい(?:ですか)?|いい)|""" +
        """を(?:見られますか|調べられますか|確認できますか))|は|も)?""" +
        """(?:どう(?:な(?:る|ります)(?:の|か)?|ですか|かな)?)?[。.!！?？]*""",
)
private val ENGLISH_FOLLOWUP_DATE = Regex(
    """(?:not\s+$ENGLISH_FOLLOWUP_DAY[,\s]+)?""" +
        """(?:(?:(?:can|could|would|should)\s+(?:we|you)\s+)?""" +
        """(?:do|make (?:it|that)|switch to|(?:change|move|push) (?:it|that) to|check|i meant)\s+)?(?:for\s+)?""" +
        """(?:(?<day>$ENGLISH_FOLLOWUP_DAY)$ENGLISH_DAY_INSTEAD|""" +
        """(?<relative>$RELATIVE_NEXT_DAY|$RELATIVE_PREVIOUS_DAY)$ENGLISH_DAY_INSTEAD""" +
        """(?:,\s*(?<clarified>$ENGLISH_FOLLOWUP_DAY))?)(?:,?\s+please)?[.!?]*""",
    RegexOption.IGNORE_CASE,
)
private val UNSUPPORTED_ENGLISH_DAY_ONLY = Regex(
    """(?:[0-9]+|[a-z]+(?:[ -][a-z]+){0,3})\s+$ENGLISH_RELATIVE_DURATION[.!?]*""",
    RegexOption.IGNORE_CASE,
)
private val WEATHER_FOLLOWUP_DETAILS = Regex(
    """(?:何度(?:まで)?(?:上がる|下がる|になる)?(?:ですか|かな)?|""" +
        """(?:最高気温|最低気温|気温|降水確率)(?:は|も|を)?(?:どう(?:ですか|かな)?|どのくらい|何度|教えて(?:ください)?)?|""" +
        """(?:how (?:hot|cold) (?:will it get|will it be)|""" +
        """how (?:high|low) will (?:the temperature|it) (?:get|go|rise|drop)|""" +
        """what(?:'s| is) the (?:high|low|temperature|chance of rain)|""" +
        """what will the (?:high(?: temperature)?|low(?: temperature)?|temperature|chance of rain) be))[。.!！?？]*""",
    RegexOption.IGNORE_CASE,
)
private const val PREVIOUS_WEATHER = "(?:(?:さっき|先ほど|前回)の(?:天気)?予報|その(?:天気)?予報|それ)"
private val WEATHER_REFRESH_FOLLOWUP = Regex(
    """^(?:$PREVIOUS_WEATHER(?:は|を|が)?[、,\s]*)?(?:今も同じ(?:ですか)?|(?:本当に)?最新(?:ですか|なの|の予報(?:ですか)?)?|""" +
        """(?:古くない|古い(?:データ|情報|予報)?(?:じゃない|ではない))(?:ですか)?|""" +
        """(?:もう一度|もういちど|もう一回|再度|改めて)(?:気象庁で)?(?:確認して|検索して|調べて|調べ直して|取り直して)(?:ください|もらえますか)?)[。.!！?？]*$|""" +
        """^(?:is (?:that|it) (?:still )?(?:the latest|current|up to date)|(?:please )?(?:recheck|refresh) (?:that|the (?:weather )?forecast))[.!?]*$""",
    RegexOption.IGNORE_CASE,
)
private val WEATHER_PUBLICATION_FOLLOWUP = Regex(
    """^(?:$PREVIOUS_WEATHER(?:は|の)?[、,\s]*)?(?:(?:いつ|何時)(?:に)?発表(?:された(?:もの)?|ですか)?|""" +
        """発表時刻(?:は|を教えて(?:ください)?)?)[。.!！?？]*$|""" +
        """^when was (?:that|the (?:weather )?forecast|it) (?:issued|published)[.!?]*$""",
    RegexOption.IGNORE_CASE,
)
private val WEATHER_FOLLOWUP_PLACE_CHANGE = Regex(
    """(?:(?<day>$JAPANESE_FOLLOWUP_DAY)(?:は|の)?[、\s]*)?(?<place>$JAPANESE_LABEL?)(?:に|へ)""" +
        """(?:変えて|変更して|切り替えて)(?:ください)?[。.!！?？]*""",
)
private val ENGLISH_FOLLOWUP_PLACE_CHANGE = Regex(
    """(?:switch|change) (?:the (?:place|location|city) )?to ($ENGLISH_LABEL)[.!?]*""",
    RegexOption.IGNORE_CASE,
)
private val ENGLISH_WEATHER_COMPARISON = Regex("""^(?:what|how) about\b""", RegexOption.IGNORE_CASE)
private val WEATHER_FOLLOWUP_PLACE_QUESTION = Regex("""(?:は|も)(?:どう(?:ですか|かな)?)?[。.!！?？]*$""")
private val COMMON_JAPANESE_PLACES = setOf(
    "北海道", "青森", "岩手", "宮城", "秋田", "山形", "福島", "茨城", "栃木", "群馬", "埼玉", "千葉", "東京", "神奈川",
    "新潟", "富山", "石川", "福井", "山梨", "長野", "岐阜", "静岡", "愛知", "三重", "滋賀", "京都", "大阪", "兵庫", "奈良",
    "和歌山", "鳥取", "島根", "岡山", "広島", "山口", "徳島", "香川", "愛媛", "高知", "福岡", "佐賀", "長崎", "熊本", "大分",
    "宮崎", "鹿児島", "沖縄", "札幌", "函館", "旭川", "仙台", "横浜", "川崎", "相模原", "八王子", "立川", "名古屋", "浜松",
    "金沢", "松本", "神戸", "堺", "姫路", "倉敷", "松山", "高松", "北九州", "久留米", "那覇", "さいたま", "渋谷", "新宿", "浅草",
    "盛岡", "水戸", "宇都宮", "前橋", "甲府", "津", "大津", "松江",
)
