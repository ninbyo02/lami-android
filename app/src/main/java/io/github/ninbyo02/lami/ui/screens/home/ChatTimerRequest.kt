package io.github.ninbyo02.lami.ui.screens.home

import java.text.Normalizer
import java.util.Locale

internal sealed class ChatTimerRequest {
    data class Start(val durationMs: Long) : ChatTimerRequest()
    data class Reminder(val deadlineEpochMs: Long, val title: String) : ChatTimerRequest()
    data class Stop(val all: Boolean = false) : ChatTimerRequest()
    data class Status(val target: CountdownTarget = CountdownTarget.ALL, val lightingOperation: ScheduledLightingOperation? = null) : ChatTimerRequest()
    data class CancelLighting(val operation: ScheduledLightingOperation? = null, val deviceName: String? = null, val all: Boolean = false) : ChatTimerRequest()
    data class Invalid(val message: String) : ChatTimerRequest()
}

internal enum class CountdownTarget { ALL, TIMERS, LIGHTING }

internal const val MAX_CHAT_TIMER_MS = 24 * 60 * 60_000L
internal const val TIMER_NOTIFICATION_PERMISSION = "通知の許可が必要"
internal const val TIMER_ALARM_PERMISSION = "アラームの許可が必要"

/** Whole current commands only; questions, quotations and appliance actions cannot start a timer. */
internal fun chatTimerRequest(text: String, lightingNames: Collection<String> = emptyList(), nowMs: Long = System.currentTimeMillis()): ChatTimerRequest? {
    if (text.length !in 1..300) return null
    val body = Normalizer.normalize(text, Normalizer.Form.NFKC).replace(Regex("\\s+"), "")
        .trimEnd('。', '!', '！', '?', '？').removePrefix("ラミィ、").removePrefix("ラミィ,")
        .replace("タイマー、", "タイマー").replace("タイマー,", "タイマー")
        .replace("時間、", "時間").replace("分、", "分").replace("秒、", "秒")
    if (body.any { it in "「」『』\"`" }) return null
    val polite = body.replace(Regex("(?:ください|下さい|ね|お願いします|お願い)$"), "")
    lightingReservationCancellation(polite, lightingNames)?.let { return it }
    countdownQueryTarget(polite)?.let { target ->
        val operation = if (target != CountdownTarget.LIGHTING) null else when {
            "全灯" in polite || "全点灯" in polite -> ScheduledLightingOperation.FULL_ON
            "点灯" in polite || listOf("つくまで", "点くまで", "つけるまで").any { it in polite } -> ScheduledLightingOperation.ON
            "消灯" in polite || "消えるまで" in polite || "消すまで" in polite -> ScheduledLightingOperation.OFF
            else -> null
        }
        return ChatTimerRequest.Status(target, operation)
    }
    if (Regex("^タイマー(?:の音)?(?:を)?(?:止めて|とめて|停止して|キャンセルして|取り消して|解除して|消して)$").matches(polite))
        return ChatTimerRequest.Stop()
    if (Regex("^(?:全ての|すべての|全部の)タイマー(?:を)?(?:止めて|停止して|キャンセルして|取り消して)$").matches(polite) ||
        Regex("^タイマー(?:を)?(?:全て|すべて|全部)(?:止めて|停止して|キャンセルして|取り消して)$").matches(polite))
        return ChatTimerRequest.Stop(all = true)
    val quantity = "(?:[0-9]+|[〇零一二三四五六七八九十百千]+)(?:時間半|時間|分|秒)"
    val duration = "((?:$quantity){1,3})"
    val forms = listOf(
        Regex("^$duration(?:間)?(?:を)?(?:測って|計って|はかって|計測して|測定して)$"),
        Regex("^$duration(?:の)?タイマー(?:を)?(?:設定して|セットして|開始して|スタートして|かけて)?$"),
        Regex("^タイマー(?:を|は)?$duration(?:にして|に設定して|で設定して|にセットして|でセットして|設定して|セットして|開始して|スタートして|で|に)?$"),
        Regex("^${duration}後(?:に)?(?:知らせて|教えて|通知して|リマインドして)$"),
    )
    val amount = forms.firstNotNullOfOrNull { it.matchEntire(polite)?.groupValues?.get(1) }
    if (amount != null) {
        val ms = parseTimerDuration(amount)
        return if (ms != null) ChatTimerRequest.Start(ms) else ChatTimerRequest.Invalid("タイマーは1秒〜24時間で指定してください。開始していません。")
    }
    if (!text.trimEnd().endsWith("?") && !text.trimEnd().endsWith("？")) {
        chatReminderRequest(polite, nowMs)?.let { return it }
    }
    val framedTimer = polite.startsWith("タイマー") || Regex("^[+−-]?[0-9〇零一二三四五六七八九十百千].*(?:時間|分|秒)(?:の)?タイマー").containsMatchIn(polite)
    val explicit = (framedTimer && (polite.endsWith("タイマー") ||
        Regex("(?:設定して|セットして|開始して|かけて|にして)$").containsMatchIn(polite))) ||
        Regex("(?:測って|計って|はかって|計測して|測定して)$").containsMatchIn(polite) && Regex("^[+−-]?[0-9〇零一二三四五六七八九十百千].*(?:時間|分|秒)").containsMatchIn(polite)
    return if (explicit) ChatTimerRequest.Invalid("タイマーは開始していません。『40分測って』『1時間20分のタイマー』のように時間を1つ指定してください。") else null
}

private fun lightingReservationCancellation(value: String, names: Collection<String>): ChatTimerRequest.CancelLighting? {
    val ending = Regex("^(.*?)(?:を)?(全部|全て|すべて)?(?:止めて|とめて|停止(?:して)?|キャンセル(?:して)?|取り消して|取消して|解除(?:して)?|消して)$")
        .matchEntire(value) ?: return null
    val head = ending.groupValues[1]
    val allPrefix = Regex("^(?:全部|全て|すべて)の?").find(head)
    val subject = if (allPrefix != null) head.substring(allPrefix.range.last + 1) else head
    val target = Regex("^(.*?)(?:の)?(点灯|全灯|全点灯|消灯)?(?:の)?(予約|タイマー)$").matchEntire(subject) ?: return null
    val name = target.groupValues[1].removeSuffix("の")
    val operation = when (target.groupValues[2]) {
        "点灯" -> ScheduledLightingOperation.ON
        "全灯", "全点灯" -> ScheduledLightingOperation.FULL_ON
        "消灯" -> ScheduledLightingOperation.OFF
        else -> null
    }
    val aliases = setOf("照明", "電気", "ライト")
    val knownNames = names.map { Normalizer.normalize(it, Normalizer.Form.NFKC).replace(Regex("\\s+"), "") }
    if (name.isNotEmpty() && name !in aliases && name !in knownNames) return null
    if (name.isEmpty() && operation == null && target.groupValues[3] == "タイマー") return null
    return ChatTimerRequest.CancelLighting(operation, name.takeUnless { it.isEmpty() || it in aliases },
        allPrefix != null || ending.groupValues[2].isNotEmpty())
}

private val TIMER_STATUS_PHRASES = setOf("タイマー", "タイマーの状態", "タイマーの状態は", "タイマーの状況", "タイマーを確認して", "タイマー一覧", "タイマーの一覧を見せて",
    "タイマーはまだ動いてる", "タイマーは動いていますか", "タイマーは終わった", "タイマーは終わりましたか",
    "タイマーの残り時間", "タイマーの残り時間は", "タイマーの残り時間を教えて", "タイマーあと何分", "タイマーはあと何分", "あと何分", "残り何分", "残り時間は")

private fun countdownQueryTarget(value: String): CountdownTarget? {
    val question = value.replace(Regex("(?:ですか|でしょうか)$"), "")
    fun remaining(text: String) = text in setOf("残り時間", "残り時間は", "残り時間を教えて", "あとどれくらい", "あとどのくらい") ||
        Regex("^(?:あと|後|残り)何(?:分|秒|時間)(?:くらい|ぐらい|ある|ありますか|か)?$").matches(text)
    if (remaining(question)) return CountdownTarget.ALL
    if (value in TIMER_STATUS_PHRASES || question in TIMER_STATUS_PHRASES ||
        remaining(question.removePrefix("タイマーの").removePrefix("タイマーは").removePrefix("タイマー"))) return CountdownTarget.TIMERS
    val lightingPrefix = Regex("^(?:(?:照明|電気|ライト)(?:が(?:消える|つく|点く)まで|を(?:消す|つける)まで|の(?:消灯|点灯|全灯)(?:まで|予約の|予約は|予約|の)?|のタイマーの|のタイマー|の予約の|の予約は|の予約|は|の)|(?:消灯|点灯|全灯)(?:予約の|予約は|まで|予約|の|は))")
    val tail = lightingPrefix.find(question)?.let { question.substring(it.range.last + 1) } ?: return null
    return CountdownTarget.LIGHTING.takeIf { remaining(tail) || remaining("あと$tail") || tail in setOf("いつ", "いつ消える", "状態", "状態は", "確認して") }
}

internal fun parseTimerDuration(value: String): Long? {
    val expanded = value.replace("時間半", "時間30分")
    val parts = Regex("([0-9]+|[〇零一二三四五六七八九十百千]+)(時間|分|秒)").findAll(expanded).toList()
    if (parts.joinToString("") { it.value } != expanded) return null
    var previous = 4
    var total = 0L
    for (part in parts) {
        val (rank, millis) = when (part.groupValues[2]) { "時間" -> 3 to 3_600_000L; "分" -> 2 to 60_000L; else -> 1 to 1000L }
        if (rank >= previous) return null
        previous = rank
        val number = timerNumber(part.groupValues[1]) ?: return null
        if (number > MAX_CHAT_TIMER_MS / millis) return null
        total += number * millis
        if (total > MAX_CHAT_TIMER_MS) return null
    }
    return total.takeIf { it in 1000..MAX_CHAT_TIMER_MS }
}

internal fun timerNumber(value: String): Long? {
    value.toLongOrNull()?.let { return it }
    val digits = "〇一二三四五六七八九"
    if (value.length == 1 && (value[0] in digits || value == "零")) return digits.indexOf(value[0]).coerceAtLeast(0).toLong()
    if (value.any { it == '〇' || it == '零' }) return value.map {
        if (it == '零') '0' else digits.indexOf(it).takeIf { d -> d >= 0 }?.digitToChar() ?: return null
    }.joinToString("").toLongOrNull()
    var total = 0L; var pending = 0L; var previous = 10_000L
    for (char in value) {
        val digit = digits.indexOf(char)
        if (digit > 0) { if (pending != 0L) return null; pending = digit.toLong() }
        else {
            val unit = when (char) { '千' -> 1000L; '百' -> 100L; '十' -> 10L; else -> return null }
            if (unit >= previous) return null
            total += (pending.takeIf { it > 0 } ?: 1) * unit; pending = 0; previous = unit
        }
    }
    return total + pending
}

internal fun chatTimerDurationLabel(millis: Long): String {
    val seconds = (millis / 1000).coerceAtLeast(1)
    return buildString {
        if (seconds >= 3600) append("${seconds / 3600}時間")
        if (seconds / 60 % 60 > 0) append("${seconds / 60 % 60}分")
        if (seconds % 60 > 0) append("${seconds % 60}秒")
    }
}

internal fun chatTimerCountdown(millis: Long): String {
    val seconds = ((millis.coerceAtLeast(0) + 999) / 1000)
    return if (seconds >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
    else String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
}

/** Wake at the next displayed second boundary; delayed frames always recompute from the deadline. */
internal fun countdownTickDelayMs(millis: Long): Long = if (millis > 0) (millis - 1) % 1000 + 1 else 1000

internal fun countdownRemainingLabel(millis: Long): String = chatTimerDurationLabel(
    ((millis.coerceAtLeast(0) + 999) / 1000 * 1000).coerceAtLeast(1000))
