package io.github.ninbyo02.lami.infrared

/**
 * Validates and merges an explicitly imported remote document without mutating either input.
 * Existing device/action IDs never acquire different names, categories, model IDs, or signals.
 * Missing model/binding metadata in an older document cannot erase an explicit saved value.
 * Private Sony TV connection credentials are not part of either remote document.
 */
fun mergeImportedRemoteDevices(
    existing: List<IrRemoteDevice>,
    imported: List<IrRemoteDevice>,
): List<IrRemoteDevice> {
    // Do not silently deduplicate an invalid input document before discovering its corruption.
    InfraredRemoteJson.encode(existing)
    InfraredRemoteJson.encode(imported)
    val result = existing.toMutableList()
    imported.forEach { device ->
        val index = result.indexOfFirst { it.id == device.id }
        if (index < 0) {
            result.add(device)
        } else {
            val current = result[index]
            require(current.name == device.name && current.category == device.category) {
                "同じIDの機器が別の名前・種類で登録されています。取り込みを中止しました。"
            }
            require(current.remoteModelId == null || device.remoteModelId == null ||
                current.remoteModelId == device.remoteModelId) {
                "同じIDの機器に別のリモコン型番が登録されています。取り込みを中止しました。"
            }
            require(current.acSwingActionId == null || device.acSwingActionId == null ||
                current.acSwingActionId == device.acSwingActionId) {
                "同じIDの機器に別のスイング操作が割り当てられています。取り込みを中止しました。"
            }
            val actions = current.actions.toMutableList()
            device.actions.forEach { action ->
                val saved = actions.firstOrNull { it.id == action.id }
                require(saved == null || saved == action) {
                    "同じIDのボタンが別の内容で登録されています。取り込みを中止しました。"
                }
                if (saved == null) actions.add(action)
            }
            result[index] = current.copy(actions = actions.toList(),
                remoteModelId = current.remoteModelId ?: device.remoteModelId,
                acSwingActionId = current.acSwingActionId ?: device.acSwingActionId)
        }
    }
    // Enforce size and global cross-device action-ID constraints before the caller saves anything.
    InfraredRemoteJson.encode(result)
    return result.toList()
}
