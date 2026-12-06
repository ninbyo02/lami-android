package io.github.ninbyo02.lami.infrared

/** Reject suspect captures for this handset without deleting or repairing any interval. */
fun toshibaAcSwingCaptureProblem(action: IrRemoteAction): String? =
    if (action.signal.data.withIndex().any { it.index % 2 == 0 && it.value >= 20_000 })
        "学習信号に不自然に長い赤外線ON区間があります。元のリモコンを短く押して再取得してください。"
    else null

/**
 * Resolves only an explicit same-device learned binding. Names and waveform resemblance never
 * assign a physical control, and this resolver neither normalizes nor alters the stored signal.
 * Valid metadata on a different/unknown model remains transferable but is not activated here.
 */
fun boundToshibaAcSwingAction(device: IrRemoteDevice): IrRemoteAction? {
    if (device.category != "エアコン" || device.remoteModelId != RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id) return null
    val id = device.acSwingActionId ?: return null
    return device.actions.singleOrNull { it.id == id }?.takeIf { it.signalSource == IrSignalSource.LEARNED }
}

/** Explicit assignment only. Clearing a binding retains every saved action and its exact data. */
fun bindToshibaAcSwing(device: IrRemoteDevice, actionId: String?): IrRemoteDevice {
    require(device.category == "エアコン" && device.remoteModelId == RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id) {
        "このスイング割り当ては、登録済みの東芝エアコンのリモコンで利用できます。"
    }
    if (actionId != null) {
        require(actionId.isNotBlank()) { "スイングに割り当てる操作を選択してください。" }
        val action = device.actions.singleOrNull { it.id == actionId }
        require(action != null && action.signalSource == IrSignalSource.LEARNED) {
            "同じ機器に保存した学習信号を選択してください。"
        }
    }
    return device.copy(acSwingActionId = actionId)
}
