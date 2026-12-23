package io.github.ninbyo02.lami.skills.calendar

import java.text.Normalizer

private fun normalizeSpeechCommand(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC)
    .trim().replace(Regex("[\\s、。！？!?]+"), "")

private val detailFollowUp = Regex("(?:(?:この|さっきの|先ほどの)?予定の)?(?:詳細|件名|場所(?:と|や|・)メモ|メモ(?:と|や|・)場所|場所|メモ|全部)(?:を|も|まで)?(?:声で)?(?:読み上げて|読んで)(?:ください|ね)?")
private val detailRequest = Regex("(?:詳細|件名|場所|メモ|全部|すべて).{0,20}(?:読み上げて|読んで)(?:ください|ね)?$")
private val speechRefusal = Regex("読まない|読み上げない|しないで|しなくて|不要|キャンセル|取り消|やめて|方法|使い方")

internal fun isCalendarSpeechFollowUp(text: String): Boolean = detailFollowUp.matches(normalizeSpeechCommand(text))

internal fun requestsCalendarSpeechDetails(text: String): Boolean {
    val normalized = normalizeSpeechCommand(text)
    return !speechRefusal.containsMatchIn(normalized) && detailRequest.containsMatchIn(normalized)
}

internal enum class CalendarSpeechConfirmationAnswer { ALLOW, CANCEL, OTHER }

internal fun calendarSpeechConfirmationAnswer(text: String): CalendarSpeechConfirmationAnswer =
    when (normalizeSpeechCommand(text)) {
        "はい", "うん", "いいよ", "お願いします", "読み上げて", "はい読み上げて", "読んで", "はいお願いします" ->
            CalendarSpeechConfirmationAnswer.ALLOW
        "いいえ", "いや", "キャンセル", "やめて", "読み上げないで", "読まないで", "大丈夫です" ->
            CalendarSpeechConfirmationAnswer.CANCEL
        else -> CalendarSpeechConfirmationAnswer.OTHER
    }
