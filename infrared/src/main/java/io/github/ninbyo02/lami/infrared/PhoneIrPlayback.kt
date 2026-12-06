package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoPlaybackProtocol
import io.github.ninbyo02.remotest.RemoSignal
import io.github.ninbyo02.remotest.RemoSignalPlayback

/**
 * Builds a phone-compatible playback copy without changing the learned signal.
 *
 * Verified Sony SIRC uses a nominal 40 kHz carrier. Remo's measured carrier may differ, so use
 * that nominal carrier only after waveform recognition and only when this phone supports it.
 * Unknown protocols keep their measured carrier unless the user explicitly chooses another.
 * Source: SONY_KHZ = 40 in IRProtocol.h, used by SonyProtocolConstants in ir_Sony.hpp.
 * https://github.com/Arduino-IRremote/Arduino-IRremote/blob/master/src/IRProtocol.h
 * https://github.com/Arduino-IRremote/Arduino-IRremote/blob/master/src/ir_Sony.hpp
 */
@Throws(PhoneIrException::class)
fun phonePlaybackSignal(action: IrRemoteAction, capabilities: PhoneIrCapabilities): RemoSignal {
    val analysis = RemoSignalPlayback.analyze(action.signal)
    val waveform = if (action.playbackMode == IrPlaybackMode.SHORT_PRESS) analysis.signal else action.signal
    val override = action.transmitFrequencyKhz
    if (override != null && override !in 30..80) {
        throw PhoneIrException("送信周波数は 30〜80 kHz で指定してください。")
    }
    val carrier = override ?: if (
        analysis.protocol == RemoPlaybackProtocol.SONY_SIRC &&
        capabilities.carrierRangesHz.any { 40_000 in it }
    ) 40 else waveform.frequencyKhz
    val selected = waveform.copy(freq = carrier)
    val prepared = try {
        preparePhoneIrTransmission(selected, capabilities)
    } catch (error: PhoneIrException) {
        // Add a useful next step only for a valid emitter with known, unsupported carrier ranges.
        // Service failures, invalid timings and oversized captures keep their precise errors.
        val unsupportedCarrier = capabilities.hasEmitter && capabilities.problem == null &&
            capabilities.carrierRangesHz.isNotEmpty() &&
            capabilities.carrierRangesHz.all { it.first > 0 && !it.isEmpty() } &&
            capabilities.carrierRangesHz.none { carrier * 1_000 in it }
        if (unsupportedCarrier) {
            val compatible = canOfferPanasonicLightingCompatibility(action.signal, capabilities)
            val hint = if (compatible) " 送信設定と取得した操作内容を確認してください。Panasonic照明の全灯互換ボタン（試験用）を別登録する方法もあります。"
                else " ボタンの送信周波数を設定してください。"
            throw PhoneIrException(error.message.orEmpty() + hint, error)
        }
        throw error
    }
    return selected.copy(data = prepared.patternMicroseconds)
}
