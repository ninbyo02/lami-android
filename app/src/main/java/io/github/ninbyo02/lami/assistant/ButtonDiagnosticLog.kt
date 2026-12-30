package io.github.ninbyo02.lami.assistant

import android.content.Context
import android.os.SystemClock
import android.util.AtomicFile
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.launch

internal class ButtonDiagnosticLog(
    scope: CoroutineScope,
    private val elapsedRealtime: () -> Long,
    writeSnapshot: (List<String>) -> Unit,
) {
    private val entries = ArrayDeque<String>(MAX_ENTRIES)
    private val writes = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch {
            writes.consumeEach {
                try {
                    writeSnapshot(snapshot())
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // The dump still has the entries. A subsequent event requests another write.
                }
            }
        }
    }

    fun record(value: String) {
        synchronized(entries) {
            if (entries.size == MAX_ENTRIES) entries.removeFirst()
            entries.addLast("${elapsedRealtime()} $value")
        }
        writes.trySend(Unit)
    }

    fun snapshot(): List<String> = synchronized(entries) { entries.toList() }

    companion object {
        private const val MAX_ENTRIES = 64
        private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val logs = mutableMapOf<String, ButtonDiagnosticLog>()

        // Keep a single writer per file, including across service restarts.
        fun forFile(context: Context, name: String): ButtonDiagnosticLog = synchronized(logs) {
            logs.getOrPut(name) {
                val app = context.applicationContext
                val file by lazy { AtomicFile(File(app.filesDir, name)) }
                ButtonDiagnosticLog(ioScope, SystemClock::elapsedRealtime) { entries ->
                    val bytes = entries.joinToString("\n", postfix = "\n").toByteArray(Charsets.UTF_8)
                    val output = file.startWrite()
                    try {
                        output.write(bytes)
                        file.finishWrite(output)
                    } catch (failure: Exception) {
                        file.failWrite(output)
                        throw failure
                    }
                }
            }
        }
    }
}
