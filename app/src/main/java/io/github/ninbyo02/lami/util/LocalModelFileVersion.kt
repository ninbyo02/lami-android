package io.github.ninbyo02.lami.util

import android.system.Os
import android.system.OsConstants
import java.io.File

/** Identifies model files using inode and both modification timestamps. */
internal data class LocalModelFileVersion(
    val file: File,
    val device: Long,
    val inode: Long,
    val bytes: Long,
    val modifiedSeconds: Long,
    val modifiedNanos: Long,
    val changedSeconds: Long,
    val changedNanos: Long,
) {
    // Some Android filesystems update ctime at a coarse tick. A write followed
    // immediately by restoring mtime can have the same stat values within that
    // tick. Only remember a validation made after the file's timestamps settle.
    val stableForReuse = System.currentTimeMillis() - changedSeconds * 1_000 - changedNanos / 1_000_000 >= 1_000

    companion object {
        fun read(file: File): LocalModelFileVersion {
            val stat = Os.stat(file.path)
            require(OsConstants.S_ISREG(stat.st_mode)) { "モデルファイルを読み込めません" }
            return LocalModelFileVersion(file, stat.st_dev, stat.st_ino, stat.st_size,
                stat.st_mtim.tv_sec, stat.st_mtim.tv_nsec, stat.st_ctim.tv_sec, stat.st_ctim.tv_nsec)
        }
    }
}
