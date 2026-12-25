package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import io.github.ninbyo02.lami.laya.LayaDecision
import io.github.ninbyo02.lami.laya.*
import kotlinx.coroutines.CancellationException

internal typealias DeviceFlashlightCommand = io.github.ninbyo02.lami.laya.DeviceFlashlightCommand

internal fun deviceFlashlightCommand(text: String): DeviceFlashlightCommand? =
    parsePhoneFlashlightCommand(text)

private fun flashlightProposal(command: DeviceFlashlightCommand) = LayaDeviceProposal(
    command.original,
    if (command.enabled) LayaDeviceCapability.PHONE_LED_ON else LayaDeviceCapability.PHONE_LED_OFF,
    LayaDeviceTarget(LayaDeviceKind.PHONE, "this-device", "android-torch/v1"),
)

/** Laya is the only decision gate. No timeout, rejection or stale turn may reach hardware. */
internal suspend fun runDeviceFlashlight(
    command: DeviceFlashlightCommand,
    classify: suspend (String) -> LayaDecision?,
    isCurrent: () -> Boolean,
    setLight: (Boolean) -> String,
): String? {
    val proposal = flashlightProposal(command)
    if (!LayaDeviceGate.allowsDirect(proposal, deviceFlashlightCommand(command.original)?.takeIf { it == command }?.let(::flashlightProposal), isCurrent)) return null
    val decision = try {
        classify(command.classifierText)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
    if (!LayaDeviceGate.allowsDirect(proposal, deviceFlashlightCommand(command.original)?.takeIf { it == command }?.let(::flashlightProposal), isCurrent)) return null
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
