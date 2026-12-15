package io.github.ninbyo02.lami.drive

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.io.IOException

internal class Ozaki2HtpSession private constructor(private var handle: Long) : Ozaki2ResidueBackend, AutoCloseable {
    @Synchronized
    override fun multiply(left: IntArray, right: IntArray, columns: Int, modulus: Int): IntArray? =
        if (handle != 0L) Ozaki2HtpNative.multiply(handle, left, right, columns, modulus) else null

    @Synchronized
    override fun close() {
        val session = handle
        handle = 0L
        if (session != 0L) Ozaki2HtpNative.close(session)
    }

    companion object {
        private const val CONTEXT_ASSET = "ozaki2/sm8750_htp_context.bin"
        private const val CONTEXT_LENGTH = 45_056

        fun isAvailable(context: Context): Boolean {
            if (!Build.SOC_MODEL.equals("SM8750", ignoreCase = true) || "arm64-v8a" !in Build.SUPPORTED_ABIS) return false
            val nativeDir = File(context.applicationInfo.nativeLibraryDir)
            if (listOf("liblami_ozaki2_htp_jni.so", "libQnnHtp.so", "libQnnSystem.so").any { !nativeDir.resolve(it).isFile }) return false
            return try {
                context.assets.open(CONTEXT_ASSET).use { true }
            } catch (_: IOException) {
                false
            }
        }

        fun open(context: Context): Ozaki2HtpSession? {
            if (!isAvailable(context)) return null
            return try {
                val bytes = context.assets.open(CONTEXT_ASSET).use { it.readNBytes(CONTEXT_LENGTH + 1) }
                if (bytes.size != CONTEXT_LENGTH || !Ozaki2HtpNative.loaded) return null
                val handle = Ozaki2HtpNative.open(context.applicationInfo.nativeLibraryDir, bytes)
                if (handle != 0L) Ozaki2HtpSession(handle) else null
            } catch (error: IOException) {
                Log.w("Ozaki2Htp", "Could not load the HTP context", error)
                null
            } catch (error: LinkageError) {
                Log.w("Ozaki2Htp", "Could not link the HTP backend", error)
                null
            }
        }
    }
}

private object Ozaki2HtpNative {
    val loaded = try {
        System.loadLibrary("lami_ozaki2_htp_jni")
        true
    } catch (error: UnsatisfiedLinkError) {
        Log.w("Ozaki2Htp", "HTP JNI could not be loaded", error)
        false
    }

    external fun open(nativeDirectory: String, context: ByteArray): Long
    external fun multiply(handle: Long, left: IntArray, right: IntArray, columns: Int, modulus: Int): IntArray?
    external fun close(handle: Long)
}
