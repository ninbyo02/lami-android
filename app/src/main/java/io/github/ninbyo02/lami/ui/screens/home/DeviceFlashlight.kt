package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import io.github.ninbyo02.lami.laya.LayaDecision
import java.text.Normalizer
import kotlinx.coroutines.CancellationException

internal data class DeviceFlashlightCommand(val enabled: Boolean, val classifierText: String)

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

internal fun deviceFlashlightCommand(text: String): DeviceFlashlightCommand? {
    if (text.length !in 1..300) return null
    val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).trim()
        .trimEnd('。', '!', '！').trim()
        .replaceFirst(Regex("""^(?:ねえ[、, ]*)?(?:ラミィ|ラミー|ラミ|LAMI)[、, ]*""", RegexOption.IGNORE_CASE), "")
    val japanese = normalized.replace(Regex("""\s+"""), "")
    japaneseFlashlight.matchEntire(japanese)?.let { match ->
        val action = match.groupValues[2]
        return DeviceFlashlightCommand(Regex(lightOn, RegexOption.IGNORE_CASE).matches(action),
            match.groupValues[1] + "を" + action)
    }
    englishFlashlight.matchEntire(normalized.replace(Regex("""\s+"""), " "))?.let { match ->
        return DeviceFlashlightCommand(match.groupValues[1].equals("on", true), normalized)
    }
    return null
}

/** Laya is the only decision gate. No timeout, rejection or stale turn may reach hardware. */
internal suspend fun runDeviceFlashlight(
    command: DeviceFlashlightCommand,
    classify: suspend (String) -> LayaDecision?,
    isCurrent: () -> Boolean,
    setLight: (Boolean) -> String,
): String? {
    if (!isCurrent()) return null
    val decision = try {
        classify(command.classifierText)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
    if (!isCurrent()) return null
    return when (decision) {
        LayaDecision.DEVICE_ACTION -> setLight(command.enabled)
        null -> "端末上のLayaでライト操作を判定できませんでした。Layaの動作設定とモデルを確認してください。"
        else -> "Layaが端末のライト操作と判定しなかったため、実行していません。"
    }
}

/** A direct Android camera-service call; never opens a camera or captures an image. */
internal fun setDeviceFlashlight(context: Context, enabled: Boolean): String = try {
    val camera = context.getSystemService(CameraManager::class.java)
    val id = camera?.cameraIdList?.firstOrNull { candidate ->
        val characteristics = camera?.getCameraCharacteristics(candidate) ?: return@firstOrNull false
        characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
            characteristics.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
    }
    if (camera == null || id == null) {
        "端末の背面LEDライトを利用できません。操作していません。"
    } else {
        camera.setTorchMode(id, enabled)
        if (enabled) "スマホのLEDライトを点灯しました。" else "スマホのLEDライトを消灯しました。"
    }
} catch (_: SecurityException) {
    "端末のライトを操作する権限がありません。AndroidのLAMIの権限設定を確認してください。"
} catch (_: CameraAccessException) {
    "端末のLEDライトを操作できませんでした。カメラが使用中の場合は閉じて、もう一度お試しください。"
} catch (_: IllegalArgumentException) {
    "端末のLEDライトを操作できませんでした。対応するフラッシュがありません。"
} catch (_: RuntimeException) {
    "端末のLEDライトを操作できませんでした。"
}
