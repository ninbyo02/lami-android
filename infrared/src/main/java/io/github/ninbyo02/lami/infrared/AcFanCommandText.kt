package io.github.ninbyo02.lami.infrared

/** Correct the observed だい -> 台 error only in a complete, addressed fan-setting request. */
fun correctAcFanCommandHomophones(text: String, acDeviceNames: List<String> = emptyList()): String {
    if (text.length !in 1..300 || '台' !in text || text.any(Char::isISOControl)) return text
    val start = AC_VOCATIVE.find(text)?.range?.last?.plus(1) ?: 0
    val target = (acDeviceNames + "エアコン").filter { it.isNotBlank() && text.startsWith(it, start) }
        .maxByOrNull(String::length) ?: return text
    val clauseStart = start + target.length
    val clause = text.substring(clauseStart)
    val corrected = correctAcFanClauseHomophones(clause)
    return if (corrected == clause) text else text.replaceRange(clauseStart, text.length, corrected)
}

/** The caller must already have resolved an air conditioner; never apply this to arbitrary prose. */
fun correctAcFanClauseHomophones(clause: String): String {
    val match = LARGE_FAN_HOMOPHONE.matchEntire(clause) ?: return clause
    val position = checkNotNull(match.groups[1]).range
    return clause.replaceRange(position, "大")
}

private val AC_VOCATIVE = Regex("^\\s*(?:(?:ラミィ|ラミー|らみぃ|らみー|ラミ|らみ|lami)[、,:：]?\\s*)?", RegexOption.IGNORE_CASE)
private val LARGE_FAN_HOMOPHONE = Regex(
    "\\s*(?:の|を)?\\s*(?:風の強さ|風量|風力|風速|風|ファン)(?:\\s*(?:を|は))?\\s*(台)\\s*" +
        "に(?:設定して|変更して|変えて|切り替えて|しておいて|しといて|して)" +
        "(?:ください|下さい|お願いします|お願い)?[。!！]*\\s*",
)
