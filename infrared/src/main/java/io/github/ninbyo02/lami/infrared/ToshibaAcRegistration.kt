package io.github.ninbyo02.lami.infrared

import java.util.UUID

/** Fixed complete settings, not independent temperature-up or power-toggle commands. */
data class ToshibaAcPreset(val name: String, val state: ToshibaAcState)

val TOSHIBA_AC_PRESET_STATES: List<ToshibaAcPreset> = listOf(
    ToshibaAcPreset("停止", ToshibaAcState(power = false)),
    ToshibaAcPreset("冷房26℃", ToshibaAcState(power = true, mode = ToshibaAcMode.COOL, temperatureC = 26)),
    ToshibaAcPreset("暖房22℃", ToshibaAcState(power = true, mode = ToshibaAcMode.HEAT, temperatureC = 22)),
    ToshibaAcPreset("除湿26℃", ToshibaAcState(power = true, mode = ToshibaAcMode.DRY, temperatureC = 26)),
    ToshibaAcPreset("自動26℃", ToshibaAcState(power = true, mode = ToshibaAcMode.AUTO, temperatureC = 26)),
    ToshibaAcPreset("送風", ToshibaAcState(power = true, mode = ToshibaAcMode.FAN, temperatureC = 26)),
).map { it.copy(state = normalizeToshibaAcState(it.state)) }

data class ToshibaAcRegistrationResult(
    val actions: List<IrRemoteAction>,
    val addedCount: Int,
    val skippedCount: Int,
)

/**
 * Appends six fixed complete-state presets while retaining every existing action verbatim.
 * Only a strictly identified generated Toshiba signal with the same complete normalized state
 * and effective 38 kHz is reused. Learned data and display names never identify a preset.
 * This helper neither changes selected/desired state nor stores data or emits infrared.
 */
fun appendToshibaAcActions(
    existing: List<IrRemoteAction>,
    idFactory: () -> String = { UUID.randomUUID().toString() },
): ToshibaAcRegistrationResult {
    val usedIds = existing.mapTo(HashSet()) { it.id }
    require(usedIds.size == existing.size && usedIds.none { it.isBlank() }) {
        "登録済みボタンのIDが重複しているか空です。元のデータは変更していません。"
    }
    val result = existing.toMutableList()
    val names = existing.mapTo(HashSet()) { it.name }
    var skipped = 0
    TOSHIBA_AC_PRESET_STATES.forEach { preset ->
        val alreadyRegistered = existing.any { action ->
            action.signalSource == IrSignalSource.TOSHIBA_AC_COMPATIBLE &&
                (action.transmitFrequencyKhz ?: action.signal.frequencyKhz) == 38 &&
                identifyToshibaAcState(action.signal) == preset.state
        }
        if (alreadyRegistered) {
            skipped++
        } else {
            val id = idFactory()
            require(id.isNotBlank() && usedIds.add(id)) {
                "新しいボタンのIDが重複しているか空です。元のデータは変更していません。"
            }
            val name = uniqueToshibaPresetName(preset.name, names)
            names.add(name)
            result += IrRemoteAction(
                id = id,
                name = name,
                signal = toshibaAcSignal(preset.state),
                playbackMode = IrPlaybackMode.ORIGINAL,
                signalSource = IrSignalSource.TOSHIBA_AC_COMPATIBLE,
            )
        }
    }
    return ToshibaAcRegistrationResult(result.toList(), result.size - existing.size, skipped)
}

private fun uniqueToshibaPresetName(name: String, used: Set<String>): String {
    if (name !in used) return name
    val compatible = "$name（東芝互換）"
    if (compatible !in used) return compatible
    var suffix = 2
    while (true) {
        val candidate = "$name（東芝互換・$suffix）"
        if (candidate !in used) return candidate
        suffix++
    }
}
