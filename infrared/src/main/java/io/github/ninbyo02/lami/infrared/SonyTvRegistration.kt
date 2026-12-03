package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoPlaybackProtocol
import io.github.ninbyo02.remotest.RemoSignalPlayback
import java.util.UUID

data class SonyTvRegistrationResult(
    val actions: List<IrRemoteAction>,
    val addedCount: Int,
    val skippedCount: Int,
)

/**
 * Identifies an operation only at its effective 40 kHz carrier. Generated signals must match the
 * exact generator. Learned signals must pass the existing full-train SIRC validation, including
 * identical commands, valid cadence, and at least three clean frames. Names are not consulted.
 * A learned 36-44 kHz measurement resolves to the recognized protocol's nominal 40 kHz, as in
 * phonePlaybackSignal on a phone that supports 40 kHz. Explicit frequency overrides are respected.
 * This recognizes semantics for registration only and never rewrites the stored learned signal.
 */
fun identifySonyTvAction(action: IrRemoteAction): SonyTvOperation? {
    if (action.signalSource == IrSignalSource.SONY_TV_COMPATIBLE) {
        if ((action.transmitFrequencyKhz ?: action.signal.freq) != 40) return null
        return identifySonyTvPreset(action.signal)
    }
    if (action.signalSource != IrSignalSource.LEARNED) return null
    val analysis = RemoSignalPlayback.analyze(action.signal)
    if (analysis.protocol != RemoPlaybackProtocol.SONY_SIRC ||
        (action.transmitFrequencyKhz ?: 40) != 40) return null
    return SONY_TV_OPERATIONS.firstOrNull {
        it.bitCount == analysis.bitCount && it.code == analysis.commandBits
    }
}

/**
 * Appends missing compatible TV keys without changing any existing action or emitting infrared.
 * Verified matching learned keys are reused, including a user's successful power button. A
 * matching display name alone, malformed signals, different bit lengths or carrier overrides do
 * not establish equivalence. The caller validates target device and storage concurrency.
 */
fun appendSonyTvActions(
    existing: List<IrRemoteAction>,
    operations: List<SonyTvOperation> = SONY_TV_OPERATIONS,
    idFactory: () -> String = { UUID.randomUUID().toString() },
): SonyTvRegistrationResult {
    val usedIds = existing.mapTo(HashSet()) { it.id }
    require(usedIds.size == existing.size && usedIds.none { it.isBlank() }) {
        "登録済みボタンのIDが重複しているか空です。元のデータは変更していません。"
    }
    val usedNames = existing.mapTo(HashSet()) { it.name }
    val registered = existing.mapNotNull(::identifySonyTvAction).toSet()
    val actions = existing.toMutableList()
    var skipped = 0
    operations.distinct().forEach { operation ->
        if (operation in registered) {
            skipped++
        } else {
            val id = idFactory()
            require(id.isNotBlank() && usedIds.add(id)) {
                "新しいボタンのIDが重複しているか空です。元のデータは変更していません。"
            }
            val name = uniqueSonyName(operation.displayName, usedNames)
            usedNames.add(name)
            actions += IrRemoteAction(
                id = id,
                name = name,
                signal = sonyTvSignal(operation),
                playbackMode = IrPlaybackMode.ORIGINAL,
                signalSource = IrSignalSource.SONY_TV_COMPATIBLE,
            )
        }
    }
    return SonyTvRegistrationResult(actions.toList(), actions.size - existing.size, skipped)
}

private fun uniqueSonyName(label: String, usedNames: Set<String>): String {
    if (label !in usedNames) return label
    val compatible = "$label（Sony互換）"
    if (compatible !in usedNames) return compatible
    var suffix = 2
    while (true) {
        val candidate = "$label（Sony互換・$suffix）"
        if (candidate !in usedNames) return candidate
        suffix++
    }
}
