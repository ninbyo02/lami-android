package io.github.ninbyo02.lami.laya

import java.text.Normalizer

internal data class DeviceFlashlightCommand(val enabled: Boolean, val classifierText: String, val original: String = classifierText)

// This is an argument/target validator, not an authorization decision. In particular,
// "ライト" on its own is ambiguous with registered household lighting.
private val phoneLight = """(?:(?:スマホ|スマートフォン|携帯電話|携帯|端末|本体)(?:本体)?(?:の)?(?:LEDライト|LEDフラッシュ|ライト|フラッシュライト|懐中電灯|フラッシュ)|懐中電灯|フラッシュライト)"""
private val lightOn = """(?:つけて|付けて|点けて|点灯(?:して|させて)|オン(?:にして|して)|ON(?:にして|して))"""
private val lightOff = """(?:消して|けして|切って|消灯(?:して|させて)|オフ(?:にして|して)|OFF(?:にして|して))"""
private val japaneseFlashlight = Regex(
    """^($phoneLight)(?:を)?($lightOn|$lightOff)(?:ください|下さい|お願いします|お願い)?$""",
    RegexOption.IGNORE_CASE,
)
private val englishFlashlight = Regex(
    """^(?:please )?(?:turn|switch) (on|off) (?:(?:my|the|this) )?(?:(?:phone|device)(?:'s)? )?(?:flashlight|torch)(?: please)?$""",
    RegexOption.IGNORE_CASE,
)

internal fun parsePhoneFlashlightCommand(text: String): DeviceFlashlightCommand? {
    if (text.length !in 1..300 || text.any(Char::isISOControl)) return null
    val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).trim()
        .trimEnd('。', '!', '！').trim()
        .replaceFirst(Regex("""^(?:ねえ[、, ]*)?(?:ラミィ|ラミー|ラミ|LAMI)[、, ]*""", RegexOption.IGNORE_CASE), "")
    val japanese = normalized.replace(Regex("""\s+"""), "")
    japaneseFlashlight.matchEntire(japanese)?.let { match ->
        val action = match.groupValues[2]
        return DeviceFlashlightCommand(Regex(lightOn, RegexOption.IGNORE_CASE).matches(action),
            match.groupValues[1] + "を" + action, text)
    }
    englishFlashlight.matchEntire(normalized.replace(Regex("""\s+"""), " "))?.let { match ->
        return DeviceFlashlightCommand(match.groupValues[1].equals("on", true), normalized, text)
    }
    return null
}

/** Initial PC adapter has exactly one explicitly configured target; never infer a machine name. */
internal fun isPcWakeCommand(text: String): Boolean {
    if (text.length !in 1..300 || text.any(Char::isISOControl)) return false
    val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).trim().trimEnd('。', '!', '！').trim()
        .replaceFirst(Regex("^(?:ねえ[、, ]*)?(?:ラミィ|ラミー|ラミ|LAMI)[、, ]*", RegexOption.IGNORE_CASE), "")
        .replace(Regex("\\s+"), "")
    return Regex("(?:PC|パソコン)(?:を(?:起動して|起こして|立ち上げて|電源を入れて)|の電源を(?:入れて|つけて|オンにして))(?:ください|下さい|お願いします|お願い)?",
        RegexOption.IGNORE_CASE).matches(normalized)
}
