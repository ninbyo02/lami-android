package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal

/** Operations present on HK9488; channel selection itself is a local remote/app setting. */
enum class PanasonicLightingOperation(
    val label: String,
    val isConfiguration: Boolean = false,
    val isRepeatable: Boolean = false,
) {
    FULL_ON("全灯"),
    PREFERRED_ON("点灯・普段"),
    OFF("消灯"),
    NIGHT_LIGHT("常夜灯"),
    BRIGHTER("明るい", isRepeatable = true),
    DIMMER("暗い", isRepeatable = true),
    SLEEP_30("おやすみ30分（設定／解除）"),
    CHANNEL_CONFIRM("チャンネル確定（設定用）", isConfiguration = true),
}

/** Ordinary controls only. Changing the receiver's channel is a separate setup operation. */
val PANASONIC_LIGHTING_DAILY_OPERATIONS: List<PanasonicLightingOperation> = listOf(
    PanasonicLightingOperation.FULL_ON,
    PanasonicLightingOperation.PREFERRED_ON,
    PanasonicLightingOperation.OFF,
    PanasonicLightingOperation.NIGHT_LIGHT,
    PanasonicLightingOperation.BRIGHTER,
    PanasonicLightingOperation.DIMMER,
    PanasonicLightingOperation.SLEEP_30,
)

data class PanasonicLightingPreset(val operation: PanasonicLightingOperation, val channel: Int)

/**
 * Builds one 40-bit Panasonic lighting command without transmitting it or modifying learned data.
 * HK9488's seven daily operations and its separate channel-confirmation control are described in:
 * https://panasonic.jp/manualdl/p-db/hh/hh-lc564n_464n_01.pdf (pages 6-8)
 * The command bytes and LSB-first encoding were measured independently on HK9493:
 * https://qiita.com/awawaInu/items/25c6e17fcc2e655d5d42
 * https://developer.mamezou-tech.com/blogs/2025/03/28/ir-remote-control-with-attiny13a_epi1/
 * The latter author's implementation supplies these 3450/1700/450/1300 us timings and command table:
 * https://developer.mamezou-tech.com/blogs/2025/03/28/ir-remote-control-with-attiny13a_epi2/
 *
 * This is not a manufacturer-published HK9488 protocol; compatibility must be checked on each
 * target appliance and operation. Recorded hardware results belong in the validation documents.
 * Sleep30 is a toggle, not independent set/cancel commands. Only CHANNEL_CONFIRM changes receiver
 * configuration. Brightness keys use the same single frame per explicit press; this function does
 * not implement automatic repeats or long-press transmission. Both 36/38 kHz require device support.
 */
fun panasonicLightingSignal(
    operation: PanasonicLightingOperation,
    channel: Int,
    frequencyKhz: Int,
): RemoSignal {
    require(channel in 1..3) { "照明のチャンネルは CH1・CH2・CH3 から選択してください。" }
    require(frequencyKhz == 36 || frequencyKhz == 38) {
        "互換信号の送信周波数は 36 kHz または 38 kHz を選択してください。"
    }

    val (address, command) = lightingCommand(operation, channel)
    val bytes = intArrayOf(0x2c, 0x52, address, command, address xor command)
    val intervals = ArrayList<Int>(83)
    intervals.add(3_450)
    intervals.add(1_700)
    for (byte in bytes) {
        for (bit in 0 until 8) {
            intervals.add(450)
            intervals.add(if ((byte and (1 shl bit)) != 0) 1_300 else 450)
        }
    }
    intervals.add(450)
    return RemoSignal("us", frequencyKhz, intervals.toList())
}

/** Retained for callers and previously registered full-brightness compatibility actions. */
fun panasonicLightingFullOnSignal(channel: Int, frequencyKhz: Int): RemoSignal =
    panasonicLightingSignal(PanasonicLightingOperation.FULL_ON, channel, frequencyKhz)

/**
 * Identifies only one clean frame with the exact generated timing and a known command table entry.
 * Capture artifacts, timing approximations, mixed frames and other Panasonic formats return null.
 * This does not repair a capture or claim that an appliance has accepted a command.
 */
fun identifyPanasonicLightingPreset(signal: RemoSignal): PanasonicLightingPreset? {
    if (signal.format != "us" || signal.freq !in listOf(36, 38) || signal.data.size != 83) return null
    val data = signal.data
    if (data[0] != 3_450 || data[1] != 1_700 || data.last() != 450) return null
    val bytes = IntArray(5)
    for (bit in 0 until 40) {
        val mark = 2 + bit * 2
        if (data[mark] != 450) return null
        val value = when (data[mark + 1]) {
            450 -> 0
            1_300 -> 1
            else -> return null
        }
        bytes[bit / 8] = bytes[bit / 8] or (value shl (bit % 8))
    }
    if (bytes[0] != 0x2c || bytes[1] != 0x52 || bytes[4] != (bytes[2] xor bytes[3])) return null
    return identifyPanasonicLightingCommand(bytes[2], bytes[3])
}

/** A diagnostic mapping only; it does not reconstruct or transmit a captured frame. */
internal fun identifyPanasonicLightingCommand(address: Int, command: Int): PanasonicLightingPreset? {
    for (operation in PanasonicLightingOperation.values()) {
        for (channel in 1..3) {
            if (lightingCommand(operation, channel) == (address to command)) {
                return PanasonicLightingPreset(operation, channel)
            }
        }
    }
    return null
}

private fun lightingCommand(operation: PanasonicLightingOperation, channel: Int): Pair<Int, Int> {
    val offset = (channel - 1) * 8
    return when (operation) {
        PanasonicLightingOperation.FULL_ON -> 0x09 to 0x2c + offset
        PanasonicLightingOperation.PREFERRED_ON -> 0x09 to 0x2d + offset
        PanasonicLightingOperation.OFF -> 0x09 to 0x2f + offset
        PanasonicLightingOperation.NIGHT_LIGHT -> 0x09 to 0x2e + offset
        PanasonicLightingOperation.BRIGHTER -> 0x09 to 0x2a + offset
        PanasonicLightingOperation.DIMMER -> 0x09 to 0x2b + offset
        PanasonicLightingOperation.SLEEP_30 -> 0x39 to listOf(0xa1, 0xaa, 0xb3)[channel - 1]
        PanasonicLightingOperation.CHANNEL_CONFIRM -> 0x39 to 0xda + channel - 1
    }
}
