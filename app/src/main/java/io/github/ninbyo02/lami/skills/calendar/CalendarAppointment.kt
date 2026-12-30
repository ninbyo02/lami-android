package io.github.ninbyo02.lami.skills.calendar

import java.text.Normalizer
import java.time.Clock
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Routing inspects the current user command, never OCR text or an assistant's claim. */
internal fun isCalendarScheduleRequest(prompt: String): Boolean {
    if (prompt.length !in 1..12_000) return false
    val text = Normalizer.normalize(prompt, Normalizer.Form.NFKC)
    if (calendarCreationRefusal.containsMatchIn(text.replace(Regex("\\s+"), ""))) return false
    val calendar = Regex("カレンダー|calendar|スケジュール|予定表", RegexOption.IGNORE_CASE)
    val action = Regex("登録して|追加して|予約して|予定して|入れて|いれて|記録して|保存して|予定を作成して|予定を作って|予定を設定して|登録をお願い|追加をお願い|予定をお願い")
    return (calendar.containsMatchIn(text) && action.containsMatchIn(text)) ||
        Regex("スケジュールして|予定に(?:入れて|追加して|登録して)").containsMatchIn(text) ||
        isCalendarTravelScheduleRequest(prompt) ||
        Regex("\\b(?:add|save|put|schedule)\\b.*\\bcalendar\\b", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).containsMatchIn(text)
}

private val calendarCreationRefusal = Regex("しないで|しなくて|登録不要|登録しない|キャンセル|取り消|削除|登録方法|登録する方法|登録の仕方|登録のやり方|入れないで|入れなくて|入れて(?:ほしくない|欲しくない)|追加不要|確保不要")
private val travelScheduleCommand = Regex("(?:移動時間|移動の時間|移動の予定|移動予定|移動枠|移動(?=を|も|は))[^。！？!?]{0,64}(?:入れて|いれて|追加して|登録して|確保して|予定して|スケジュールして|組み込んで|取って|とって)")

/** An explicitly requested travel block needs neither a route nor a chat-model response. */
internal fun isCalendarTravelScheduleRequest(prompt: String): Boolean {
    if (prompt.length !in 1..12_000) return false
    val text = Normalizer.normalize(prompt, Normalizer.Form.NFKC).replace(Regex("\\s+"), "")
    return !calendarCreationRefusal.containsMatchIn(text) && travelScheduleCommand.containsMatchIn(text)
}

internal data class CalendarEvent(
    val title: String,
    val startMillis: Long,
    val endMillis: Long,
    val timeZone: String,
    val location: String,
    val description: String,
)

internal data class CalendarAppointmentDraft(
    val title: String = "予定",
    val startDate: String = "",
    val startTime: String = "",
    val endDate: String = "",
    val endTime: String = "",
    val timeZone: String = ZoneId.systemDefault().id,
    val location: String = "",
    val description: String = "",
    val notes: List<String> = emptyList(),
    val facilityName: String = "",
    val facilityCandidates: List<String> = emptyList(),
    val facilityReviewRequired: Boolean = false,
    val facilityNameConfirmed: Boolean = true,
    val facilityTitleDerived: Boolean = false,
    val facilityLocationDerived: Boolean = false,
) {
    fun withFacilityName(value: String): CalendarAppointmentDraft = copy(
        facilityName = value,
        title = if (facilityTitleDerived) value.takeIf(String::isNotBlank)?.let { "診察（$it）" } ?: "診察" else title,
        location = if (facilityLocationDerived) value else location,
        facilityNameConfirmed = !facilityReviewRequired,
    )

    fun event(): CalendarEvent {
        require(!facilityReviewRequired || (facilityNameConfirmed && facilityName.isNotBlank())) {
            "医療機関名を元画像と照合して、確認欄にチェックしてください。"
        }
        require(listOf(facilityName, title, location).none(::hasKnownCalendarFacilityTypo)) {
            "医療機関名に読み取り違いが残っています。元画像の「井上眼科クリニック」とタイトル・場所を照合してください。"
        }
        require(title.isNotBlank() && title.length <= 200) { "タイトルを1〜200文字で入力してください。" }
        val start = dateTime(startDate, startTime)
        val end = dateTime(endDate, endTime)
        val zone = try { ZoneId.of(timeZone.trim()) } catch (_: Exception) {
            throw IllegalArgumentException("タイムゾーンを確認してください（例: Asia/Tokyo）。")
        }
        // atZone alone silently repairs nonexistent times and chooses an offset for overlaps.
        require(zone.rules.getValidOffsets(start).size == 1 && zone.rules.getValidOffsets(end).size == 1) {
            "夏時間の切り替えで日時が曖昧です。日時かタイムゾーンを変更してください。"
        }
        val startMillis = start.atZone(zone).toInstant().toEpochMilli()
        val endMillis = end.atZone(zone).toInstant().toEpochMilli()
        require(endMillis > startMillis) { "終了日時を開始日時より後にしてください。日をまたぐ場合は終了日も変更してください。" }
        require(location.length <= 1000 && description.length <= 8000) { "場所またはメモが長すぎます。" }
        return CalendarEvent(title.trim(), startMillis, endMillis, zone.id, location.trim(), description.trim())
    }

    private fun dateTime(date: String, time: String): LocalDateTime {
        require(Regex("\\d{4}-\\d{2}-\\d{2}").matches(date.trim()) && Regex("\\d{2}:\\d{2}").matches(time.trim())) {
            "日付は2026-12-19、時刻は09:30の形式で開始・終了を入力してください。"
        }
        return try {
            LocalDate.parse(date.trim()).atTime(LocalTime.parse(time.trim()))
        } catch (_: Exception) { throw IllegalArgumentException("実在する日付・時刻を入力してください。") }
    }
}

/** Conservative extraction for a single timed appointment. Missing/ambiguous fields stay editable. */
internal fun calendarAppointmentDraft(prompt: String, recognizedText: String = "", clock: Clock = Clock.systemDefaultZone(), enlargedFacilityText: String = ""): CalendarAppointmentDraft {
    val text = Normalizer.normalize("$prompt\n$recognizedText", Normalizer.Form.NFKC)
        .replace('\r', '\n').take(32_000)
    val today = LocalDate.now(clock)
    val notes = mutableListOf<String>()
    val dates = mutableListOf<LocalDate>()
    val datedRanges = mutableListOf<IntRange>()
    var invalidDate = false
    val fullDates = listOf(
        Regex("(?<![0-9])(\\d{4})\\s*年\\s*(\\d{1,2})\\s*月\\s*(\\d{1,2})\\s*日"),
        Regex("(?<![0-9])(\\d{4})[-/.](\\d{1,2})[-/.](\\d{1,2})(?![0-9])"),
    )
    fullDates.forEach { pattern -> pattern.findAll(text).forEach { match ->
        datedRanges += match.range
        try { dates += LocalDate.of(match.groupValues[1].toInt(), match.groupValues[2].toInt(), match.groupValues[3].toInt()) }
        catch (_: Exception) { invalidDate = true }
    } }
    val shortDates = listOf(Regex("(?<![0-9])(\\d{1,2})\\s*月\\s*(\\d{1,2})\\s*日"), Regex("(?<![0-9/])(\\d{1,2})/(\\d{1,2})(?![0-9/])"))
    shortDates.forEach { pattern -> pattern.findAll(text).filter { match -> datedRanges.none { match.range.first in it } }.forEach { match ->
        datedRanges += match.range
        try {
            val month = match.groupValues[1].toInt()
            val day = match.groupValues[2].toInt()
            val date = LocalDate.of(today.year, month, day).let { if (it < today) it.plusYears(1) else it }
            dates += date
            notes += "年の指定がない日付を${date.year}年として読み取りました。確認してください。"
        } catch (_: Exception) { invalidDate = true }
    } }
    Regex("明後日|あさって|明日|あした|今日|きょう|(?i)\\b(?:today|tomorrow)\\b").findAll(text).forEach {
        dates += today.plusDays(when (it.value.lowercase()) { "明後日", "あさって" -> 2; "明日", "あした", "tomorrow" -> 1; else -> 0 })
    }
    // Bare day numbers belong to the user's command, never unrelated OCR prose.
    val promptLength = Normalizer.normalize(prompt, Normalizer.Form.NFKC).replace('\r', '\n').length.coerceAtMost(text.length)
    val bareDay = Regex("(?<![0-9])([0-9]{1,2})\\s*日(?!\\s*(?:間|後|前|分|以内|以上|以下|おき|置き|目|程度|ほど|ごろ|頃))")
    bareDay.findAll(text).filter { match -> match.range.first < promptLength && datedRanges.none { match.range.first in it } }.forEach { match ->
        try {
            val before = text.substring(0, match.range.first)
            if (Regex("毎月\\s*(?:の\\s*)?$").containsMatchIn(before)) {
                invalidDate = true
                notes += "毎月の繰り返し登録には対応していません。単発の年月日を指定してください。"
            } else {
                val resolved = resolveCalendarDayOfMonth(match.groupValues[1].toInt(), today, text.take(promptLength))
                dates += resolved.date
                if (resolved.inferredMonth) notes += "月の指定がないため、${resolved.date.year}年${resolved.date.monthValue}月${resolved.date.dayOfMonth}日として読み取りました。確認してください。"
            }
        } catch (_: Exception) { invalidDate = true }
    }
    val date = dates.distinct().singleOrNull()?.takeUnless { invalidDate }
    if (date == null) notes += if (dates.distinct().size > 1) "日付の候補が複数あります。開始日・終了日を指定してください。" else "日付を読み取れませんでした。入力してください。"

    val ranges = timeRange.findAll(text)
        .map { parseTime(it.groupValues[1]) to parseTime(it.groupValues[2]) }
        .distinct().toList()
    val times = ranges.singleOrNull()?.takeIf { it.first != null && it.second != null }
    val singleTime = if (ranges.isEmpty()) {
        timeToken.findAll(text).map { parseTime(it.value) }.distinct().singleOrNull()
    } else null
    if (times == null) notes += if (ranges.size > 1) "時間帯の候補が複数あります。開始・終了時刻を指定してください。" else "開始・終了時刻を確認して入力してください。終了時刻は自動で補いません。"

    fun field(labels: String): String? = Regex("(?<![\\p{L}\\p{N}])(?:$labels)\\s*[:：]\\s*([^\\n]+)").find(text)?.groupValues?.get(1)
        ?.trim()?.take(1000)?.takeIf { it.isNotBlank() }
    val facility = calendarFacilityNames(prompt, recognizedText, enlargedFacilityText)
    val clinic = facility.name.takeIf(String::isNotBlank)
    if (facility.candidates.size > 1) notes += "医療機関名の読み取り候補が一致しません。元画像と照合して選択・修正してください。"
    if (facility.corrected) notes += "医療機関名のOCR表記を補正しました。元画像の正式名称と照合してください。"
    val explicitLocation = field("場所|会場|所在地")
    val explicitTitle = field("タイトル|予定名|件名")?.take(200)
        ?: Regex("[「『]([^」』\\n]{1,100})[」』]").find(prompt)?.groupValues?.get(1)
    val location = explicitLocation ?: clinic.orEmpty()
    val travelTitle = if (isCalendarTravelScheduleRequest(prompt)) "移動時間" else null
    val title = explicitTitle
        ?: travelTitle
        ?: clinic?.let { "診察（$it）" }
        ?: (if (facility.candidates.isNotEmpty()) "診察" else null)
        ?: Regex("移動時間|移動|会議|打ち合わせ|打合せ|面談|診察|通院|歯医者|食事|面接|打合|ミーティング").find(text)?.value
        ?: "予定"
    val description = listOfNotNull(
        field("診察担当医師|担当医師|担当医|医師")?.let { "担当医師: $it" },
        field("受付場所|受付窓口")?.let { "受付場所: $it" },
        field("内容")?.let { "内容: $it" },
        field("メモ|備考")?.let { "メモ: $it" },
    ).joinToString("\n").take(8000)
    if (date != null && date < today) notes += "読み取った日付は過去の日付です。確認してください。"
    return CalendarAppointmentDraft(title, date?.toString().orEmpty(), (times?.first ?: singleTime)?.format(timeFormat).orEmpty(),
        date?.toString().orEmpty(), times?.second?.format(timeFormat).orEmpty(), clock.zone.id, location, description, notes.distinct(),
        facilityName = facility.name, facilityCandidates = facility.candidates,
        facilityTitleDerived = explicitTitle == null && travelTitle == null && facility.candidates.isNotEmpty(),
        facilityLocationDerived = explicitLocation == null && facility.candidates.isNotEmpty())
}

// Read whole digit runs so parseTime can reject malformed standalone times and range endpoints.
private const val TIME_SOURCE =
    "(?<![0-9])(?:(?:午前|午後)\\s*)?[0-9]++\\s*(?::\\s*[0-9]++|時(?:\\s*[0-9]++\\s*分?)?(?:\\s*半)?)(?![0-9])"
private val timeToken = Regex(TIME_SOURCE)
private val timeRange = Regex("($TIME_SOURCE)\\s*(?:[~〜～‐−－–—-]|から|至|(?i:to))\\s*($TIME_SOURCE)")
private val timeFormat = DateTimeFormatter.ofPattern("HH:mm")
private fun parseTime(value: String): LocalTime? {
    val match = Regex("^(午前|午後)?([0-9]{1,2})(?::([0-9]{2})|時(?:([0-9]{1,2})分?)?(半)?)$")
        .matchEntire(value.replace(Regex("\\s+"), "")) ?: return null
    var hour = match.groupValues[2].toInt()
    val marker = match.groupValues[1]
    if (marker.isNotEmpty()) {
        if (hour !in 1..12) return null
        hour = hour % 12 + if (marker == "午後") 12 else 0
    }
    val minute = if (match.groupValues[5].isNotEmpty()) 30 else (match.groupValues[3].ifEmpty { match.groupValues[4] }).toIntOrNull() ?: 0
    return try { LocalTime.of(hour, minute) } catch (_: Exception) { null }
}
