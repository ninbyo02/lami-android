package io.github.ninbyo02.lami.infrared

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest

enum class RemoteChatPermissionMode { DAILY, CONFIRM, OFF }

/**
 * Permissions stay on this installation and are independent of a remote's exported signals.
 * DAILY grants bind to a specific registration and destination. Settings that require confirmation
 * or block chat apply to the remote even if its registration or destination has changed.
 */
class RemoteChatPermissionStore internal constructor(
    private val readRecord: (String) -> String?,
    private val writeRecord: (String, String) -> Unit,
) {
    constructor(context: Context) : this(PermissionFiles(context))

    private constructor(files: PermissionFiles) : this(files::read, files::write)

    fun mode(deviceId: String, revision: String): RemoteChatPermissionMode? = synchronized(storeLock) {
        require(REVISION.matches(revision))
        readRecord(permissionKey(deviceId))?.let(::decode)?.modeAt(revision)
    }

    fun set(deviceId: String, revision: String, mode: RemoteChatPermissionMode): Boolean =
        update(deviceId, revision, mode) { true }

    /** Apply an initial choice only if another writer has not changed the effective mode. */
    fun setIfCurrent(
        deviceId: String,
        revision: String,
        expected: RemoteChatPermissionMode?,
        mode: RemoteChatPermissionMode,
    ): Boolean = update(deviceId, revision, mode) { it == expected }

    private fun update(
        deviceId: String,
        revision: String,
        mode: RemoteChatPermissionMode,
        canChange: (RemoteChatPermissionMode?) -> Boolean,
    ): Boolean = synchronized(RemoteControlCoordinator.shared.transmissionLock) {
        synchronized(storeLock) {
            runCatching {
                require(REVISION.matches(revision))
                val key = permissionKey(deviceId)
                val before = readRecord(key)?.let(::decode)
                if (!canChange(before?.modeAt(revision))) return@runCatching false
                val after = Record(revision, mode)
                if (before == after) return@runCatching true
                writeRecord(key, "1\n${after.mode.name}\n${after.revision}")
                readRecord(key)?.let(::decode) == after
            }.getOrDefault(false)
        }
    }

    private fun decode(value: String): Record {
        val (version, mode, revision) = value.split('\n', limit = 4).also {
            check(it.size == 3) { READ_ERROR }
        }
        check(version == "1" && REVISION.matches(revision)) { READ_ERROR }
        val storedMode = RemoteChatPermissionMode.entries.firstOrNull { it.name == mode }
        return Record(revision, checkNotNull(storedMode) { READ_ERROR })
    }

    private data class Record(val revision: String, val mode: RemoteChatPermissionMode) {
        fun modeAt(currentRevision: String): RemoteChatPermissionMode? =
            mode.takeUnless { it == RemoteChatPermissionMode.DAILY && revision != currentRevision }
    }

    private class PermissionFiles(context: Context) {
        private val directory = File(
            checkNotNull((context.applicationContext ?: context).noBackupFilesDir), "remote-chat-permissions",
        )

        fun read(key: String): String? {
            val file = AtomicFile(File(directory, key))
            return try {
                file.openRead().use {
                    check(it.available() <= MAX_RECORD_BYTES) { READ_ERROR }
                    it.readBytes().toString(Charsets.UTF_8)
                }
            } catch (failure: FileNotFoundException) {
                if (file.baseFile.exists() || File(directory, "$key.bak").exists()) throw failure
                null
            }
        }

        fun write(key: String, value: String) {
            val file = AtomicFile(File(directory, key))
            val output = file.startWrite()
            try {
                output.write(value.toByteArray(Charsets.UTF_8))
                file.finishWrite(output)
            } catch (failure: Exception) {
                file.failWrite(output)
                throw failure
            }
        }
    }

    private companion object {
        val storeLock = Any()
        val REVISION = Regex("[A-Za-z0-9_-]{1,128}")
        const val MAX_RECORD_BYTES = 256
        const val READ_ERROR = "チャットの家電操作の許可を読み取れません。"

        fun permissionKey(deviceId: String): String {
            require(deviceId.isNotBlank() && deviceId.length <= 200 && deviceId.none(Char::isISOControl))
            val bytes = MessageDigest.getInstance("SHA-256").digest(deviceId.toByteArray(Charsets.UTF_8))
            return bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }
    }
}

/** An allowlist of catalog-verified compatible controls. Arbitrary learned buttons require review. */
fun isDailyRemoteChatAction(device: RemoteControlDeviceInfo, action: RemoteControlActionInfo): Boolean {
    if (!action.canSend || action.deviceRevision != device.revision) return false
    return when (action.signalSource) {
        IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE ->
            device.category == "照明" && device.remoteModelId == RemoteModel.PANASONIC_HK9488.id &&
                action.semantic.kind == RemoteControlSemanticKind.COMMAND
        IrSignalSource.TOSHIBA_AC_COMPATIBLE ->
            device.supportsAcState && action.semantic.kind == RemoteControlSemanticKind.FIXED_STATE &&
                action.semantic.acState != null
        IrSignalSource.SONY_TV_COMPATIBLE ->
            device.category == "テレビ" && device.remoteModelId == RemoteModel.SONY_RMF_TX400J.id &&
                action.semantic.kind == RemoteControlSemanticKind.COMMAND
        else -> false
    }
}
