package io.github.ninbyo02.lami.ui.screens.home

import java.text.Normalizer
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.ceil

internal const val LOCATION_PERMISSION_NEEDED = "位置情報の許可が必要"
internal const val LOCATION_DISABLED = "端末の位置情報がオフ"
internal const val MAX_CURRENT_LOCATION_AGE_MS = 120_000L
private const val LATITUDE_LABEL = "緯度："
private const val LONGITUDE_LABEL = "経度："
private val LOCATION_COORDINATE_LINES = Regex(
    """^$LATITUDE_LABEL(-?[0-9]{1,2}\.[0-9]{6})\r?\n$LONGITUDE_LABEL(-?[0-9]{1,3}\.[0-9]{6})$""",
    RegexOption.MULTILINE,
)

internal data class CurrentLocationReply(val message: String, val success: Boolean,
    val status: String = if (success) "取得済み" else "取得できませんでした")

internal data class CurrentLocationFix(val latitude: Double, val longitude: Double, val accuracyMeters: Float?,
    val capturedAtMs: Long, val ageMs: Long, val provider: String, val approximate: Boolean,
    val cached: Boolean = false, val elapsedRealtimeMs: Long? = null) {
    val usable: Boolean get() = latitude.isFinite() && longitude.isFinite() && latitude in -90.0..90.0 &&
        longitude in -180.0..180.0 && ageMs in 0..MAX_CURRENT_LOCATION_AGE_MS && capturedAtMs > 0 &&
        (accuracyMeters == null || accuracyMeters.isFinite() && accuracyMeters >= 0)
}

/** A precise network fix is still not a satellite GPS fix. */
internal fun acceptsCurrentLocationFix(fix: CurrentLocationFix, gpsOnly: Boolean): Boolean =
    fix.usable && (!gpsOnly || fix.provider == "gps" && !fix.approximate)

internal fun isGpsLocationRequest(text: String): Boolean {
    if (text.length !in 1..300) return false
    val phrase = normalizedLocationRequest(text).replace("gpsだけで", "gpsで").replace("gpsのみで", "gpsで")
    val gps = "(?:(?:android|スマホ|端末)の)?gps"
    if (Regex("^$gps").containsMatchIn(phrase) && isCurrentLocationRequest(phrase)) return true
    return Regex("^$gps(?:の)?(?:情報|位置情報|座標)?(?:を|も|は)?(?:教えて(?:ください|下さい)?|取得して(?:ください)?|" +
        "取得できますか|確認できますか|表示して(?:ください)?|知りたい(?:です)?|測位して(?:ください)?|で測位して(?:ください)?)$").matches(phrase)
}

private fun normalizedLocationRequest(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
    .replace("何処", "どこ").replace("何所", "どこ").replace("此処", "ここ").replace("出来", "でき")
    .replace(Regex("\\s+"), "").trimEnd('。', '、', '!', '?').removePrefix("ラミィ、").removePrefix("ラミィ,")

/** Whole user requests only. Quotations, other people, GPS explanations and mixed operations stay in chat. */
internal fun isCurrentLocationRequest(text: String): Boolean {
    if (text.length !in 1..300) return false
    val phrase = normalizedLocationRequest(text)
    val source = "(?:(?:(?:(?:android|スマホ|端末)の)?gps(?:情報)?|(?:android|スマホ|端末)(?:の位置情報)?)(?:の|で|から|を使って|を利用して|を使い)?)?"
    val subject = "(?:(?:私|わたし|自分)(?:の|は))?"
    val place = "(?:(?:今|いま|現在)(?:の)?(?:場所|位置|所在地)|現在地|今いる場所|今どこ|いまどこ|ここ(?:は)?どこ)"
    val request = "(?:(?:は|が|を|って)?(?:分かりますか|わかりますか|わかる|分かる|どこ(?:ですか|でしょうか|なの|かな)?|" +
        "教えて(?:ください|下さい)?|知りたい(?:です)?|確認して(?:ください)?|特定して(?:ください)?|調べて(?:ください)?|表示して(?:ください)?|" +
        "特定したい(?:です)?|確認できますか|取得できますか|特定できますか|取得して(?:ください)?|ですか|かな)|は)?"
    return Regex("^$source$subject$place$request$").matches(phrase) ||
        phrase in setOf("今どこにいる", "今どこにいますか", "私は今どこにいますか", "自分は今どこにいる", "現在地", "位置情報を教えて") ||
        Regex("^(?:whereami|whatismy(?:current)?location|(?:show|tellme)my(?:current)?location)[?!.]*$").matches(phrase)
}

internal fun currentLocationReply(fix: CurrentLocationFix, address: String?, zone: ZoneId = ZoneId.systemDefault()): CurrentLocationReply {
    if (!fix.usable) return CurrentLocationReply("新しい位置情報を取得できませんでした。端末の位置情報がオンか確認し、少し待ってもう一度お尋ねください。", false)
    val label = address?.replace(Regex("[\\r\\n\\t]+"), " ")?.trim()?.take(240)?.takeIf(String::isNotEmpty)
    val old = fix.cached || fix.ageMs > 15_000
    val message = buildString {
        if (label != null) append(if (old) "直近に取得した場所は、" else "現在地の目安は、").append(label).append("付近です。")
        else append(if (old) "直近の位置情報を取得しました。住所は確認できませんでした。" else "現在地の座標を取得しました。住所は確認できませんでした。")
        if (old) append("\n約${ceil(fix.ageMs / 1000.0).toLong().coerceAtLeast(1)}秒前の位置情報です。現在の場所とは異なる可能性があります。")
        if (fix.approximate) append("\nおおよその位置情報を使用しています。")
        append(fix.accuracyMeters?.let { "\n推定精度：半径約${ceil(it.toDouble()).toLong().coerceAtLeast(1)}メートル" } ?: "\n推定精度：不明")
        val time = DateTimeFormatter.ofPattern("yyyy年M月d日 H時m分s秒", Locale.JAPAN).withZone(zone)
        append("\n取得時刻：").append(time.format(Instant.ofEpochMilli(fix.capturedAtMs)))
        append('\n').append(LATITUDE_LABEL).append(String.format(Locale.ROOT, "%.6f", fix.latitude))
        append('\n').append(LONGITUDE_LABEL).append(String.format(Locale.ROOT, "%.6f", fix.longitude))
        append("\n測位：").append(when (fix.provider) { "gps" -> "GPS"; "fused" -> "Androidの統合位置情報"; "network" -> "Wi-Fi・基地局など"; else -> "Androidの位置情報" })
    }
    return CurrentLocationReply(message, true)
}

/** The coordinate lines are part of the saved location readout, including older cards. */
internal fun currentLocationMapQuery(message: String): String? {
    val (latitude, longitude) = LOCATION_COORDINATE_LINES.find(message)?.destructured ?: return null
    if (latitude.toDouble() !in -90.0..90.0 || longitude.toDouble() !in -180.0..180.0) return null
    return "$latitude,$longitude"
}

internal fun currentLocationSpeech(message: String): String = message.lineSequence()
    .takeWhile { !it.startsWith("取得時刻：") }
    .map { line ->
        // Display labels end on a bare unit. Give the voice a complete Japanese
        // sentence, retaining メートル so saved pronunciation rules still apply.
        val accuracy = Regex("^推定精度：半径約([0-9]+)メートル$").matchEntire(line)
        when {
            accuracy != null -> "推定精度は、半径およそ${accuracy.groupValues[1]}メートルです。"
            line == "推定精度：不明" -> "推定精度は不明です。"
            else -> line
        }
    }.joinToString("\n")
