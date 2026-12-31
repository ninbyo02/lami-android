package io.github.ninbyo02.remotest

import android.content.Context
import android.util.AtomicFile
import java.io.File

/** Restores the private receive cache after a fixture has closed its activities and mock server. */
internal class ReceiveDiagnosticSnapshot(context: Context) {
    private val records = listOf(RemoDiagnostics.RECEIVE_ATTEMPT_FILE, RemoDiagnostics.READ_ERROR_FILE)
        .associate { name ->
            val file = File(context.cacheDir, name)
            file to file.takeIf(File::isFile)?.readBytes()
        }

    fun restore() {
        for ((file, original) in records) {
            val current = file.takeIf(File::isFile)?.readBytes()
            if (original.contentEquals(current)) continue
            val atomic = AtomicFile(file)
            if (original == null) {
                atomic.delete()
            } else {
                val output = atomic.startWrite()
                try {
                    output.write(original)
                    atomic.finishWrite(output)
                } catch (error: Throwable) {
                    atomic.failWrite(output)
                    throw error
                }
            }
        }
    }
}
