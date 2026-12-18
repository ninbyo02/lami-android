package io.github.ninbyo02.lami.drive

import android.content.Context
import android.os.Build
import android.system.ErrnoException
import android.system.Os
import io.github.ninbyo02.lami.BuildConfig
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Explicit experimental routes. No implicit device selection or CPU fallback. */
internal object Ozaki2RustAccelerators {
    private const val CONTEXT_ASSET = "ozaki2/sm8750_htp_context.bin"
    private const val CONTEXT_LENGTH = 45_056
    private const val CONTEXT_SHA = "3b846ab615630032549b8885da28672aef397d0f986583e86006920fded3431e"

    private val loaded by lazy {
        if (!BuildConfig.OZAKI2_RUST_ACCELERATORS || "arm64-v8a" !in Build.SUPPORTED_ABIS) false
        else try {
            System.loadLibrary("lami_ozaki2_rust_accel_jni")
            true
        } catch (_: LinkageError) {
            false
        }
    }

    /** Caller must explicitly select GPU; unavailable or incorrect result returns null. */
    fun gpu(): Ozaki2ExactGridBackend = Ozaki2ExactGridBackend { a, b, columns ->
        if (!loaded) null else verifiedRustGrid(a, b, columns) { left, right, width ->
            try {
                gridGpu(1, left.size, width, left, right)
            } catch (_: LinkageError) {
                null
            }
        }
    }

    /** Only the pinned SM8750 V79 context and app-local standard QAIRT runtime. */
    fun npu(context: Context): Ozaki2ExactGridBackend {
        val app = context.applicationContext
        return Ozaki2ExactGridBackend { a, b, columns ->
            if (!loaded || !Build.SOC_MODEL.equals("SM8750", ignoreCase = true) ||
                a.size > 4096 || columns !in 1..256) null
            else verifiedRustGrid(a, b, columns) { left, right, width ->
                val nativeDir = File(app.applicationInfo.nativeLibraryDir)
                val htp = nativeDir.resolve("libQnnHtp.so")
                val system = nativeDir.resolve("libQnnSystem.so")
                if (!htp.isFile || !system.isFile || !nativeDir.resolve("libQnnHtpV79Stub.so").isFile ||
                    !nativeDir.resolve("libQnnHtpV79Skel.so").isFile) null
                else withTrustedContext(app) { path ->
                    if (!prepareDspPath(nativeDir)) return@withTrustedContext null
                    try {
                        gridNpu(1, left.size, width, left, right, htp.absolutePath, system.absolutePath, path)
                    } catch (_: LinkageError) {
                        null
                    }
                }
            }
        }
    }

    /** Only on explicit NPU use; preserve existing search entries. */
    @Synchronized
    private fun prepareDspPath(directory: File): Boolean {
        val path = directory.absolutePath
        if (';' in path) return false
        return try {
            val previous = Os.getenv("ADSP_LIBRARY_PATH").orEmpty()
            if (path !in previous.split(';')) {
                Os.setenv("ADSP_LIBRARY_PATH", if (previous.isEmpty()) path else "$path;$previous", true)
            }
            true
        } catch (_: ErrnoException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    /** Use a private ephemeral file. Never accept external paths or a different graph. */
    private fun withTrustedContext(context: Context, action: (String) -> LongArray?): LongArray? {
        var staged: File? = null
        return try {
            val bytes = context.assets.open(CONTEXT_ASSET).use { it.readNBytes(CONTEXT_LENGTH + 1) }
            if (bytes.size != CONTEXT_LENGTH) return null
            val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            if (sha != CONTEXT_SHA) return null
            val file = File.createTempFile("ozaki2-grid-", ".bin", context.cacheDir)
            staged = file
            file.writeBytes(bytes)
            action(file.absolutePath)
        } catch (_: IOException) {
            null
        } finally {
            staged?.delete()
        }
    }

    private external fun gridGpu(m: Int, k: Int, n: Int, a: ShortArray, b: ShortArray): LongArray?
    private external fun gridNpu(
        m: Int, k: Int, n: Int, a: ShortArray, b: ShortArray,
        htp: String, system: String, context: String,
    ): LongArray?
}
