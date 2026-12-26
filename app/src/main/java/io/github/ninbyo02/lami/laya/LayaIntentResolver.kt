package io.github.ninbyo02.lami.laya

import java.text.Normalizer
import java.util.Locale

/** A proposal is language evidence, never an execution permission or a model confidence score. */
internal enum class LayaIntentRule { LIGHT_ON_HOMOPHONE, LIGHT_ON_PARAPHRASE, LIGHT_OFF_PARAPHRASE,
    TV_ON_PARAPHRASE, TV_OFF_PARAPHRASE }

internal enum class LayaReadIntent { CALENDAR_WEEK, RUNTIME_STATUS }

internal data class LayaIntentTarget(val id: String, val name: String, val category: String, val revision: String)

internal sealed interface LayaApplianceIntent {
    data class Proposed(
        val original: String, val canonical: String, val target: LayaIntentTarget, val rule: LayaIntentRule,
    ) : LayaApplianceIntent
    data object NeedsTarget : LayaApplianceIntent
}

/**
 * Bounded, local, whole-utterance intent recovery. No fuzzy device matching, history, LLM,
 * network, state changes, or correction of numbers, times, negation and security commands.
 * A downstream typed adapter must independently resolve and validate each proposal.
 */
internal object LayaIntentResolver {
    private data class Rule(val category: String, val variants: Set<String>, val action: String, val id: LayaIntentRule)

    private val rules = listOf(
        Rule("照明", setOf("転倒して"), "点灯して", LayaIntentRule.LIGHT_ON_HOMOPHONE),
        Rule("照明", setOf("点灯させて", "明かりをつけて", "スイッチを入れて", "つけといて", "つけておいて"), "点灯して", LayaIntentRule.LIGHT_ON_PARAPHRASE),
        Rule("照明", setOf("消灯させて", "明かりを消して", "スイッチを切って", "消しといて", "消しておいて"), "消灯して", LayaIntentRule.LIGHT_OFF_PARAPHRASE),
        Rule("テレビ", setOf("電源を入れといて", "スイッチを入れて", "つけといて", "つけておいて"), "オンにして", LayaIntentRule.TV_ON_PARAPHRASE),
        Rule("テレビ", setOf("電源を切っといて", "スイッチを切って", "消しといて", "消しておいて"), "オフにして", LayaIntentRule.TV_OFF_PARAPHRASE),
    )

    private val calendarWeek = Regex("今週の(?:予定|予程|スケジュール)を(?:チェックして|確認して|各人して|チェック|確認)(?:ください|下さい|お願いします|お願い)?")
    private val polite = Regex("(?:ください|下さい|お願いします|お願い)$")
    private val address = Regex("^(?:ラミィ|ラミー|らみぃ|らみー|lami)[、,]")

    private fun normalized(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)

    private fun complete(text: String): String? {
        if (text.length !in 1..300 || text.any { it.isISOControl() || it in "「」『』“”‘’\"'`?？【】[]{}()" }) return null
        val value = normalized(text).trim().trimEnd('。', '!', '！').trim()
        // Normalize formatting only; retain internal spaces and punctuation (no joining clauses).
        return value.replaceFirst(address, "").trim()
    }

    fun appliance(text: String, targets: List<LayaIntentTarget>): LayaApplianceIntent? {
        val phrase = complete(text)?.replace(polite, "") ?: return null
        val genericCategories = mapOf("照明" to "照明", "電気" to "照明", "テレビ" to "テレビ")
        val targetNames = (genericCategories.keys + targets.map { it.name })
            .filter { it.isNotBlank() }.map(::normalized).distinct().sortedByDescending { it.length }
        for (name in targetNames) {
            val body = when {
                phrase.startsWith("${name}を") -> phrase.removePrefix("${name}を")
                phrase.startsWith("${name}の") -> phrase.removePrefix("${name}の").takeIf {
                    it.startsWith("電源を") || it.startsWith("スイッチを") || it.startsWith("明かりを")
                } ?: continue
                else -> continue
            }
            val matchedRules = rules.filter { body in it.variants }
            if (matchedRules.isEmpty()) continue
            val named = targets.filter { normalized(it.name) == name }
            val genericCategory = genericCategories[name]
            val candidates = if (genericCategory != null) {
                targets.filter { it.category == genericCategory || it in named }
            } else named
            val target = candidates.singleOrNull() ?: return LayaApplianceIntent.NeedsTarget
            // A stored name cannot change the meaning of a generic category, and an
            // unqualified "ライト" may refer to a household light or the phone LED.
            if ((genericCategory != null && target.category != genericCategory) || name == "ライト")
                return LayaApplianceIntent.NeedsTarget
            val rule = matchedRules.singleOrNull { it.category == target.category } ?: return null
            if (target.id.isBlank() || target.revision.isBlank() ||
                targets.count { it.id == target.id } != 1) return LayaApplianceIntent.NeedsTarget
            // Do not replace the target with a guessed name or infer a different operation.
            val canonicalName = genericCategory ?: target.name
            return LayaApplianceIntent.Proposed(text, "${canonicalName}を${rule.action}", target, rule.id)
        }
        return null
    }

    /** A bounded two-read plan, never a generic conjunction splitter or model-generated plan. */
    fun compoundReadOrder(text: String): List<LayaReadIntent>? {
        val phrase = complete(text)?.replace(polite, "") ?: return null
        val week = "(?:今週の(?:予定|予程|スケジュール))"
        val status = "(?:lamiの推論状態|ラミィの推論状態)"
        val read = "を(?:確認して|チェックして)"
        val then = "[、,](?:それから|次に)[、,]?"
        return when {
            Regex("$week$read$then$status$read").matches(phrase) ||
                Regex("$week" + "と" + "$status" + "を(?:確認して|確認|チェックして)").matches(phrase) ->
                listOf(LayaReadIntent.CALENDAR_WEEK, LayaReadIntent.RUNTIME_STATUS)
            Regex("$status$read$then$week$read").matches(phrase) ||
                Regex("$status" + "と" + "$week" + "を(?:確認して|確認|チェックして)").matches(phrase) ->
                listOf(LayaReadIntent.RUNTIME_STATUS, LayaReadIntent.CALENDAR_WEEK)
            else -> null
        }
    }

    /**
     * The two known read subjects were mentioned but the whole request is not a supported plan.
     * Do not silently submit the calendar half or pass a mixed/negated/quoted request to a model.
     * This is not a generic conjunction detector.
     */
    fun unsupportedCompoundRead(text: String): Boolean {
        if (text.length !in 1..12_000) return false
        val phrase = normalized(text)
        return Regex("(?:lami|ラミィ)の推論状態").containsMatchIn(phrase) &&
            Regex("今週の(?:予定|予程|スケジュール)").containsMatchIn(phrase) &&
            Regex("確認|チェック").containsMatchIn(phrase) && compoundReadOrder(text) == null
    }

    /** Only an explicitly requested, read-only current-week task can be recovered here. */
    fun calendarReadText(text: String): String {
        val phrase = complete(text) ?: return text
        return if (calendarWeek.matches(phrase)) "今週の予定を確認して" else text
    }
}
