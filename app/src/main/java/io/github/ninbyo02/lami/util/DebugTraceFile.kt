package io.github.ninbyo02.lami.util

import android.content.Context
import io.github.ninbyo02.lami.BuildConfig
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal object DebugTraceFile {
    class Session internal constructor()

    private const val MAX_TRACE_BYTES = 1_048_576L
    private const val TRACE_DIRECTORY = "debug"
    private const val TRACE_FILE = "local_reflection_trace.log"
    private const val PREVIOUS_TRACE_FILE = "local_reflection_trace.log.1"
    private val legacyPersistentNativeFiles = listOf(
        "qairt244_persistent_custom_jni_probe_result.txt",
        "qairt244_persistent_custom_jni_probe_diag.txt",
    )
    private val lock = Any()
    private val activeSession = MutableStateFlow<Session?>(null)
    val session = activeSession.asStateFlow()

    fun isActive(session: Session?): Boolean =
        BuildConfig.DEBUG && session != null && activeSession.value === session

    fun setEnabled(context: Context, enabled: Boolean): Boolean =
        synchronized(lock) {
            if (enabled && isActive(activeSession.value)) return@synchronized true
            activeSession.value = null
            val cleared = clearFiles(context)
            if (enabled && BuildConfig.DEBUG && cleared) activeSession.value = Session()
            cleared && (!enabled || BuildConfig.DEBUG)
        }

    fun clearIfDisabled(context: Context) {
        synchronized(lock) {
            if (activeSession.value == null) clearFiles(context)
        }
    }

    fun whileActive(session: Session?, action: () -> Unit) {
        if (!isActive(session)) return
        synchronized(lock) {
            if (isActive(session)) action()
        }
    }

    fun append(context: Context, line: String, session: Session? = activeSession.value) {
        if (!BuildConfig.DEBUG) return
        whileActive(session) {
            runCatching {
                val directory = File(context.filesDir, TRACE_DIRECTORY)
                if (!directory.exists() && !directory.mkdirs()) return@runCatching

                val record = (line + "\n").toByteArray(Charsets.UTF_8)
                if (record.size > MAX_TRACE_BYTES) return@runCatching
                val traceFile = File(directory, TRACE_FILE)
                if (traceFile.length() + record.size > MAX_TRACE_BYTES) {
                    val previousTraceFile = File(directory, PREVIOUS_TRACE_FILE)
                    if (previousTraceFile.exists() && !previousTraceFile.delete()) return@runCatching
                    if (!traceFile.renameTo(previousTraceFile)) {
                        if (!traceFile.delete()) return@runCatching
                    }
                }
                traceFile.appendBytes(record)
            }
        }
    }

    private fun clearFiles(context: Context): Boolean {
        val filesDir = context.filesDir
        val directory = File(filesDir, TRACE_DIRECTORY)
        val debugFiles = listOf(
            File(directory, TRACE_FILE),
            File(directory, PREVIOUS_TRACE_FILE),
            File(filesDir, TRACE_FILE),
            File(filesDir, "qairt244_standard_hidden_display_diagnostics.txt"),
            File(filesDir, "qairt244_short_multitoken_smoke_result.txt"),
            File(filesDir, "qairt244_native_diag.txt"),
        )
        // Older Standard NPU builds wrote the native files to the app's external files directory.
        val externalFilesDir = runCatching { context.getExternalFilesDir(null) }
        val nativeFiles = listOfNotNull(filesDir, externalFilesDir.getOrNull()).flatMap { root ->
            legacyPersistentNativeFiles.map(root::resolve)
        }
        val deleted = (debugFiles + nativeFiles)
            .map { file -> runCatching { !file.exists() || file.delete() }.getOrDefault(false) }
            .all { it }
        return externalFilesDir.isSuccess && deleted
    }
}
