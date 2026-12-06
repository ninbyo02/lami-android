package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.infrared.PanasonicLightingOperation
import io.github.ninbyo02.lami.infrared.RemoteControlActionInfo
import io.github.ninbyo02.lami.infrared.RemoteControlDeviceInfo
import io.github.ninbyo02.lami.infrared.isDailyRemoteChatAction
import java.text.Normalizer

internal const val MAX_LIGHTING_BRIGHTNESS_STEPS = 10

internal data class LightingBrightnessChange(val brighter: Boolean, val steps: Int) {
    val valid: Boolean get() = steps in 1..MAX_LIGHTING_BRIGHTNESS_STEPS
    val label: String get() = if (brighter) "明るくする" else "暗くする"
    val operation: PanasonicLightingOperation get() = if (brighter) PanasonicLightingOperation.BRIGHTER else PanasonicLightingOperation.DIMMER
}

internal data class DirectLightingBrightness(
    val deviceId: String, val revision: String, val actionId: String, val change: LightingBrightnessChange,
)

/** Exact relative commands only. A number outside the supported range is returned for an explicit no-send reply. */
internal fun parseLightingBrightnessBody(body: String): LightingBrightnessChange? {
    if (body.length > 100 || body.any(Char::isISOControl)) return null
    val text = Normalizer.normalize(body, Normalizer.Form.NFKC).replace(Regex("\\s+"), "")
    val direct = BRIGHTNESS_CHANGE.matchEntire(text)
    val level = BRIGHTNESS_LEVEL.matchEntire(text)
    val match = direct ?: level ?: return null
    val value = match.groupValues[1]
    val count = if (value.isEmpty()) 1 else value.toIntOrNull() ?: JAPANESE_STEPS[value] ?: Int.MAX_VALUE
    val brighter = match.groupValues[2] in listOf("明るく", "上げて")
    return LightingBrightnessChange(brighter, count)
}

internal fun verifiedBrightnessAction(device: RemoteControlDeviceInfo, action: RemoteControlActionInfo, change: LightingBrightnessChange): Boolean =
    isDailyRemoteChatAction(device, action) && device.category == "照明" &&
        (1..3).any { action.semantic.label == "${change.operation.label} / CH$it" }

private const val STEP_NUMBER = "([0-9]{1,6}|[〇零一二三四五六七八九十百]{1,6})"
private val BRIGHTNESS_CHANGE = Regex("(?:$STEP_NUMBER(?:つ|回|段階))?(明るく|暗く)して")
private val BRIGHTNESS_LEVEL = Regex("明るさを(?:$STEP_NUMBER(?:つ|回|段階))?(上げて|下げて)")
private val JAPANESE_STEPS = mapOf("〇" to 0, "零" to 0, "一" to 1, "二" to 2, "三" to 3, "四" to 4,
    "五" to 5, "六" to 6, "七" to 7, "八" to 8, "九" to 9, "十" to 10)
