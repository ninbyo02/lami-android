package io.github.ninbyo02.lami.skills.calendar

import java.text.Normalizer

internal data class CalendarFacilityNames(val name: String, val candidates: List<String>, val corrected: Boolean)

/** Exact, source-verified OCR aliases only. Similar surnames are never guessed. */
private const val OCHANOMIZU_CLINIC = "お茶の水・井上眼科クリニック"
private val verifiedClinicAliases = setOf(
    "お茶の水・井上眼科料クリニック", "お茶の水井上眼科料クリニック", "お茶の水井上眼科クリニック",
)
private val clinicLabel = Regex("(?:医療機関名|病院名|医院名|クリニック名)[ \\t　]*[:：][ \\t　]*([^\\n]{3,100}?(?:クリニック|病院|医院))(?=$|[ \\t　、。])")
private val clinicLabelValue = Regex("(?:医療機関名|病院名|医院名|クリニック名)[ \\t　]*[:：][ \\t　]*([^\\n]{1,100})")
private val clinicEnding = Regex("(?:クリニック|病院|医院|診療所|医療センター|眼科)$")
private val japaneseSpaces = Regex("(?<=[\\p{sc=Han}\\p{sc=Hiragana}\\p{sc=Katakana}・])[ \\t　]+(?=[\\p{sc=Han}\\p{sc=Hiragana}\\p{sc=Katakana}・])")

internal fun canonicalCalendarFacilityName(raw: String): String {
    val normalized = Normalizer.normalize(raw, Normalizer.Form.NFKC).trim()
        .replace('·', '・').replace('∙', '・')
    val name = japaneseSpaces.replace(normalized, "")
    return if (name in verifiedClinicAliases) OCHANOMIZU_CLINIC else name
}

internal fun hasKnownCalendarFacilityTypo(text: String): Boolean {
    val normalized = japaneseSpaces.replace(Normalizer.normalize(text, Normalizer.Form.NFKC)
        .replace('·', '・').replace('∙', '・'), "")
    return verifiedClinicAliases.filter { "眼科料" in it }.any(normalized::contains)
}

internal fun calendarFacilityCandidates(text: String): List<String> {
    val source = Normalizer.normalize(text, Normalizer.Form.NFKC).replace('\r', '\n')
    val labelled = clinicLabelValue.findAll(source).map { match ->
        // Explicit labels also support names such as さくら眼科 and English names.
        clinicLabel.find(match.value)?.groupValues?.get(1)?.trim() ?: match.groupValues[1].trim()
    }.toList()
    val lines = source.lineSequence().map { it.trim().trimStart('●', '•', '・', '·', '∙', '*', '-', '◆', ' ') }
        .filter { it.length in 3..100 && it !in setOf("クリニック", "眼科クリニック") && clinicEnding.containsMatchIn(it) && !isCalendarScheduleRequest(it) }
        .map { line -> clinicLabel.find(line)?.groupValues?.get(1) ?: clinicLabelValue.find(line)?.groupValues?.get(1) ?: line }.toList()
    return (labelled + lines).distinct()
}

internal fun calendarFacilityNames(prompt: String, recognized: String, enlarged: String = ""): CalendarFacilityNames {
    val explicit = calendarFacilityCandidates(prompt)
    val raw = if (explicit.isNotEmpty()) explicit else calendarFacilityCandidates(enlarged) + calendarFacilityCandidates(recognized)
    val candidates = raw.map(::canonicalCalendarFacilityName).distinct()
    // If the two OCR views disagree, leave the name blank for a deliberate choice.
    return CalendarFacilityNames(candidates.singleOrNull().orEmpty(), candidates, raw.any { canonicalCalendarFacilityName(it) != it.trim() })
}
