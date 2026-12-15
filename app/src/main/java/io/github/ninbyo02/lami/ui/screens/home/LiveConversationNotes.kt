package io.github.ninbyo02.lami.ui.screens.home

internal data class LiveConversationNote(val topic: String, val value: String) {
    val text: String get() = "${topic}は$value"
    val pending: Boolean get() = NOTE_PENDING.matches(value)
}

/** Extracts explicit statements from the user's words. Model replies never supply these values. */
internal fun liveConversationNoteUpdates(
    words: String,
    saved: Collection<LiveConversationNote>,
    previous: LiveConversationNote?,
    allowShortChange: Boolean,
): List<LiveConversationNote> = liveConversationNoteUpdates(words, saved, previous, allowShortChange, allowDateChange = false)

internal fun liveConversationNoteUpdates(
    words: String,
    saved: Collection<LiveConversationNote>,
    previous: LiveConversationNote?,
    allowShortChange: Boolean,
    allowDateChange: Boolean,
): List<LiveConversationNote> {
    if (words.length > 240 || words.any { it in "<>\"「」『』`" }) return emptyList()
    val statements = words.split(NOTE_SENTENCE_END).filter { it.isNotBlank() }
    val notes = statements.flatMap { statement ->
        val clauses = withoutNoteCorrection(statement.trim()).split(NOTE_CLAUSE_END).map { namedNote(it.trim()) }
        if (clauses.any { it == null }) emptyList() else clauses.filterNotNull()
    }
    if (notes.isNotEmpty()) return notes.associateBy { it.topic }.values.toList()
    if (!allowShortChange || statements.size != 1) return emptyList()

    val statement = statements.single().trim()
    val corrected = LIVE_SPEECH_CORRECTION.containsMatchIn(statement) || NOTE_REVISION.containsMatchIn(statement)
    val body = withoutNoteCorrection(statement)
    if (NOTE_UNCERTAIN.containsMatchIn(body)) return emptyList()
    val value = NOTE_CHANGE.matchEntire(body)?.groupValues?.get(1)
        ?: body.takeIf { corrected }?.replace(NOTE_COPULA, "") ?: return emptyList()
    val time = NOTE_CLOCK_VALUE.matchEntire(value)
    if (time != null) {
        val target = saved.filter { NOTE_CLOCK_VALUE.matches(it.value) }.singleOrNull() ?: return emptyList()
        val oldTime = checkNotNull(NOTE_CLOCK_VALUE.matchEntire(target.value))
        val bound = time.groupValues[2].ifEmpty { oldTime.groupValues[2] }
        return listOf(target.copy(value = time.groupValues[1] + bound))
    }
    if (allowDateChange && NOTE_DATE_VALUE.matches(value)) {
        val target = saved.filter { NOTE_DATE_VALUE.matches(it.value) }.singleOrNull() ?: return emptyList()
        return listOf(target.copy(value = value))
    }
    // A bare non-time correction needs a named field in the immediately preceding completed turn.
    return if (corrected && previous != null && NOTE_PLAIN_VALUE.matches(value)) listOf(previous.copy(value = value))
    else emptyList()
}

internal fun LiveConversationNote.spokenSummary(): String = when {
    pending -> "${topic}は${if ("保留" in value) "保留" else "未定"}です。"
    else -> "${text}です。"
}

private fun namedNote(statement: String): LiveConversationNote? {
    if (NOTE_UNCERTAIN.containsMatchIn(statement)) return null
    val (topic, particle, value) = NOTE_NAMED.matchEntire(statement)?.destructured ?: return null
    val plain = value.trim().replace(NOTE_COPULA, "")
    val changed = NOTE_CHANGE.matchEntire(plain)?.groupValues?.get(1)
    val decided = NOTE_DECISION.matchEntire(plain)?.groupValues?.get(1)
    val detail = when {
        changed != null -> changed
        decided != null -> decided
        particle != "は" -> return null
        NOTE_PENDING.matches(plain) || NOTE_TYPED_VALUE.matches(plain) -> plain
        NOTE_KNOWN_TOPIC.containsMatchIn(topic) && (plain != value.trim() || NOTE_PLAIN_VALUE.matches(plain)) -> plain
        else -> return null
    }
    return LiveConversationNote(topic.replace(NOTE_SPACING, ""), detail)
}

private fun withoutNoteCorrection(statement: String): String =
    statement.replaceFirst(LIVE_SPEECH_CORRECTION, "").replaceFirst(NOTE_REVISION, "").trimStart(' ', '、', ',')

private const val NOTE_NUMBER = "[0-9〇零一二三四五六七八九十百千万億]+(?:[.,][0-9]+)*"
private const val NOTE_CLOCK = "(?:(?:午前|午後)?$NOTE_NUMBER(?:時(?:半|${NOTE_NUMBER}分)?|:[0-9]{2})|正午)"
private const val NOTE_DATE = "(?:今日|明日|明後日|今週末|来週末|週末|月末|[月火水木金土日]曜(?:日)?|(?:${NOTE_NUMBER}月)?${NOTE_NUMBER}日)"
private const val NOTE_QUANTITY = "(?:$NOTE_NUMBER(?:万|億)?円|$NOTE_NUMBER(?:時間|分|日間|週間|人|名|個|件|%))"
private const val NOTE_BOUND = "(?:まで|以内|以下|以上|から|以降|より前)"
private val NOTE_CLOCK_VALUE = Regex("($NOTE_CLOCK)($NOTE_BOUND)?")
private val NOTE_DATE_VALUE = Regex(NOTE_DATE)
private val NOTE_TYPED_VALUE = Regex("(?:$NOTE_CLOCK|$NOTE_DATE|$NOTE_QUANTITY)$NOTE_BOUND?")
private val NOTE_NAMED = Regex("([\\p{L}\\p{N}・ ]{1,26}?)(は|を)([^?。!、]{1,54})")
private val NOTE_PLAIN_VALUE = Regex("[\\p{sc=Han}\\p{sc=Katakana}\\p{N}A-Za-z・ー ]{1,40}")
private val NOTE_KNOWN_TOPIC = Regex("(?:目的地|行き先|集合場所|会場|集合|出発|到着|開始|終了|時間|時刻|日時|日程|締め?切り?|期限|予算|上限|場所|宿泊先|人数|条件|呼び名)$")
private val NOTE_DECISION = Regex("(.+?)(?:に(?:決め(?:た|ました|ます|る)|し(?:ます|た|ました|よう)|する)|で決定(?:した|しました)?|でお願い(?:します)?|とします)")
private val NOTE_CHANGE = Regex("(.+?)(?:に?(?:変更|訂正)(?:する|します|した|しました|して(?:ください)?)?|に(?:変えて|ずらして|して)(?:ください)?)")
private val NOTE_PENDING = Regex("(?:まだ)?(?:未定|保留)|(?:あと|後)で(?:決め(?:る|ます)|検討(?:する|します))|まだ決めてい(?:ない|ません)|検討中")
private val NOTE_UNCERTAIN = Regex("[?]|(?:です|ます|なの)か$|(?:かな|でしょう|らしい|みたい)(?:です)?$|かもしれ|と(?:聞い|言っ|思う|思い)|(?:何時|何日|どこ|いつ|いくら|どうする)")
private val NOTE_REVISION = Regex("^(?:やっぱり|やはり)")
private val NOTE_COPULA = Regex("(?:です|だ)$")
private val NOTE_SENTENCE_END = Regex("[。!\\n]+")
private val NOTE_CLAUSE_END = Regex("、|(?<![0-9]),|,(?![0-9])")
private val NOTE_SPACING = Regex("\\s+")
