package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal

/** Diagnostic only: this decoder never edits a waveform or supplies a replacement command. */
internal data class PanasonicLightingCapture(
    val commands: List<Int>,
    val addresses: List<Int> = commands.map { 0x09 },
) {
    val hasMixedCommands: Boolean get() = addresses.zip(commands).distinct().size > 1

    fun description(): String = "Panasonic照明形式の参考解析（操作名は推定）：" + commands.mapIndexed { index, command ->
        val preset = identifyPanasonicLightingCommand(addresses[index], command)
        if (preset != null) "CH" + preset.channel + " " + preset.operation.label
        else "操作コード " + command.toString(16).uppercase().padStart(2, '0')
    }.joinToString(" → ")
}

/**
 * Recognizes only the measured 40-bit lighting family with LSB-first bytes 2C 52 09/39 xx yy.
 * The last byte must equal the address byte xor the command byte. Other Panasonic formats, channels
 * with a different address, and unrecognized data remain unknown. Command labels are diagnostic
 * evidence from the author's measurements, not a manufacturer specification for every model:
 * https://qiita.com/awawaInu/items/25c6e17fcc2e655d5d42
 * Related 40-bit senders and original measurements inform the separate compatibility preset;
 * inspection never chooses a carrier for this captured waveform.
 */
internal fun inspectPanasonicLightingCapture(signal: RemoSignal): PanasonicLightingCapture? {
    if (signal.format != "us" || signal.freq !in 30..44 || signal.data.isEmpty()) return null
    val data = signal.data
    if (data.any { it < 0 }) return null
    val frames = mutableListOf<Pair<Int, Int>>()
    var start = 0
    var index = 1
    while (index < data.size) {
        if (index % 2 == 1 && data[index] >= 5_000) {
            if (frames.size >= 8) return null
            frames += decodeLightingFrame(data.subList(start, index)) ?: return null
            // A zero-duration mark between long OFF pieces does not start another frame.
            var next = index + 1
            while (next + 1 < data.size && data[next] == 0) next += 2
            start = next
            index = next + 1
        } else index += 2
    }
    if (start < data.size) {
        if (frames.size >= 8) return null
        frames += decodeLightingFrame(data.subList(start, data.size)) ?: return null
    }
    return frames.takeIf { it.isNotEmpty() }?.let {
        PanasonicLightingCapture(it.map { frame -> frame.second }, it.map { frame -> frame.first })
    }
}

private fun decodeLightingFrame(raw: List<Int>): Pair<Int, Int>? {
    if (raw.size < 83 || raw.size % 2 == 0 || raw[0] !in 3_000..3_800 || raw[1] !in 1_400..2_100) return null
    val normalized = raw.toMutableList()
    var index = 2
    while (index < normalized.size) {
        if (normalized[index] == 65_535) {
            // Capture overflow-like marks may be interpreted only to describe received commands.
            // Never use this reconstruction for transmission or silently discard the raw mark.
            if (index + 1 >= normalized.size || normalized[index - 1] !in 0..1_750 ||
                normalized[index + 1] !in 0..1_750) return null
            val space = normalized[index - 1] + normalized[index + 1]
            if (space !in 200..1_750) return null
            normalized[index - 1] = space
            normalized.removeAt(index + 1)
            normalized.removeAt(index)
        } else index += 2
    }
    if (normalized.size != 83 || normalized.last() !in 200..650) return null
    val bytes = IntArray(5)
    for (bit in 0 until 40) {
        val mark = normalized[2 + bit * 2]
        val space = normalized[3 + bit * 2]
        if (mark !in 200..650 || space !in 200..1_750) return null
        val value = when (mark + space) {
            in 650..1_100 -> 0
            in 1_400..2_000 -> 1
            else -> return null
        }
        bytes[bit / 8] = bytes[bit / 8] or (value shl (bit % 8))
    }
    if (bytes[0] != 0x2c || bytes[1] != 0x52 || bytes[2] !in listOf(0x09, 0x39) ||
        bytes[4] != (bytes[2] xor bytes[3])) return null
    return bytes[2] to bytes[3]
}

internal fun canOfferPanasonicLightingCompatibility(signal: RemoSignal, capabilities: PhoneIrCapabilities): Boolean =
    inspectPanasonicLightingCapture(signal) != null && capabilities.hasEmitter &&
        capabilities.problem == null && capabilities.carrierRangesHz.any { 36_000 in it || 38_000 in it }
