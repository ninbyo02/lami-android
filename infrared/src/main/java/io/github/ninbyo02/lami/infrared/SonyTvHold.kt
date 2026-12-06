package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal

/** A pure plan: the caller starts and stops it only while the user explicitly holds the key. */
data class SonyTvHoldPlan(
    val initialSignal: RemoSignal,
    val repeatSignal: RemoSignal,
    val repeatPauseMillis: Long = 0L,
)

private val SONY_TV_CONTINUOUS_OPERATIONS = setOf(
    SonyTvOperation.VOLUME_UP,
    SonyTvOperation.VOLUME_DOWN,
    SonyTvOperation.CHANNEL_UP,
    SonyTvOperation.CHANNEL_DOWN,
    SonyTvOperation.UP,
    SonyTvOperation.DOWN,
    SonyTvOperation.LEFT,
    SonyTvOperation.RIGHT,
)

/**
 * Only exact, generated Sony keys have a known held-key cadence. Learned data, even a recognized
 * SIRC capture with the same command or display name, remains on its existing single-send path.
 * A frequency override that changes the compatible command's nominal carrier is also excluded.
 */
fun supportsSonyTvContinuousAction(action: IrRemoteAction): Boolean =
    continuousSonyTvOperation(action) != null

/**
 * Sony holds repeat the same command at 45 ms start-to-start periods. Keep the regular initial
 * three periods and then send one complete period at a time, allowing stop between each one.
 * Each period includes its trailing OFF time, so no extra scheduler pause is added. Android's
 * blocking transmit and OS scheduling can add latency; exact optical timing is not assumed.
 *
 * Sources: Arduino-IRremote's Sony constants and the Android synchronous transmit contract:
 * https://github.com/Arduino-IRremote/Arduino-IRremote/blob/master/src/ir_Sony.hpp
 * https://developer.android.com/reference/android/hardware/ConsumerIrManager#transmit(int,int[])
 *
 * Unsupported actions return null. A supported action with unavailable/invalid phone transmission
 * settings throws [PhoneIrException]. The function never sends infrared or changes saved data.
 */
@Throws(PhoneIrException::class)
fun sonyTvHoldPlan(action: IrRemoteAction, capabilities: PhoneIrCapabilities): SonyTvHoldPlan? {
    val operation = continuousSonyTvOperation(action) ?: return null
    val initial = phonePlaybackSignal(action, capabilities)
    val repeat = sonyTvRepeatSignal(operation)
    val preparedRepeat = preparePhoneIrTransmission(repeat, capabilities)
    return SonyTvHoldPlan(initial, repeat.copy(data = preparedRepeat.patternMicroseconds))
}

private fun continuousSonyTvOperation(action: IrRemoteAction): SonyTvOperation? {
    if (action.signalSource != IrSignalSource.SONY_TV_COMPATIBLE ||
        (action.transmitFrequencyKhz ?: action.signal.frequencyKhz) != 40) return null
    return identifySonyTvPreset(action.signal)?.takeIf { it in SONY_TV_CONTINUOUS_OPERATIONS }
}
