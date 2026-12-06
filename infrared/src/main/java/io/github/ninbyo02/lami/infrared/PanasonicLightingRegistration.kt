package io.github.ninbyo02.lami.infrared

import java.util.UUID

/** Registration settings inferred from existing compatible actions, not a verification of response. */
data class PanasonicLightingSettings(val channel: Int, val frequencyKhz: Int)

data class PanasonicLightingRegistrationResult(
    val actions: List<IrRemoteAction>,
    val addedCount: Int,
    val skippedCount: Int,
)

/**
 * Appends only missing compatible operations while preserving every existing action verbatim.
 *
 * An existing generated command is identified by its signal, channel, and effective transmit
 * frequency rather than its display name. Learned actions are kept even when their name or raw
 * waveform resembles a preset. Repeated operation selections are handled once. Configuration
 * operations can be requested explicitly, but are never added implicitly with daily operations.
 * This helper neither writes storage nor transmits infrared.
 */
fun appendPanasonicLightingActions(
    existing: List<IrRemoteAction>,
    operations: List<PanasonicLightingOperation>,
    channel: Int,
    frequencyKhz: Int,
    idFactory: () -> String = { UUID.randomUUID().toString() },
): PanasonicLightingRegistrationResult {
    require(channel in 1..3) { "照明のチャンネルは CH1・CH2・CH3 から選択してください。" }
    require(frequencyKhz == 36 || frequencyKhz == 38) {
        "互換信号の周波数は 36 kHz または 38 kHz を選択してください。"
    }
    val requested = operations.distinct()
    val result = existing.toMutableList()
    val usedIds = existing.mapTo(HashSet()) { it.id }
    require(usedIds.size == existing.size && usedIds.none { it.isBlank() }) {
        "登録済みボタンのIDが重複しているか空です。元のデータは変更していません。"
    }
    val usedNames = existing.mapTo(HashSet()) { it.name }
    var skippedCount = 0
    requested.forEach { operation ->
        val alreadyRegistered = existing.any { action ->
            if (action.signalSource != IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE ||
                (action.transmitFrequencyKhz ?: action.signal.freq) != frequencyKhz) return@any false
            val preset = identifyPanasonicLightingPreset(action.signal)
            preset != null && preset.operation == operation && preset.channel == channel
        }
        if (alreadyRegistered) {
            skippedCount++
        } else {
            val signal = panasonicLightingSignal(operation, channel, frequencyKhz)
            val id = idFactory()
            require(id.isNotBlank() && usedIds.add(id)) {
                "新しいボタンのIDが重複しているか空です。元のデータは変更していません。"
            }
            val name = uniqueOperationName(operation.label, channel, usedNames)
            usedNames.add(name)
            result += IrRemoteAction(
                id = id,
                name = name,
                signal = signal,
                playbackMode = IrPlaybackMode.ORIGINAL,
                signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE,
            )
        }
    }
    return PanasonicLightingRegistrationResult(result.toList(), result.size - existing.size, skippedCount)
}

/**
 * Reuses a recognizable generated full-on setting first, then another generated operation.
 * The list order is retained when there are multiple candidates. A source tag alone is
 * insufficient: malformed or learned waveforms and unavailable trial frequencies are ignored.
 */
fun preferredPanasonicLightingSettings(actions: List<IrRemoteAction>): PanasonicLightingSettings? {
    fun settingsFor(action: IrRemoteAction): Pair<PanasonicLightingOperation, PanasonicLightingSettings>? {
        if (action.signalSource != IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE) return null
        val frequency = action.transmitFrequencyKhz ?: action.signal.freq
        if (frequency != 36 && frequency != 38) return null
        val preset = identifyPanasonicLightingPreset(action.signal) ?: return null
        return preset.operation to PanasonicLightingSettings(preset.channel, frequency)
    }
    val candidates = actions.mapNotNull(::settingsFor)
    return candidates.firstOrNull { it.first == PanasonicLightingOperation.FULL_ON }?.second
        ?: candidates.firstOrNull()?.second
}

private fun uniqueOperationName(label: String, channel: Int, usedNames: Set<String>): String {
    if (label !in usedNames) return label
    val compatible = "$label（互換・CH$channel）"
    if (compatible !in usedNames) return compatible
    var suffix = 2
    while (true) {
        val candidate = "$label（互換・CH$channel・$suffix）"
        if (candidate !in usedNames) return candidate
        suffix++
    }
}
