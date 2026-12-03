package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal
import java.util.UUID

data class AcCollectedSwingRegistrationPlan(
    val device: IrRemoteDevice,
    val action: IrRemoteAction,
    val added: Boolean,
    val sourceCaptureIds: List<String>,
    val sourceCaptureId: String,
) {
    val reused: Boolean get() = !added
}

/**
 * Prepares an explicit same-device binding from two confirmed collection samples. This is not
 * protocol generation: the latest accepted original waveform is copied once, without timing or
 * frequency correction. No preferences, desired state, or appliance are changed here.
 *
 * The narrowly accepted auxiliary command was independently decoded from RG10J5(B3H)/BGJ /
 * RAS-G251M user captures on 2026-11-08: C2 3D 6B 94 E0 1F, repeated twice. All complement
 * pairs and all intervals are checked, including the middle gap and final stop mark. This does
 * not distinguish swing-start from swing-stop or establish physical operation success.
 */
fun planAcCollectedSwingRegistration(
    device: IrRemoteDevice,
    session: AcSettingLearningSession,
    idFactory: () -> String = { UUID.randomUUID().toString() },
): AcCollectedSwingRegistrationPlan {
    require(device.category == "エアコン" && device.remoteModelId == RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id) {
        "この登録は型番を設定した東芝エアコンで利用できます。"
    }
    require(session.deviceId == device.id && session.remoteModelId == device.remoteModelId && session.mode == AcLearningMode.SWING) {
        "収集した機器・リモコン型番・操作が登録先と一致しません。"
    }
    // Also rejects inconsistent confirmation records, duplicate IDs, or mutated raw lists.
    AcSettingLearningJson.encode(listOf(session))
    InfraredRemoteJson.encode(listOf(device))
    require(session.isComplete && session.acceptedCaptureIds.size == 2 && session.steps.size == 2) {
        "スイングを2回取得し、それぞれ「保存して次へ」で確認してください。"
    }
    val accepted = session.steps.map { step ->
        val capture = session.acceptedCaptureForStep(step.id)
        require(capture != null && capture.confirmed && capture.quality.canConfirm) { "確認済みの正常なスイング資料が2件必要です。" }
        validateCollectedSwingWaveform(capture.signal)
        capture
    }
    val acceptedIds = accepted.map { it.id }
    val candidate = session.captures.withIndex().filter { it.value.id in acceptedIds }
        .maxWithOrNull(compareBy<IndexedValue<AcLearningCapture>> { it.value.receivedAtEpochMillis }.thenBy { it.index })!!.value
    val reusable = device.actions.filter { action ->
        action.signalSource == IrSignalSource.LEARNED && action.playbackMode == IrPlaybackMode.ORIGINAL &&
            action.transmitFrequencyKhz == null && action.signal == candidate.signal
    }
    // Preserve an already matching explicit binding if duplicate matching actions exist.
    val existing = reusable.firstOrNull { it.id == device.acSwingActionId } ?: reusable.firstOrNull()
    val action = existing ?: run {
        val id = idFactory()
        require(isCanonicalSwingActionUuid(id) && device.actions.none { it.id == id }) {
            "新しい操作のIDが不正か重複しています。元の操作は変更していません。"
        }
        val usedNames = device.actions.mapTo(HashSet()) { it.name }
        val base = "スイング（設定学習）"
        var name = base
        var suffix = 2
        while (name in usedNames) { name = "$base $suffix"; suffix++ }
        IrRemoteAction(id = id, name = name, signal = candidate.signal.copy(data = candidate.signal.data.toList()),
            playbackMode = IrPlaybackMode.ORIGINAL, transmitFrequencyKhz = null, signalSource = IrSignalSource.LEARNED)
    }
    val updated = bindToshibaAcSwing(device.copy(actions = if (existing == null) device.actions + action else device.actions), action.id)
    InfraredRemoteJson.encode(listOf(updated))
    return AcCollectedSwingRegistrationPlan(updated, action, existing == null, acceptedIds, candidate.id)
}

private fun validateCollectedSwingWaveform(signal: RemoSignal) {
    require(signal.format == "us" && signal.freq == 38 && signal.data.size == 199) {
        "登録できるスイング資料は38 kHz・199区間の確認済み信号です。"
    }
    require(inspectAcLearningCapture(signal).canConfirm) { "受信波形に問題があります。原波形のまま取り直してください。" }
    val frames = (0..1).map { segment ->
        val start = segment * 100
        require(signal.data[start] in 3500..5500 && signal.data[start + 1] in 3500..5500) { "スイング信号のヘッダーを確認できません。" }
        val bytes = MutableList(6) { 0 }
        repeat(48) { bit ->
            val mark = signal.data[start + 2 + bit * 2]
            val space = signal.data[start + 3 + bit * 2]
            require(mark in 300..900) { "スイング信号のON区間を確認できません。" }
            val value = when (space) {
                in 300..900 -> 0
                in 1300..2200 -> 1
                else -> throw IllegalArgumentException("スイング信号のビットを判定できません。")
            }
            bytes[bit / 8] = (bytes[bit / 8] shl 1) or value
        }
        require(signal.data[start + 98] in 300..900) { "スイング信号の終了区間を確認できません。" }
        if (segment == 0) require(signal.data[start + 99] in 4000..7000) { "スイング信号の反復間隔を確認できません。" }
        require(listOf(0, 2, 4).all { index -> (bytes[index] xor bytes[index + 1]) == 0xFF }) { "スイング信号の補数が一致しません。" }
        bytes
    }
    require(frames[0] == frames[1]) { "異なる命令が混在しています。スイングを短く1回押して取り直してください。" }
    require(frames[0] == listOf(0xC2, 0x3D, 0x6B, 0x94, 0xE0, 0x1F)) { "この資料は確認できたスイング命令と一致しません。" }
}

private fun isCanonicalSwingActionUuid(value: String): Boolean = try {
    UUID.fromString(value).toString() == value
} catch (_: IllegalArgumentException) { false }
