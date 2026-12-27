package io.github.ninbyo02.lami.tts

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.sqrt

internal val WAKE_REPLY_PHRASES = listOf("はい！", "はーい！", "どうぞ！", "何でしょう？", "はい、どうぞ。", "なーに？", "どうしたの？")
internal const val WAKE_REPLY_MAX_MS = 1_800
private const val WAKE_REPLY_MAX_SAMPLES = LamiPcmContract.SAMPLE_RATE * WAKE_REPLY_MAX_MS / 1_000
internal const val WAKE_REPLY_MAX_BYTES = WAKE_REPLY_MAX_SAMPLES * Float.SIZE_BYTES

/** A small, disposable bank of previously synthesized replies for one voice revision. */
internal class WakeReplyCache(private val root: File) {
    fun contains(voiceKey: String, phrase: String): Boolean = read(clipFile(voiceKey, phrase)) != null

    fun take(voiceKey: String, phrase: String): FloatArray? = synchronized(lock) {
        val samples = read(clipFile(voiceKey, phrase)) ?: return@synchronized null
        directory(voiceKey).setLastModified(System.currentTimeMillis())
        samples
    }

    fun store(voiceKey: String, phrase: String, samples: FloatArray) = synchronized(lock) {
        requireNotNull(wakeReplyPlaybackGain(samples)) { "Invalid or inaudible wake reply" }
        val directory = directory(voiceKey)
        if (!directory.exists() && !directory.mkdirs()) throw IOException("Cannot create wake reply cache")
        val bytes = ByteBuffer.allocate(samples.size * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        bytes.asFloatBuffer().put(samples)
        writeAtomically(clipFile(voiceKey, phrase), bytes.array())
        directory.setLastModified(System.currentTimeMillis())
        // Limit disk use even if the local model or app is updated repeatedly.
        root.listFiles().orEmpty().filter { it.isDirectory && it != directory }
            .sortedByDescending(File::lastModified).drop(MAX_BANKS - 1).forEach { it.deleteRecursively() }
    }

    private fun directory(voiceKey: String): File = root.resolve(wakeReplyHash(voiceKey))

    private fun clipFile(voiceKey: String, phrase: String): File {
        val index = WAKE_REPLY_PHRASES.indexOf(phrase)
        require(index >= 0)
        return directory(voiceKey).resolve("reply-$index.f32le")
    }

    private fun read(file: File): FloatArray? = try {
        val size = file.length()
        if (size in Float.SIZE_BYTES.toLong()..WAKE_REPLY_MAX_BYTES.toLong() && size % Float.SIZE_BYTES == 0L) {
            val bytes = file.readBytes()
            require(bytes.size.toLong() == size)
            decodeWakeReplyPcm(bytes)
        } else null
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val temporary = File.createTempFile("reply-", ".tmp", target.parentFile)
        try {
            temporary.writeBytes(bytes)
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temporary.delete()
        }
    }

    private companion object {
        val lock = Any()
        const val MAX_BANKS = 4
    }
}

internal fun decodeWakeReplyPcm(bytes: ByteArray): FloatArray? {
    if (bytes.size !in Float.SIZE_BYTES..WAKE_REPLY_MAX_BYTES || bytes.size % Float.SIZE_BYTES != 0) return null
    val samples = FloatArray(bytes.size / Float.SIZE_BYTES)
    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(samples)
    if (wakeReplyPlaybackGain(samples) != null) return samples
    samples.fill(0f)
    return null
}

/** Match short replies by RMS, leaving headroom for their loudest sample. */
internal fun wakeReplyPlaybackGain(samples: FloatArray, wiredVoiceModelId: String? = null): Float? {
    if (samples.isEmpty() || samples.size > WAKE_REPLY_MAX_SAMPLES) return null
    var peak = 0f
    var energy = 0.0
    for (sample in samples) {
        if (!sample.isFinite() || sample !in -1f..1f) return null
        peak = maxOf(peak, abs(sample))
        energy += sample.toDouble() * sample
    }
    if (peak == 0f) return null
    val rms = sqrt(energy / samples.size).toFloat()
    val gain = minOf(0.16f / rms, 0.9f / peak, 8f)
    // Reject effectively silent synthesis rather than playing amplified noise.
    if (rms * gain < 0.04f) return null
    return if (wiredVoiceModelId != null) minOf(gain, wiredWakeReplyRms(wiredVoiceModelId) / rms) else gain
}

/** Match the median loudness of archived chat speech for each model. Light5 is the default reference. */
private fun wiredWakeReplyRms(modelId: String): Float = when (modelId) {
    QWEN_LAMI_VOICE_MODEL_ID, QWEN_LAMI_GPU_VOICE_MODEL_ID, QWEN_LAMI_REALTIME_VOICE_MODEL_ID -> 0.059f
    "irodori-tts:pdd2-cpu", "irodori-tts:pdd2-hybrid" -> 0.14f
    else -> 0.094f
}

internal fun wakeReplyHash(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
