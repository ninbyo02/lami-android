package io.github.ninbyo02.lami.tts

import android.content.Context
import java.io.File
import java.security.MessageDigest

/** The original trained LAMI character voice for the models derived from that speaker. */
internal object WakeReplyReferenceVoice {
    // The accepted Supertonic Light5 speaker was trained against lami_cute Qwen speech.
    private const val SUPERTONIC_STYLE_SHA256 = "45caed700f66663368ee21a6ca3f93e98d5d1461a397596004e40930ca9aa159"
    private const val QWEN_VOICE_BUNDLE_SHA256 = "0f9f647a3c2c39d7682b8769ef3bc8aa8327f93742e8ba59b2d35f1ec31c2bca"
    private const val ASSET_DIRECTORY = "wake_word/lami_replies"

    fun matches(context: Context, modelId: String): Boolean = when {
        modelId.isSupertonicLight5Voice() -> {
            val managed = context.filesDir.resolve("local_models/tts_audition/supertonic3/light5")
            val legacy = context.filesDir.resolve("supertonic3-light5")
            val directory = if (managed.exists() || !legacy.isDirectory) managed else legacy
            hasIdentity(directory.resolve("voice.bin"), 517_168L, SUPERTONIC_STYLE_SHA256)
        }
        modelId == QWEN_LAMI_VOICE_MODEL_ID || modelId == QWEN_LAMI_GPU_VOICE_MODEL_ID ||
            modelId == QWEN_LAMI_REALTIME_VOICE_MODEL_ID -> {
            val models = context.filesDir.resolve("local_models")
            val managed = models.resolve("tts_audition/qwen3/lami-cute")
            val legacy = models.resolve("lami_tts/prepared_hai")
            val directory = if (managed.exists() || !legacy.exists()) managed else legacy
            hasIdentity(directory.resolve("voice-text-bundle.json"), 1_330_504L, QWEN_VOICE_BUNDLE_SHA256)
        }
        else -> false
    }

    fun read(context: Context, phrase: String): FloatArray? {
        val index = WAKE_REPLY_PHRASES.indexOf(phrase)
        if (index < 0) return null
        return runCatching {
            context.assets.open("$ASSET_DIRECTORY/reply-$index.f32le").use { input ->
                decodeWakeReplyPcm(input.readNBytes(WAKE_REPLY_MAX_BYTES + 1))
            }
        }.getOrNull()
    }

    private fun hasIdentity(file: File, size: Long, expected: String): Boolean = runCatching {
        file.isFile && file.length() == size && MessageDigest.getInstance("SHA-256")
            .digest(file.readBytes()).joinToString("") { "%02x".format(it) } == expected
    }.getOrDefault(false)
}
