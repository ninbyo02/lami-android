package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal
import java.util.Locale

/**
 * A display-only clarification for generic temperature names on this explicitly selected model.
 * A learned state packet sets the complete recorded state; its name cannot make it a relative
 * temperature command. This function never changes the action, carrier, waveform or playback.
 *
 * Captured timings are classified only for this label, using the same non-overlapping bounds as
 * the collected swing validator. Every interval, both payloads and the extension are checked.
 * The decoded bytes must then match the existing limited normal-state profile in full. The
 * temporary nominal waveform exists only to reuse that strict profile check and is discarded;
 * it is not a corrected signal and must never be used for storage or transmission.
 */
fun learnedToshibaAcDisplayLabel(device: IrRemoteDevice, action: IrRemoteAction): String? {
    if (device.category != RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.category ||
        device.remoteModelId != RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id ||
        action.signalSource != IrSignalSource.LEARNED ||
        action.name !in GENERIC_TOSHIBA_TEMPERATURE_NAMES ||
        (action.transmitFrequencyKhz != null && action.transmitFrequencyKhz != 38)) return null
    val state = learnedToshibaAcDisplayState(action.signal) ?: return null
    return if (state.mode == ToshibaAcMode.FAN) "送風（学習）" else
        "${state.mode.label}${String.format(Locale.ROOT, "%.1f", state.temperatureC)}℃（学習）"
}

private val GENERIC_TOSHIBA_TEMPERATURE_NAMES = setOf("温度UP", "温度アップ", "温度DOWN", "温度ダウン")

private fun learnedToshibaAcDisplayState(signal: RemoSignal): ToshibaAcState? {
    if (signal.format != "us" || signal.freq != 38 || signal.data.size !in listOf(299, 300)) return null
    val data = signal.data.toList()
    // A captured signal can end at the final stop mark. If a trailing quiet interval exists,
    // accept only the already supported nominal framing, not arbitrary extra timing or frames.
    if (data.size == 300 && data[299] != 109455) return null
    val bytes = ArrayList<Int>(18)
    repeat(3) { segment ->
        val start = segment * 100
        if (data[start] !in 3500..5500 || data[start + 1] !in 3500..5500) return null
        repeat(6) { byte ->
            var value = 0
            repeat(8) { bit ->
                val mark = start + 2 + (byte * 8 + bit) * 2
                if (data[mark] !in 300..900) return null
                value = (value shl 1) or when (data[mark + 1]) {
                    in 300..900 -> 0
                    in 1300..2200 -> 1
                    else -> return null
                }
            }
            bytes.add(value)
        }
        if (data[start + 98] !in 300..900) return null
        if (segment < 2 && data[start + 99] !in 4000..7000) return null
    }
    if (bytes.take(6) != bytes.subList(6, 12) || bytes[0] != 0xC2 || bytes[1] != 0x3D ||
        listOf(0, 2, 4).any { index -> (bytes[index] xor bytes[index + 1]) != 0xFF } ||
        bytes[12] != 0xD5 || (bytes.subList(12, 17).sum() and 0xFF) != bytes[17]) return null
    val nominal = RemoSignal("us", 38, buildList {
        bytes.chunked(6).forEachIndexed { segmentIndex, segment ->
            add(4598); add(4631)
            segment.forEach { byte ->
                for (bit in 7 downTo 0) {
                    add(592); add(if (byte and (1 shl bit) == 0) 592 else 1708)
                }
            }
            add(592); add(if (segmentIndex == 2) 109455 else 5485)
        }
    })
    return identifyToshibaAcState(nominal)?.takeIf { it.power }
}
