package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.infrared.PanasonicLightingOperation
import io.github.ninbyo02.lami.infrared.RemoteControlActionInfo
import io.github.ninbyo02.lami.infrared.RemoteControlDeviceInfo
import io.github.ninbyo02.lami.infrared.isDailyRemoteChatAction
import kotlin.math.roundToInt

// A calibration bound, not an assumed number of levels in the physical light.
internal const val MAX_LIGHTING_CALIBRATION_STEPS = 256
internal const val MIN_LIGHTING_PERCENT = 5

internal enum class LightingPercentSetup { START, FINISH, CANCEL, AUTO_START }
internal data class LightingPercentRequest(val percent: Int? = null, val setup: LightingPercentSetup? = null) {
    val valid: Boolean get() = (percent != null && percent in 0..100 && setup == null) || (percent == null && setup != null)
}

internal data class DirectLightingPercent(
    val deviceId: String, val revision: String, val channel: Int, val request: LightingPercentRequest,
)

/** Absolute percentages or the LED minimum; relative changes, prose and extra operations do not match. */
internal fun parseLightingPercentBody(body: String): LightingPercentRequest? {
    val setup = when (body) {
        "%設定を自動で始めて", "%設定を自動で行って", "パーセント設定を自動で始めて", "明るさを自動登録して" -> LightingPercentSetup.AUTO_START
        "%設定を始めて", "パーセント設定を始めて" -> LightingPercentSetup.START
        "%設定を完了して", "パーセント設定を完了して" -> LightingPercentSetup.FINISH
        "%設定を中止して", "パーセント設定を中止して" -> LightingPercentSetup.CANCEL
        else -> null
    }
    if (setup != null) return LightingPercentRequest(setup = setup)
    if (MINIMUM_COMMAND.matches(body)) return LightingPercentRequest(percent = MIN_LIGHTING_PERCENT)
    val match = PERCENT_COMMAND.matchEntire(body) ?: return null
    return LightingPercentRequest(percent = match.groupValues[1].toIntOrNull() ?: Int.MAX_VALUE)
}

private val PERCENT_COMMAND = Regex("(?:明るさを)?([+-]?[0-9]{1,6})(?:%|パーセント)にして")
private val MINIMUM_COMMAND = Regex("(?:明るさを)?(?:(?:最小|最低)にして|(?:一番|いちばん|1番|最も|もっとも)暗くして)|(?:最小|最低)の明るさにして")

internal fun lightingPercentAction(device: RemoteControlDeviceInfo, operation: PanasonicLightingOperation, channel: Int): RemoteControlActionInfo? =
    device.actions.singleOrNull { action ->
        channel in 1..3 && device.category == "照明" && isDailyRemoteChatAction(device, action) &&
            action.semantic.label == "${operation.label} / CH$channel" && action.id.isNotBlank() &&
            device.actions.count { it.id == action.id } == 1
    }

/** No fallback level count: intermediate percentages require a user-observed calibration. */
internal fun lightingPercentDimCount(percent: Int, calibratedSteps: Int): Int {
    require(percent in 1..100 && calibratedSteps in 1..MAX_LIGHTING_CALIBRATION_STEPS)
    return ((100 - percent.coerceAtLeast(MIN_LIGHTING_PERCENT)) * calibratedSteps.toDouble() /
        (100 - MIN_LIGHTING_PERCENT)).roundToInt().coerceIn(0, calibratedSteps)
}

internal data class LightingPercentProfile(
    val revision: String,
    val channel: Int,
    val calibratedSteps: Int? = null,
    val calibrationPresses: Int? = null,
    val pending: Boolean = false,
) {
    init {
        require(revision.isNotBlank() && channel in 1..3)
        require(calibratedSteps == null || calibratedSteps in 1..MAX_LIGHTING_CALIBRATION_STEPS)
        require(calibrationPresses == null || calibrationPresses in 0..MAX_LIGHTING_CALIBRATION_STEPS + 1)
        require(!pending || calibrationPresses != null)
    }
    fun withoutCalibration() = copy(calibrationPresses = null, pending = false)
}

internal interface LightingPercentStore {
    fun read(deviceId: String): LightingPercentProfile?
    /** Compare and commit synchronously before allowing a send or announcing saved calibration. */
    fun compareAndSet(deviceId: String, expected: LightingPercentProfile?, next: LightingPercentProfile?): Boolean
}

internal data class LightingCalibrationStep(val deviceId: String, val pending: LightingPercentProfile)

/** Counts only confirmed chat dimming sends. An uncertain/crashed step blocks finalization. */
internal class LightingPercentCalibration(private val store: LightingPercentStore?) {
    fun invalidate(deviceId: String) {
        val existing = store?.read(deviceId) ?: return
        if (existing.calibrationPresses != null) check(store.compareAndSet(deviceId, existing, existing.withoutCalibration())) {
            "照明の％設定が変わりました。設定を始め直してください。"
        }
    }

    fun beforeDimming(device: RemoteControlDeviceInfo, action: RemoteControlActionInfo): LightingCalibrationStep? {
        val previous = store?.read(device.id) ?: return null
        if (previous.calibrationPresses == null) return null
        if (previous.revision != device.revision || lightingPercentAction(device, PanasonicLightingOperation.DIMMER, previous.channel)?.id != action.id) {
            invalidate(device.id)
            return null
        }
        check(!previous.pending) { "前の調整結果が未確認です。『${device.name}の％設定を始めて』からやり直してください。" }
        check(previous.calibrationPresses < MAX_LIGHTING_CALIBRATION_STEPS + 1) { "調整回数が上限です。％設定を始め直してください。" }
        val pending = previous.copy(pending = true)
        check(store.compareAndSet(device.id, previous, pending)) { "照明の％設定を保存できませんでした。" }
        return LightingCalibrationStep(device.id, pending)
    }

    fun completed(step: LightingCalibrationStep): Int {
        val presses = checkNotNull(step.pending.calibrationPresses) + 1
        check(checkNotNull(store).compareAndSet(step.deviceId, step.pending, step.pending.copy(calibrationPresses = presses, pending = false))) {
            "送信しましたが、調整回数を保存できませんでした。％設定を始め直してください。"
        }
        return presses
    }
}

internal fun lightingPercentSetupHelp(name: String) =
    "％の換算には最初の設定が必要です。スマホを照明の光が届く場所へ固定し、『${name}の％設定を自動で始めて』と送ると、自動測定して登録します。手動で行う場合は『${name}の％設定を始めて』と送ってください。"

internal fun lightingPercentCalibrationHelp(name: String, count: Int) =
    "\n％設定中：暗くする信号を${count}回確認しました。\n『${name}を1つ暗くして』を1回ずつ送り、明るさが変わらなくなったら『${name}の％設定を完了して』と送ってください。最後の変化しなかった1回を除いて登録します。設定中は他のリモコンや操作を使わないでください。"
