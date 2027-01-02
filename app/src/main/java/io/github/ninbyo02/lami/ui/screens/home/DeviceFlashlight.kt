package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper
import io.github.ninbyo02.lami.memory.PhoneLedObservation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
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

/** Camera service dispatch receipt is not a physical observation. */
internal data class FlashlightDispatch(val reply: String, val camera: CameraManager? = null, val id: String? = null)

/** A direct Android camera-service call; never opens a camera or captures an image. */
internal fun setDeviceFlashlight(context: Context, enabled: Boolean): FlashlightDispatch = try {
    val camera = context.getSystemService(CameraManager::class.java)
    val id = camera?.cameraIdList?.firstOrNull { candidate ->
        val characteristics = camera?.getCameraCharacteristics(candidate) ?: return@firstOrNull false
        characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
            characteristics.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
    }
    if (camera == null || id == null) {
        FlashlightDispatch("端末の背面LEDライトを利用できません。操作していません。")
    } else {
        camera.setTorchMode(id, enabled)
        FlashlightDispatch(if (enabled) "スマホのLEDライトを点灯しました。" else "スマホのLEDライトを消灯しました。", camera, id)
    }
} catch (_: SecurityException) {
    FlashlightDispatch("端末のライトを操作する権限がありません。AndroidのLAMIの権限設定を確認してください。")
} catch (_: CameraAccessException) {
    FlashlightDispatch("端末のLEDライトを操作できませんでした。カメラが使用中の場合は閉じて、もう一度お試しください。")
} catch (_: IllegalArgumentException) {
    FlashlightDispatch("端末のLEDライトを操作できませんでした。対応するフラッシュがありません。")
} catch (_: RuntimeException) {
    FlashlightDispatch("端末のLEDライトを操作できませんでした。")
}

/** After dispatch, independently read the current Android torch-service state via its callback.
 * The service may report unavailable or a different state. No retry, no camera, no inferred success.
 * The observation is not proof of physical light emission or exclusive causality.
 */
internal suspend fun observeDispatchedFlashlight(dispatch: FlashlightDispatch, expected: Boolean,
    isCurrent: () -> Boolean): PhoneLedObservation? {
    val camera = dispatch.camera ?: return null
    val id = dispatch.id ?: return null
    if (!isCurrent()) return null
    val result = CompletableDeferred<Boolean?>()
    val callback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            if (cameraId == id) result.complete(enabled)
        }
        override fun onTorchModeUnavailable(cameraId: String) {
            if (cameraId == id) result.complete(null)
        }
    }
    return try {
        camera.registerTorchCallback(callback, Handler(Looper.getMainLooper()))
        val actual = withTimeoutOrNull(750L) { result.await() }
        verifiedPhoneLedObservation(actual, expected, isCurrent())
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { null }
    finally { runCatching { camera.unregisterTorchCallback(callback) }; result.cancel() }
}

/** Evidence gate shared by Android observation and deterministic host fixtures. */
internal fun verifiedPhoneLedObservation(actual: Boolean?, expected: Boolean, current: Boolean): PhoneLedObservation? =
    if (current && actual == expected) PhoneLedObservation(expected) else null
