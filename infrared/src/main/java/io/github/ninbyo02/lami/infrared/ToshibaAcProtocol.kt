package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal

enum class ToshibaAcMode(val label: String) {
    COOL("冷房"), DRY("除湿"), HEAT("暖房"), AUTO("自動"), FAN("送風"),
}

enum class ToshibaAcFan(val label: String, val natureCloudLevel: Int?) {
    AUTO("自動", null), QUIET("しずか", 1), LOW("微風", 2), MEDIUM("弱", 3), HIGH("強", 4), POWERFUL("パワフル", 5),
}

/** A requested setting, not feedback from the appliance. */
data class ToshibaAcState(
    val power: Boolean = false,
    val mode: ToshibaAcMode = ToshibaAcMode.COOL,
    val temperatureC: Double = 26.0,
    val fan: ToshibaAcFan = ToshibaAcFan.AUTO,
) {
    /** Source compatibility for existing integer constructor calls; copy uses Double. */
    constructor(
        power: Boolean = false,
        mode: ToshibaAcMode = ToshibaAcMode.COOL,
        temperatureC: Int,
        fan: ToshibaAcFan = ToshibaAcFan.AUTO,
    ) : this(power, mode, temperatureC.toDouble(), fan)

    val temperatureHalfDegrees: Int get() {
        require(temperatureC == 16.0 ||
            (temperatureC.isFinite() && temperatureC in 17.0..30.0 && temperatureC * 2.0 % 1.0 == 0.0)) {
            "温度は16℃、または17.0〜30.0℃の0.5℃刻みで指定してください。"
        }
        return (temperatureC * 2.0).toInt()
    }

    init { temperatureHalfDegrees }
}

/**
 * Canonical requested settings. Desired settings remain editable while OFF, although the OFF
 * packet carries none of them. Fan-only carries no temperature.
 * The connected Nature preset can use 16 C. The local encoder validates its narrower range.
 */
fun normalizeToshibaAcState(state: ToshibaAcState): ToshibaAcState {
    state.temperatureHalfDegrees
    return state.copy(
        temperatureC = if (state.mode == ToshibaAcMode.FAN) 26.0 else state.temperatureC,
        fan = if (state.mode == ToshibaAcMode.DRY || state.mode == ToshibaAcMode.AUTO)
            ToshibaAcFan.AUTO else state.fan,
    )
}

/**
 * Independent encoding of the factual Toshiba-JP 48-bit segment format documented by its author:
 * https://github.com/ngoc-minh-do/broadlink-code-generator/tree/959c6b743b0b6d5c2f81f3bcb245fd73e038fa0e/captures/toshiba
 * https://github.com/ngoc-minh-do/broadlink-code-generator/blob/fab89a6a695c39f46b1a0094264687e45266f582/AGENTS.md
 *
 * That author's model correction identifies the captured appliance as RAS-G221M. A later list
 * includes RAS-G251M, but this is compatibility evidence, not a capture of the user's appliance.
 * The format is distinct from IRremoteESP8266's older F2/0D Toshiba 9-byte protocol. No source
 * code from that repository is included here. The independently decoded public captures are
 * used as fixed byte vectors in the tests. The carrier is nominal 38 kHz compatibility output;
 * the Broadlink capture files do not measure carrier frequency. On 2026-11-08, the user's own
 * confirmed cooling/automatic-fan captures at 26.0/26.5/27.0 C (two per setting) established that
 * extension byte B14=0x20 adds 0.5 C to the integer payload, with the extension sum updated.
 * Evidence: artifacts/ac-collected-data-review-20261108/decoded-root.json. Applying that bit to
 * other half-degree temperatures/modes/fan settings is a compatibility extension, not physical
 * verification of those settings. Timers, swing, and 16 C remain outside this state profile.
 * Normal state uses two equal payloads and one extension; OFF uses two
 * payloads only, representing one explicit press. There is no automatic double-OFF or retry.
 */
fun toshibaAcBytes(state: ToshibaAcState): List<Int> {
    val settings = normalizeToshibaAcState(state)
    if (!settings.power) return TOSHIBA_JP_OFF + TOSHIBA_JP_OFF
    require(settings.temperatureC >= 17.0) { "直接送る互換信号では17.0℃以上を指定してください。" }
    val fixedFan = settings.mode == ToshibaAcMode.DRY || settings.mode == ToshibaAcMode.AUTO
    val fanByte = if (fixedFan) 0x1F else when (settings.fan) {
        ToshibaAcFan.AUTO -> 0xBF
        ToshibaAcFan.QUIET -> 0xFF
        ToshibaAcFan.LOW -> 0x9F
        ToshibaAcFan.MEDIUM -> 0x5F
        ToshibaAcFan.HIGH, ToshibaAcFan.POWERFUL -> 0x3F
    }
    val temperatureNibble = TOSHIBA_JP_TEMPERATURES[settings.temperatureHalfDegrees / 2 - 17]
    val modeByte = if (settings.mode == ToshibaAcMode.FAN) 0xE4 else
        (temperatureNibble shl 4) or when (settings.mode) {
            ToshibaAcMode.COOL -> 0
            ToshibaAcMode.DRY -> 4
            ToshibaAcMode.HEAT -> 12
            ToshibaAcMode.AUTO -> 8
            ToshibaAcMode.FAN -> error("Fan mode has no temperature field.")
        }
    val payload = listOf(0xC2, 0x3D, fanByte, fanByte xor 0xFF, modeByte, modeByte xor 0xFF)
    val fanExtension = if (fixedFan) 101 else when (settings.fan) {
        ToshibaAcFan.AUTO -> 102
        ToshibaAcFan.QUIET -> 1
        ToshibaAcFan.LOW -> 40
        ToshibaAcFan.MEDIUM -> 60
        ToshibaAcFan.HIGH -> 80
        ToshibaAcFan.POWERFUL -> 100
    }
    val halfDegree = if (settings.temperatureHalfDegrees % 2 == 1) 0x20 else 0
    val extension = listOf(0xD5, fanExtension, halfDegree, if (settings.fan == ToshibaAcFan.POWERFUL) 2 else 0, 0)
    return payload + payload + extension + (extension.sum() and 0xFF)
}

/** One explicit press at 38 kHz; the final quiet interval remains part of the waveform. */
fun toshibaAcSignal(state: ToshibaAcState): RemoSignal = RemoSignal("us", 38,
    toshibaAcWaveform(toshibaAcBytes(state)))

/**
 * Recognizes only a complete, exact waveform generated by this limited profile. It must not be
 * used to guess the identity or repair a learned capture. Every repeated payload, extension,
 * timing and quiet interval is checked by re-encoding the decoded state. OFF decodes to the
 * default stopped state because the original requested mode/temperature/fan are not on the wire.
 */
fun identifyToshibaAcState(signal: RemoSignal): ToshibaAcState? {
    if (signal.format != "us" || signal.freq != 38 || signal.data.size !in listOf(200, 300)) return null
    val bytes = ArrayList<Int>()
    for (segment in 0 until signal.data.size / 100) {
        val start = segment * 100
        if (signal.data[start] != 4598 || signal.data[start + 1] != 4631) return null
        for (byte in 0 until 6) {
            var value = 0
            for (bit in 0 until 8) {
                val mark = start + 2 + (byte * 8 + bit) * 2
                if (signal.data[mark] != 592) return null
                value = (value shl 1) or when (signal.data[mark + 1]) {
                    592 -> 0
                    1708 -> 1
                    else -> return null
                }
            }
            bytes.add(value)
        }
        if (signal.data[start + 98] != 592) return null
        if (signal.data[start + 99] != if (start + 100 == signal.data.size) 109455 else 5485) return null
    }
    if (bytes.take(6) != bytes.subList(6, 12)) return null
    if (bytes.size == 12) {
        return ToshibaAcState().takeIf { bytes.take(6) == TOSHIBA_JP_OFF }
    }
    if (bytes[0] != 0xC2 || bytes[1] != 0x3D || (bytes[2] xor bytes[3]) != 0xFF ||
        (bytes[4] xor bytes[5]) != 0xFF || bytes[12] != 0xD5 ||
        (bytes.subList(12, 17).sum() and 0xFF) != bytes[17]) return null
    val mode = if (bytes[4] == 0xE4) ToshibaAcMode.FAN else when (bytes[4] and 0xF) {
        0 -> ToshibaAcMode.COOL
        4 -> ToshibaAcMode.DRY
        12 -> ToshibaAcMode.HEAT
        8 -> ToshibaAcMode.AUTO
        else -> return null
    }
    val temperatureHalfDegrees = if (mode == ToshibaAcMode.FAN) 52 else {
        val position = TOSHIBA_JP_TEMPERATURES.indexOf(bytes[4] shr 4)
        if (position < 0) return null
        (position + 17) * 2 + if (bytes[14] and 0x20 != 0) 1 else 0
    }
    if (temperatureHalfDegrees !in 34..60) return null
    val fan = if (mode == ToshibaAcMode.DRY || mode == ToshibaAcMode.AUTO) ToshibaAcFan.AUTO else when (bytes[13]) {
        102 -> ToshibaAcFan.AUTO
        1 -> ToshibaAcFan.QUIET
        40 -> ToshibaAcFan.LOW
        60 -> ToshibaAcFan.MEDIUM
        80 -> ToshibaAcFan.HIGH
        100 -> ToshibaAcFan.POWERFUL
        else -> return null
    }
    val result = ToshibaAcState(true, mode, temperatureHalfDegrees / 2.0, fan)
    return result.takeIf { toshibaAcBytes(it) == bytes && toshibaAcWaveform(bytes) == signal.data }
}

private val TOSHIBA_JP_TEMPERATURES = listOf(0x0, 0x1, 0x3, 0x2, 0x6, 0x7, 0x5, 0x4,
    0xC, 0xD, 0x9, 0x8, 0xA, 0xB)
private val TOSHIBA_JP_OFF = listOf(0xC2, 0x3D, 0x7B, 0x84, 0xE0, 0x1F)

private fun toshibaAcWaveform(bytes: List<Int>): List<Int> = buildList {
    bytes.chunked(6).forEachIndexed { index, segment ->
        add(4598); add(4631)
        segment.forEach { value ->
            for (bit in 7 downTo 0) {
                add(592)
                add(if (value and (1 shl bit) == 0) 592 else 1708)
            }
        }
        add(592)
        add(if (index == bytes.size / 6 - 1) 109455 else 5485)
    }
}
