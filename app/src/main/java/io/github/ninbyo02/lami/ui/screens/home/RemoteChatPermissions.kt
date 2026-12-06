package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.infrared.RemoteChatPermissionMode
import io.github.ninbyo02.lami.infrared.RemoteControlDeviceInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class RemoteChatConfirmation(
    val id: String,
    val deviceName: String,
    val operationLabel: String,
    val notice: String? = null,
    val confirmLabel: String = "実行する",
)

internal sealed interface RemoteChatAuthorization {
    class Allowed(val isCurrent: () -> Boolean = { true }) : RemoteChatAuthorization
    data class Denied(val reason: String) : RemoteChatAuthorization
}

internal class RemoteChatPermissions(
    val read: (deviceId: String, revision: String) -> RemoteChatPermissionMode?,
    val allowDaily: (deviceId: String, revision: String) -> Boolean,
) {
    fun isCurrent(device: RemoteControlDeviceInfo, mode: RemoteChatPermissionMode?): Boolean =
        runCatching { read(device.id, device.revision) == mode }.getOrDefault(false)

    suspend fun authorize(
        device: RemoteControlDeviceInfo,
        daily: Boolean,
        confirmNow: suspend () -> Boolean,
    ): RemoteChatAuthorization {
        val mode = withContext(Dispatchers.IO) { runCatching { read(device.id, device.revision) } }
            .getOrElse { return RemoteChatAuthorization.Denied("家電操作の許可を読み込めませんでした。") }
        if (mode == RemoteChatPermissionMode.OFF)
            return RemoteChatAuthorization.Denied("「${device.name}」のチャット操作はオフです。")
        if (!(daily && mode == RemoteChatPermissionMode.DAILY) && !confirmNow())
            return RemoteChatAuthorization.Denied("送信の確認を完了できませんでした。")
        return RemoteChatAuthorization.Allowed { isCurrent(device, mode) }
    }
}
