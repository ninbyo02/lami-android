package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal

/** Requested vane position; these labels do not assert the appliance's current position. */
enum class ToshibaAcDirection(val label: String, internal val parameter: Int) {
    TOP("上端", 0x2A), HIGH("上", 0x2B), MIDDLE("中央", 0x2C), LOW("下", 0x2D), BOTTOM("下端", 0x2E),
}

fun nextToshibaAcDirection(current: ToshibaAcDirection?): ToshibaAcDirection =
    if (current == null) ToshibaAcDirection.TOP else ToshibaAcDirection.values()[(current.ordinal + 1) % ToshibaAcDirection.values().size]

/** Relative reservation requested for the appliance, not a phone job or read-back deadline. */
data class ToshibaAcTimerSelection(val onMinutes: Int? = null, val offMinutes: Int? = null) {
    init {
        require(onMinutes == null || onMinutes in AC_LEARNING_TIMER_MINUTES) { "入タイマーの時間が対応範囲ではありません。" }
        require(offMinutes == null || offMinutes in AC_LEARNING_TIMER_MINUTES) { "切タイマーの時間が対応範囲ではありません。" }
    }
}

/** null → 0.5h → ... → 9.5h → 10h → 11h → ... → 24h → null. */
fun nextToshibaAcTimerMinutes(current: Int?): Int? {
    require(current == null || current in AC_LEARNING_TIMER_MINUTES) { "タイマーの時間が対応範囲ではありません。" }
    if (current == null) return AC_LEARNING_TIMER_MINUTES.first()
    return AC_LEARNING_TIMER_MINUTES.getOrNull(AC_LEARNING_TIMER_MINUTES.indexOf(current) + 1)
}

/**
 * Independent compatibility encoding of the C9 auxiliary family. The user's clean direction
 * captures contain 2B/2C/2D (and a later 2E), each repeated twice with all complement pairs.
 * The related RG10A original-remote table maps 2A..2E to top/high/mid/low/bottom:
 * https://github.com/crankyoldgit/IRremoteESP8266/issues/1787
 * https://docs.google.com/spreadsheets/d/1Q77OnqRaLiAuWTHiTXmYRCSGOEnhUH7jF0tvh3HcW2A/edit
 * Its B9 prefix is changed to the independently captured Toshiba C9 prefix. This cross-model
 * position mapping is a compatibility inference; all five positions are not physically verified
 * on this Toshiba. No relative-step counter, angle feedback, raw repair or retransmission occurs.
 */
fun toshibaAcDirectionSignal(direction: ToshibaAcDirection): RemoSignal {
    val payload = listOf(0xC9, 0x36, 0xF5, 0x0A, direction.parameter, direction.parameter xor 0xFF)
    return toshibaAcAuxWaveform(payload + payload)
}

/**
 * Timer fields are part of the complete operating-state payload, not an independent timer opcode.
 * The related RG10A table's 58 labelled rows independently match these time equations; original
 * RG36B4 raw captures provide another primary source:
 * https://github.com/crankyoldgit/IRremoteESP8266/issues/1694
 * The user's C2 timer captures agree with the fields (ON 1/1.5h; OFF 2/2.5h with ON 1.5h).
 * Evidence and label discrepancies are retained in:
 * artifacts/ac-aux-implementation-20261108/independent-protocol-analysis.json
 *
 * b5.bit7 = b4.bit7 matches the user's timer captures and all 67 RG36B4 raw samples, but one
 * RG10A table row (85: 24C, b4=40/b5=81) is an exception. It remains a compatibility inference;
 * generated durations, simultaneous reservations and all five vane positions are not physically
 * verified here. No third-party source code is copied. The extension and its checksum remain
 * those of the requested normalized state, including the locally measured half-degree bit.
 *
 * ON may carry future settings while stopped. OFF-only and cancel require an explicit running
 * setting; cancel returns the normal full-state signal and must not restart a stopped appliance.
 * Re-sending a relative reservation may change its deadline. This function schedules no job,
 * retains no reservation state, and does not claim that ordinary setting sends preserve timers.
 */
fun toshibaAcTimerSignal(state: ToshibaAcState, selection: ToshibaAcTimerSelection): RemoSignal {
    require(state.power || selection.onMinutes != null) { "停止中は切タイマーだけの設定や取消を送信できません。運転設定を確認してください。" }
    if (selection.onMinutes == null && selection.offMinutes == null) return toshibaAcSignal(state)
    val baseline = toshibaAcBytes(normalizeToshibaAcState(state.copy(power = true)))
    val onCode = selection.onMinutes?.let { it / 15 - 1 } ?: 127
    val offCode = selection.offMinutes?.let { it / 15 - 1 } ?: 127
    val timerFanByte = (baseline[2] and 0xE0) or (offCode and 0x1F)
    val timerModeByte = (baseline[4] and 0xFC) or ((offCode shr 5) and 0x03)
    val timerLastByte = (baseline[4] and 0x80) or onCode
    val payload = listOf(0xC2, 0x3D, timerFanByte, timerFanByte xor 0xFF, timerModeByte, timerLastByte)
    return toshibaAcAuxWaveform(payload + payload + baseline.subList(12, 18))
}

/** One explicit generated command at the existing nominal 38 kHz timing; no learned data is edited. */
private fun toshibaAcAuxWaveform(bytes: List<Int>): RemoSignal = RemoSignal("us", 38, buildList {
    bytes.chunked(6).forEachIndexed { index, segment ->
        add(4598); add(4631)
        segment.forEach { byte ->
            for (bit in 7 downTo 0) {
                add(592); add(if (byte and (1 shl bit) == 0) 592 else 1708)
            }
        }
        add(592); add(if (index == bytes.size / 6 - 1) 109455 else 5485)
    }
})
