package io.github.ninbyo02.lami.asr.platform.haas

import android.content.Context
import android.os.Build
import io.github.ninbyo02.lami.BuildConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** The native encoder and TDT decoder share a single worker thread. */
internal class LamiHaasAsr(
    context: Context,
    runInCurrentProcess: Boolean = false,
    private val useCpuEncoder: Boolean = false,
) : AutoCloseable {
    private val root = directory(context.applicationContext)
    // The phone's large encoder must have its own GPU runtime and memory lifetime.
    private val remote = if (!runInCurrentProcess && arm64()) HaasRecognitionSession(context.applicationContext, useCpuEncoder) else null
    private val executor = if (remote == null) {
        Executors.newSingleThreadExecutor { task -> Thread(task, "lami-haas-asr") }
    } else null
    private val worker = executor?.asCoroutineDispatcher()
    private val closed = AtomicBoolean()
    private var handle = 0L
    private var vocabulary: HaasVocabulary? = null

    suspend fun prepare() {
        check(!closed.get()) { "Haas voice recognition is closed" }
        if (remote != null) remote.prepare() else withContext(checkNotNull(worker)) { open() }
    }

    suspend fun transcribe(samples: ShortArray): String {
        require(samples.size <= 2 * WINDOW_SAMPLES) { "Haas recording is too long" }
        check(!closed.get()) { "Haas voice recognition is closed" }
        if (remote != null) return remote.transcribe(samples)
        return withContext(checkNotNull(worker)) {
            open()
            val tokenizer = checkNotNull(vocabulary)
            buildString {
                for (start in samples.indices step WINDOW_SAMPLES) {
                    currentCoroutineContext().ensureActive()
                    val end = minOf(start + WINDOW_SAMPLES, samples.size)
                    if (end - start < MINIMUM_SAMPLES) break
                    val window = samples.copyOfRange(start, end)
                    try {
                        append(tokenizer.decode(recognizeNative(handle, window)))
                    } finally {
                        window.fill(0)
                    }
                }
            }
        }
    }

    private fun open() {
        check(!closed.get()) { "Haas voice recognition is closed" }
        if (handle != 0L) return
        require(complete(root)) { "Haas model files are missing" }
        for ((name, digest) in files) {
            val file = root.resolve(name)
            check(sha256(file) == digest) { "Haas model file failed verification: $name" }
        }
        val tokenizer = HaasVocabulary(JSONObject(root.resolve("tokenizer.json").readText()))
        System.loadLibrary("lami_haas_asr_jni")
        handle = openNative(root.path, useCpuEncoder)
        check(handle != 0L) { "Haas initialization failed" }
        vocabulary = tokenizer
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        if (remote != null) {
            remote.close()
            return
        }
        checkNotNull(executor).execute {
            try {
                if (handle != 0L) closeNative(handle)
            } finally {
                handle = 0L
                vocabulary = null
            }
        }
        checkNotNull(worker).close()
    }

    private external fun openNative(root: String, cpuEncoder: Boolean): Long
    private external fun recognizeNative(handle: Long, pcm: ShortArray): IntArray
    private external fun closeNative(handle: Long)

    companion object {
        const val SAMPLE_RATE = 16_000
        private const val WINDOW_SAMPLES = 10 * SAMPLE_RATE
        private const val MINIMUM_SAMPLES = 320
        private const val RELATIVE_DIRECTORY = "local_models/asr/haas-ja-v1.0"

        private val models = mapOf(
            "haas_ja_encoder_10s_f16.tflite" to "803d56c8cc9212ebbc8d8f5ae4adf8ef01a487a5c7e1d60ec13b96aab2207b46",
            "haas_ja_mel_10s.tflite" to "9d4d71433055c5358a93a51bf3fa9f022be7a6b9f8247d75f4ed306dcea6309b",
            "haas_ja_decoder_i8.tflite" to "8d6e4b7f328c3f4bafa6b7fe29eb6ccf06cd649fbd5abd52177cf6e99d6b5c09",
            "tokenizer.json" to "c4ddf320703f0cf43f2ec140bc64a3882124b90460bbe8416d116dd361baffc0",
        )
        private val emulatorRuntime = mapOf(
            "runtime/libLiteRt.so" to "cd855965438e55f50d0f6d0ddc2ca9557d1e0cb07aaf4d517e5b8aa89e27dfa7",
            "runtime/libLiteRtClGlAccelerator.so" to "7f66fdd7cc4ef93fed32dab81393fad2aabad7efbda5f392669c2f632db36a8e",
            "runtime/libLiteRtGpuAccelerator.so" to "7f66fdd7cc4ef93fed32dab81393fad2aabad7efbda5f392669c2f632db36a8e",
        )

        private val arm64Runtime = mapOf(
            "runtime/libLiteRt.so" to "e5b7e3413a8b428b1a1b669f368cf613058868bc7b63e10d0b9c2e6ba55c97d8",
            "runtime/libLiteRtClGlAccelerator.so" to "c200369269a3994b646a8d0ac56ff29127c6ce742abcfd345a7d478eab3b6c6d",
        )
        private fun arm64() = Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a"
        private fun emulator() = BuildConfig.DEBUG && Build.HARDWARE == "ranchu" &&
            Build.SUPPORTED_ABIS.firstOrNull() == "x86_64"
        private val files get() = models + if (arm64()) arm64Runtime else emulatorRuntime

        fun supported(context: Context): Boolean = (arm64() || emulator()) &&
            File(context.applicationInfo.nativeLibraryDir, "liblami_haas_asr_jni.so").isFile

        fun installed(context: Context): Boolean = supported(context) && complete(directory(context))

        // On a phone, installing the pinned bundle is the explicit opt-in.
        fun enabledByDefault(context: Context): Boolean = arm64() && installed(context)

        private fun directory(context: Context) = context.filesDir.canonicalFile.resolve(RELATIVE_DIRECTORY)

        private fun complete(root: File): Boolean = files.keys.all { name ->
            val file = root.resolve(name)
            file.canonicalFile == file && file.isFile
        }

        private fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(1024 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

/** The pinned SentencePiece vocabulary includes UTF-8 byte fallback for uncommon characters. */
private class HaasVocabulary(data: JSONObject) {
    private val pieces = data.getJSONArray("pieces").let { array -> List(array.length(), array::getString) }
    private val punctuation = data.getString("punctuation").toSet()

    init { require(pieces.size == 3_072) }

    fun decode(tokens: IntArray): String {
        val decoded = buildString {
            val bytes = ByteArrayOutputStream()
            fun flushBytes() {
                if (bytes.size() == 0) return
                append(bytes.toByteArray().toString(Charsets.UTF_8))
                bytes.reset()
            }
            for (id in tokens) {
                val piece = pieces[id]
                if (piece.length == 6 && piece.startsWith("<0x") && piece.endsWith('>')) {
                    bytes.write(piece.substring(3, 5).toInt(16))
                } else {
                    flushBytes()
                    append(if (piece == "<unk>") " ⁇ " else piece.replace('▁', ' '))
                }
            }
            flushBytes()
        }
        return buildString {
            for (char in decoded) {
                if (char in punctuation && lastOrNull()?.isWhitespace() == true) deleteCharAt(lastIndex)
                if (!char.isISOControl()) append(char)
            }
        }.trim()
    }
}
