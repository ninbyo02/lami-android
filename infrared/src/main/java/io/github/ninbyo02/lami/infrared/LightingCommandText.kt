package io.github.ninbyo02.lami.infrared

/** Only a complete lighting imperative is corrected; normal prose and device names are preserved. */
fun correctLightingCommandHomophones(text: String, lightingDeviceNames: List<String> = emptyList()): String {
    if (text.length !in 1..300 || "全頭" !in text || text.any(Char::isISOControl)) return text
    val start = LIGHTING_VOCATIVE.find(text)?.range?.last?.plus(1) ?: 0
    val target = (lightingDeviceNames + listOf("照明", "ライト", "電気"))
        .filter { it.isNotBlank() && text.startsWith("${it}を", start) }
        .maxByOrNull(String::length) ?: return text
    val operationStart = start + target.length + 1
    if (!FULL_ON_HOMOPHONE.matches(text.substring(operationStart))) return text
    return text.replaceRange(operationStart, operationStart + 2, "全灯")
}

/** The caller must already have selected a lighting device or resolved the clause's category. */
fun correctLightingButtonHomophones(phrase: String): String = when (phrase) {
    "全頭" -> "全灯"
    "全頭にして" -> "全灯にして"
    "全頭して" -> "全灯して"
    "全頭にしておいて" -> "全灯にしておいて"
    "全頭しておいて" -> "全灯しておいて"
    "全頭にしといて" -> "全灯にしといて"
    "全頭を押して" -> "全灯を押して"
    else -> phrase
}

private val LIGHTING_VOCATIVE = Regex("^\\s*(?:(?:ラミィ|ラミー|らみぃ|らみー|ラミ|らみ|lami)[、,:：]?\\s*)?", RegexOption.IGNORE_CASE)
private val FULL_ON_HOMOPHONE = Regex("全頭(?:にして|して)(?:ください|下さい)?[。!！、]*\\s*")
