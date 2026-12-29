package io.github.ninbyo02.lami.ui.screens.home

import android.app.Application
import android.content.Context
import java.io.File
import java.nio.file.Files

private val initializedScratchRoots = mutableSetOf<File>()

internal fun prepareNativeInferenceScratch(context: Context): File {
    val processName = Application.getProcessName() ?: context.packageName
    val root = File(context.cacheDir, "native-inference-$processName")
    synchronized(initializedScratchRoots) {
        if (root !in initializedScratchRoots) {
            // A native crash can bypass the normal cleanup. Preflight and chat use separate roots.
            check(root.deleteRecursively()) { "Could not clear the previous native inference files" }
            initializedScratchRoots.add(root)
        }
        check(root.isDirectory || root.mkdirs()) { "Could not create the native inference cache" }
    }
    return root
}

/** Some native inference entry points return their result through files. */
internal fun <T> withNativeInferenceScratch(cacheDir: File, run: (File) -> T): T {
    val directory = Files.createTempDirectory(cacheDir.toPath(), "native-inference-").toFile()
    try {
        return run(directory)
    } finally {
        directory.deleteRecursively()
    }
}
