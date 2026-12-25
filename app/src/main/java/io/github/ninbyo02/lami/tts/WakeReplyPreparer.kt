package io.github.ninbyo02.lami.tts

import android.content.Context
import android.util.Log
import io.github.ninbyo02.lami.laya.LayaChatTrial
import io.github.ninbyo02.lami.laya.LayaWakeReply
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.util.DebugTraceFile
import io.github.ninbyo02.lami.util.LocalModelFileVersion
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Prepare the original LAMI character voice or the currently selected speaker. */
internal class WakeReplyPreparer(
    context: Context,
    private val preferences: SettingsPreferences,
    private val voice: LamiSelectedVoiceEngine,
) {
    private val app = context.applicationContext
    private val cache = WakeReplyCache(app.cacheDir.resolve("wake-replies"))

    suspend fun prepareNext(command: String?): FloatArray? {
        val modelId = preferences.ttsVoiceModelIdFlow.first()
        val hasCommand = !command.isNullOrBlank()
        val choice = LayaChatTrial.chooseWakeReply(app, command)
        val fallback = if (hasCommand) LayaWakeReply.ACKNOWLEDGE else LayaWakeReply.INVITE
        val phrase = (choice ?: fallback).phrase
        Log.i(TAG, "wake_reply_choice source=${if (choice == null) "fallback" else "laya"} " +
            "variant=${WAKE_REPLY_PHRASES.indexOf(phrase)} has_command=$hasCommand")
        val samples = withTimeoutOrNull(SELECTED_VOICE_TIMEOUT_MS) { prepareSelected(modelId, phrase) }
            ?: withContext(Dispatchers.IO) { WakeReplyReferenceVoice.read(app, phrase) } ?: return null
        if (preferences.ttsVoiceModelIdFlow.first() == modelId) return samples
        samples.fill(0f)
        return null
    }

    private suspend fun prepareSelected(modelId: String, phrase: String): FloatArray? {
        // The platform voice can be changed by Android settings outside LAMI. Use its
        // current engine directly rather than persisting audio for an unknown speaker.
        val key = if (modelId == ANDROID_VOICE_MODEL_ID) null else voiceKey(modelId)
        val cached = key?.let { withContext(Dispatchers.IO) { cache.take(it, phrase) } }
        if (cached != null) {
            trace("wake_reply_cache_hit", modelId, phrase, cached)
            return cached
        }

        val samples = preparePhrase(modelId, phrase) ?: return null
        if (key != null) saveIfCurrent(modelId, key, phrase, samples)
        trace("wake_reply_prepared", modelId, phrase, samples)
        return samples
    }

    /** Called only while the chat is idle; cancellation yields the voice to interactive work. */
    suspend fun prewarm(modelId: String) {
        if (modelId == ANDROID_VOICE_MODEL_ID) return
        val key = voiceKey(modelId) ?: return
        for (reply in LayaWakeReply.entries) {
            val phrase = reply.phrase
            currentCoroutineContext().ensureActive()
            if (preferences.ttsVoiceModelIdFlow.first() != modelId) return
            if (withContext(Dispatchers.IO) { cache.contains(key, phrase) }) continue
            val samples = try {
                withTimeoutOrNull(20_000) { preparePhrase(modelId, phrase) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "wake_reply_prewarm_failed type=${failure.javaClass.simpleName}")
                null
            } catch (failure: LinkageError) {
                Log.w(TAG, "wake_reply_prewarm_failed type=${failure.javaClass.simpleName}")
                null
            }
            if (samples == null) continue
            try {
                if (!saveIfCurrent(modelId, key, phrase, samples)) return
                trace("wake_reply_cached", modelId, phrase, samples)
            } finally {
                samples.fill(0f)
            }
        }
    }

    private suspend fun preparePhrase(modelId: String, phrase: String): FloatArray? {
        val reference = withContext(Dispatchers.IO) {
            if (WakeReplyReferenceVoice.matches(app, modelId)) WakeReplyReferenceVoice.read(app, phrase) else null
        }
        val samples = reference ?: voice.prepareBackchannel(
            phrase, WAKE_REPLY_MAX_MS, expectedModelId = modelId,
        ) ?: return null
        if (reference != null) trace("wake_reply_lami_reference", modelId, phrase, samples)
        if (preferences.ttsVoiceModelIdFlow.first() == modelId) return samples
        samples.fill(0f)
        return null
    }

    private suspend fun saveIfCurrent(modelId: String, key: String, phrase: String, samples: FloatArray): Boolean {
        if (preferences.ttsVoiceModelIdFlow.first() != modelId || voiceKey(modelId) != key) return false
        return withContext(Dispatchers.IO) {
            try {
                cache.store(key, phrase, samples)
                true
            } catch (failure: Exception) {
                Log.w(TAG, "wake_reply_cache_write_failed type=${failure.javaClass.simpleName}")
                false
            }
        }
    }

    /** Model revisions use file metadata, not expensive hashing of the weights on every wake. */
    private suspend fun voiceKey(modelId: String): String? = withContext(Dispatchers.IO) {
        try {
            val models = app.filesDir.resolve("local_models")
            val audition = models.resolve("tts_audition")
            val roots = when {
                modelId.startsWith("supertonic3") -> listOf(audition.resolve("supertonic3"),
                    models.resolve("tts_acceleration/supertonic3")) +
                    app.filesDir.listFiles().orEmpty().filter { it.name.startsWith("supertonic3-") }
                modelId.startsWith("qwen3-") -> listOf(audition.resolve("qwen3"), models.resolve("lami_tts"))
                else -> listOf(audition.resolve("kokoro"), audition.resolve("kokoro-trained"))
            }
            wakeReplyHash(buildString {
                appendLine("wake-reply-v3-conversation-prosody")
                appendLine(modelId)
                appendLine(WAKE_REPLY_PHRASES.joinToString("|"))
                appendLine(LocalModelFileVersion.read(File(app.applicationInfo.sourceDir)))
                roots.flatMap { it.walkTopDown().maxDepth(8).filter(File::isFile).toList() }
                    .sortedBy(File::getAbsolutePath).forEach {
                        currentCoroutineContext().ensureActive()
                        appendLine(LocalModelFileVersion.read(it))
                    }
            })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w(TAG, "wake_reply_voice_version_failed type=${failure.javaClass.simpleName}")
            null
        }
    }

    private suspend fun trace(event: String, modelId: String, phrase: String, samples: FloatArray) = withContext(Dispatchers.IO) {
        val message = "$event model=$modelId variant=${WAKE_REPLY_PHRASES.indexOf(phrase)} " +
            "duration_ms=${samples.size * 1_000 / LamiPcmContract.SAMPLE_RATE}"
        Log.i(TAG, message)
        DebugTraceFile.append(app, "${System.currentTimeMillis()} [$TAG] $message")
    }

    private companion object {
        const val TAG = "LamiWakeWord"
        const val SELECTED_VOICE_TIMEOUT_MS = 950L
    }
}
