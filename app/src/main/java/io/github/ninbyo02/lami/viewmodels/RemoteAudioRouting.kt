package io.github.ninbyo02.lami.viewmodels

import android.content.Context
import android.os.Build
import io.github.ninbyo02.lami.api.ServerHttpClient
import io.github.ninbyo02.lami.api.bearerToken
import io.github.ninbyo02.lami.litert.LiteRtLmModelCapabilities
import io.github.ninbyo02.lami.ui.screens.home.LiteRtLmMediaRoute
import io.github.ninbyo02.lami.ui.screens.home.LiteRtMediaBackend
import io.github.ninbyo02.lami.ui.screens.home.LocalInferenceEngineHolder
import io.github.ninbyo02.lami.ui.screens.home.NPU_S1_PERSISTENT_ENGINE_OFFICIAL_TOTAL_TOKEN_LIMIT
import io.github.ninbyo02.lami.ui.screens.home.NpuImageInputPolicy
import io.github.ninbyo02.lami.ui.screens.home.NpuKotlinConversationProductRoute
import io.github.ninbyo02.lami.ui.screens.home.RemoteControlChatModelLease
import io.github.ninbyo02.lami.ui.screens.home.mediaBackends
import io.github.ninbyo02.lami.ui.screens.home.targetsSm8750
import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject

internal data class RemoteAudioRoute(val provider: RemoteProvider, val transcribeLocally: Boolean)

private const val AUDIO_MODEL_PROBE_TIMEOUT_MS = 3_000L
private const val MAX_AUDIO_MODEL_PROBE_BYTES = 128 * 1024L
private val audioModelProbeClient = ServerHttpClient(OkHttpClient.Builder()
    .callTimeout(AUDIO_MODEL_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    .build())

internal suspend fun resolveRemoteAudioRoute(
    provider: RemoteProvider,
    baseUrl: String,
    connection: StrataConnectionSettings,
    model: String,
): RemoteAudioRoute {
    if (provider != RemoteProvider.OPENAI_COMPATIBLE) {
        return RemoteAudioRoute(provider, provider == RemoteProvider.LM_STUDIO || provider == RemoteProvider.CODEX)
    }
    return withTimeoutOrNull(AUDIO_MODEL_PROBE_TIMEOUT_MS) {
        probeCompatibleAudioRoute(baseUrl, connection, model)
    } ?: RemoteAudioRoute(provider, transcribeLocally = true)
}

private suspend fun probeCompatibleAudioRoute(
    baseUrl: String,
    connection: StrataConnectionSettings,
    model: String,
): RemoteAudioRoute? {
    val nativeUrl = lmStudioNativeModelsUrl(baseUrl) ?: return null
    val api = RemoteProvider.OPENAI_COMPATIBLE.toOpenAiCompatibleConfig(baseUrl, connection)
    val modelsUrl = parseConnectionUrl(api.baseUrl)?.resolve("models") ?: return null
    val nativeModels = readAudioModelList(nativeUrl, api.defaultApiKey.takeIf { nativeUrl == modelsUrl })
    if (nativeModels != null && isLmStudioNativeModelsResponse(nativeModels)) {
        return RemoteAudioRoute(RemoteProvider.LM_STUDIO, transcribeLocally = true)
    }

    val compatibleModels = if (nativeUrl == modelsUrl) nativeModels else readAudioModelList(modelsUrl, api.defaultApiKey)
    if (compatibleModels != null && confirmsLlamaCppModel(compatibleModels, model)) {
        return RemoteAudioRoute(RemoteProvider.OPENAI_COMPATIBLE, transcribeLocally = false)
    }
    return null
}

internal fun lmStudioNativeModelsUrl(baseUrl: String): HttpUrl? {
    val url = parseConnectionUrl(baseUrl) ?: return null
    val path = url.encodedPath.trimEnd('/')
    val apiSuffix = listOf("/api/v0", "/api/v1", "/v1").firstOrNull(path::endsWith)
    val prefix = path.removeSuffix(apiSuffix.orEmpty())
    return url.newBuilder().encodedPath("$prefix/api/v1/models").query(null).fragment(null).build()
}

internal fun isLmStudioNativeModelsResponse(body: String): Boolean {
    val models = runCatching { JSONObject(body).optJSONArray("models") }.getOrNull() ?: return false
    return (0 until models.length()).any { index ->
        val model = models.optJSONObject(index) ?: return@any false
        model.optString("type") in listOf("llm", "embedding", "decision") &&
            model.optString("key").isNotBlank() && model.optString("publisher").isNotBlank() &&
            model.optJSONArray("loaded_instances") != null
    }
}

private fun confirmsLlamaCppModel(body: String, modelId: String): Boolean {
    // LM Studio also serves OpenAI-compatible model listings. Require llama.cpp metadata for the selected model.
    val models = runCatching { JSONObject(body).optJSONArray("data") }.getOrNull() ?: return false
    return (0 until models.length()).any { index ->
        val model = models.optJSONObject(index) ?: return@any false
        model.optString("id") == modelId && model.optString("object") == "model" &&
            model.optString("owned_by") == "llamacpp" && (model.has("meta") || model.optJSONObject("architecture") != null)
    }
}

private suspend fun readAudioModelList(url: HttpUrl, apiKey: String?): String? {
    val request = Request.Builder().url(url).header("Accept", "application/json").bearerToken(apiKey).build()
    return suspendCancellableCoroutine { continuation ->
        val call = audioModelProbeClient.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resume(null)
            }

            override fun onResponse(call: Call, response: Response) {
                val body = response.use {
                    if (!it.isSuccessful) return@use null
                    val source = it.body?.source() ?: return@use null
                    try {
                        if (source.request(MAX_AUDIO_MODEL_PROBE_BYTES + 1)) null else source.readUtf8()
                    } catch (_: IOException) {
                        null
                    }
                }
                continuation.resume(body)
            }
        })
    }
}

private const val TRANSCRIPTION_PROMPT =
    "添付した音声の発話を、話者が使った言語のまま、順番どおりに文字起こししてください。" +
        "翻訳、要約、回答、解説をせず、文字起こしだけを返してください。" +
        "発話が聞こえない場合は [NO_SPEECH] とだけ返してください。"

internal const val NO_SPEECH_TRANSCRIPT = "[NO_SPEECH]"

internal suspend fun transcribeRemoteAudioLocally(
    context: Context,
    audioFile: File,
    genericModelPath: String?,
    npuModelPath: String?,
): String {
    val models = withContext(Dispatchers.IO) {
        listOfNotNull(genericModelPath, npuModelPath).distinct().mapNotNull { path ->
            if (!path.endsWith(".litertlm", ignoreCase = true)) return@mapNotNull null
            LiteRtLmModelCapabilities.inspect(File(path))?.let { path to it }
        }
    }
    val genericRoutes = models.mapNotNull { (path, capabilities) ->
        LiteRtLmMediaRoute.resolve(path, capabilities, PreferredBackendDryRunSetting.DEFAULT)
            ?.takeIf { it.mediaBackends.audio != null }
    }
    val npuRoute = if (NpuKotlinConversationProductRoute.enabled) models.firstNotNullOfOrNull { (path, capabilities) ->
        val knownPackage = NpuImageInputPolicy.isSm8750Package(path)
        val mediaBackends = capabilities.mediaBackends()
        if (mediaBackends.audio != null && capabilities.targetsSm8750(Build.SOC_MODEL, knownPackage)) {
            LiteRtLmMediaRoute(
                path, listOf(LiteRtMediaBackend.NPU), mediaBackends,
                maxNumTokens = NPU_S1_PERSISTENT_ENGINE_OFFICIAL_TOTAL_TOKEN_LIMIT.takeIf { knownPackage },
            )
        } else {
            null
        }
    } else null
    val routes = genericRoutes + listOfNotNull(npuRoute)
    if (routes.isEmpty()) {
        throw IOException("音声を送るには、設定で音声入力に対応する LiteRT-LM モデルを登録してください。")
    }

    return RemoteControlChatModelLease.runMaintenance {
        LocalInferenceEngineHolder.getInstance(context).clear(reason = "remote-audio-transcription")
        NpuKotlinConversationProductRoute.reset("remote-audio-transcription")
        var lastFailure: Exception? = null
        for (route in routes) {
            try {
                val (transcript, _) = route.generate(
                    context, TRANSCRIPTION_PROMPT, emptyList(), emptyList(), audioFile,
                ) {}
                return@runMaintenance requireTranscript(transcript)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (empty: NoSpeechException) {
                throw empty
            } catch (failure: Exception) {
                lastFailure = failure
            }
        }
        throw IOException("音声を文字起こしできませんでした。音声ファイルと端末内モデルを確認してください。", lastFailure)
    }
}

private class NoSpeechException : IOException("文字起こしできる発話が音声に見つかりませんでした。")

private fun requireTranscript(output: String): String {
    val transcript = output.trim()
    if (transcript.isBlank() || transcript.equals(NO_SPEECH_TRANSCRIPT, ignoreCase = true)) throw NoSpeechException()
    return transcript
}

internal fun promptWithRemoteAudioTranscript(prompt: String, transcript: String): String =
    "$prompt\n\n添付音声の文字起こし\n$transcript"
