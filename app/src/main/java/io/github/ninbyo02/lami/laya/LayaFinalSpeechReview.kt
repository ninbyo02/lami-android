package io.github.ninbyo02.lami.laya

import java.text.Normalizer
import java.util.Locale

/** Final alternatives are ephemeral evidence, never a different command to execute. */
internal data class LayaAsrHypothesis(val text: String, val confidence: Float?)

/**
 * No scores are calibrated across recognizers. A disagreement among complete hypotheses
 * involving a supported operation asks for a fresh utterance; it never promotes rank 2.
 * Unknown-only speech stays on the ordinary route. This is not a capability resolver.
 */
internal object LayaFinalSpeechReview {
    const val MAX_HYPOTHESES = 3
    const val CLARIFICATION = "音声認識の候補で操作が一致しませんでした。機器名と操作をもう一度指定してください。操作は実行していません。"

    private val addressed = Regex("^(?:ラミィ|ラミー|らみぃ|らみー|lami)[、,]\\s*")
    private val polite = Regex("(?:ください|下さい|お願いします|お願い)$")
    private val category = Regex("(?:照明|電気|テレビ|スマホ|スマートフォン|懐中電灯|ライト|パソコン|pc|エアコン|扇風機|セサミ|sesame|ドア|玄関|鍵|カレンダー|予定)")
    private val action = Regex("^(?:電源を|スイッチを)?(?:点灯して|転倒して|点灯させて|つけて|点けて|付けて|つけといて|つけておいて|オンにして|onにして|入れて|入れといて|明かりをつけて)$")
    private val off = Regex("^(?:電源を|スイッチを)?(?:消灯して|消灯させて|消して|消しといて|消しておいて|オフにして|offにして|切って|切っといて|明かりを消して)$")
    private val full = Regex("^(?:全灯|全頭|全点灯)(?:に)?して$")
    private val start = Regex("^(?:起動して|起こして|立ち上げて)$")
    private val stop = Regex("^(?:停止して|止めて|シャットダウンして)$")
    private val unlock = Regex("^(?:解錠して|開けて|あけて)$")
    private val lock = Regex("^(?:施錠して|閉めて|しめて|かけて|掛けて)$")
    private val week = Regex("^今週の(?:予定|予程|スケジュール)を(?:チェックして|確認して|各人して|チェック|確認)$")

    private fun normalized(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT).trim().trimEnd('。', '!', '！').replaceFirst(addressed, "").trim().replace(polite, "")

    /** Exact full command shape; target spelling and action remain separate. No fuzzy target equivalence. */
    private fun signature(text: String): Pair<String, String>? {
        parsePhoneFlashlightCommand(text)?.let { return "this-device-phone-led" to if (it.enabled) "on" else "off" }
        if (text.length !in 1..300 || text.any { it.isISOControl() || it in "「」『』“”‘’\"'`?？【】[]{}()" }) return null
        if (isPcWakeCommand(text)) return "registered-pc" to "start"
        // Compare the whole ordered two-read plan, not a single subject or first clause.
        LayaIntentResolver.compoundReadOrder(text)?.let { order ->
            return "compound-read" to order.joinToString("|") { it.name }
        }
        val value = normalized(text)
        if (week.matches(value)) return "今週" to "calendar-read"
        if (value in setOf("はい", "いいえ", "いえ")) return "確認" to if (value == "はい") "yes" else "no"
        for (index in value.indices) {
            if (value[index] !in "をの") continue
            val target = value.substring(0, index)
            val command = value.substring(index + 1)
            if (target.isBlank() || target.length > 60 || !category.containsMatchIn(target) ||
                target.any { it in "、,。.!！" } || target.contains("と") ||
                value[index] == 'の' && !command.startsWith("電源を") && !command.startsWith("スイッチを") &&
                !command.startsWith("明かりを")) continue
            val operation = when {
                action.matches(command) -> "on"
                off.matches(command) -> "off"
                full.matches(command) -> "full"
                start.matches(command) -> "start"
                stop.matches(command) -> "stop"
                unlock.matches(command) -> "unlock"
                lock.matches(command) -> "lock"
                else -> continue
            }
            return target to operation
        }
        return null
    }

    /** Only the actually selected rank-1 complete hypothesis may be delivered. */
    fun requiresClarification(hypotheses: List<LayaAsrHypothesis>): Boolean {
        val texts = hypotheses.take(MAX_HYPOTHESES).map { it.text }.filter { it.isNotBlank() }
        if (texts.size < 2) return false
        val signatures = texts.map(::signature)
        // Do not treat a conversational affirmative with an unrelated hypothesis as an operation.
        if (signatures.filterNotNull().all { it.first == "確認" }) {
            return signatures.filterNotNull().distinct().size > 1
        }
        if (signatures.all { it == null }) return false
        return texts.indices.drop(1).any { i ->
            normalized(texts[i]) != normalized(texts.first()) &&
                (signatures[0] == null || signatures[i] != signatures[0])
        }
    }
}
