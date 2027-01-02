package io.github.ninbyo02.lami.viewmodels

import io.github.ninbyo02.lami.api.ServerHttpClient

import android.content.Context
import android.net.Uri
import android.util.Base64
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.util.RemoteChatAttachments
import io.github.ninbyo02.lami.util.validateUrlFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

internal enum class RemoteVideoSupport {
    SUPPORTED,
    UNSUPPORTED,
    UNAVAILABLE,
}

internal enum class RemoteVideoProbeFailure {
    DEFERRED,
    TIMEOUT,
    NETWORK,
    SERVER_ERROR,
    INVALID_RESPONSE,
    ANSWER_MISMATCH,
    INVALID_TARGET,
}

internal data class RemoteVideoProbeResult(
    val support: RemoteVideoSupport,
    val failure: RemoteVideoProbeFailure? = null,
    val httpCode: Int? = null,
)

private fun failedVideoProbe(failure: RemoteVideoProbeFailure, httpCode: Int? = null): RemoteVideoProbeResult =
    RemoteVideoProbeResult(RemoteVideoSupport.UNAVAILABLE, failure, httpCode)

private val videoClientConfig = OkHttpClient.Builder()
    .callTimeout(45, TimeUnit.SECONDS)
    .build()

private val videoProbeClient = ServerHttpClient(videoClientConfig)

private val manualVideoProbeClient = ServerHttpClient(videoClientConfig.newBuilder()
    .callTimeout(75, TimeUnit.SECONDS)
    .readTimeout(75, TimeUnit.SECONDS)
    .build())

private val videoHealthClient = ServerHttpClient(videoClientConfig.newBuilder()
    .callTimeout(5, TimeUnit.SECONDS)
    .build())

internal const val VIDEO_PROBE_PROMPT =
    "Which ordered sequence of colors fills the entire video, from the start to the end? " +
        "A: blue then red. B: red then blue. Answer A or B."

internal enum class VideoProbeSample(val resourceId: Int, val choice: String, val sequence: String) {
    BLUE_THEN_RED(R.raw.lemonade_video_probe, "A", "blue then red"),
    RED_THEN_BLUE(R.raw.lemonade_video_probe_reverse, "B", "red then blue"),
}

internal fun canProbeRemoteVideo(
    provider: RemoteProvider,
    baseUrl: String,
    modelName: String?,
    capabilities: ModelInputCapabilities?,
): Boolean = !modelName.isNullOrBlank() &&
    capabilities?.video != false &&
    remoteVideoProbeUrl(provider, baseUrl) != null

internal fun remoteVideoProbeUrl(provider: RemoteProvider, baseUrl: String): HttpUrl? =
    lemonadeVideoBaseUrl(provider, baseUrl)?.resolve("chat/completions")

private fun lemonadeVideoBaseUrl(provider: RemoteProvider, baseUrl: String): HttpUrl? {
    if (provider != RemoteProvider.LEMONADE || parseConnectionUrl(baseUrl) == null) return null
    val configuredUrl = provider.toOpenAiCompatibleConfig(baseUrl).baseUrl
    if (!validateUrlFormat(configuredUrl).isValid) return null
    val url = configuredUrl.toHttpUrlOrNull() ?: return null
    if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null) return null
    return url
}

/** Only explicit video declarations count. Lemonade's ordinary vision label covers still images. */
internal fun parseLemonadeVideoCapability(model: JSONObject): Boolean? {
    val modalities = model.optJSONObject("modalities")
    (modalities?.opt("video") as? Boolean)?.let { return it }
    val inputs = model.optJSONObject("architecture")?.optJSONArray("input_modalities")
    if (inputs?.anyString("video") == true) return true
    val labels = model.optJSONArray("labels") ?: return null
    return true.takeIf { labels.anyString("video-input") }
}

private fun JSONArray.anyString(value: String): Boolean = (0 until length()).any { opt(it) == value }

internal data class LemonadeVideoMetadata(
    val support: Boolean?,
    val unavailableReason: String?,
    val missingRequiredProjector: Boolean,
    val configurationKey: String?,
    val isProbeCandidate: Boolean,
)

internal fun readLemonadeVideoMetadata(model: JSONObject): LemonadeVideoMetadata {
    val recipe = model.nonBlankString("recipe")
    val vision = model.optJSONArray("labels")?.anyString("vision") == true ||
        model.optJSONObject("modalities")?.opt("vision") == true
    val declaredVideo = parseLemonadeVideoCapability(model)
    val checkpoints = model.optJSONObject("checkpoints")
    val checkpointStatus = model.optJSONArray("checkpoint_status")
    val projectorStatus = (0 until (checkpointStatus?.length() ?: 0))
        .mapNotNull { checkpointStatus?.optJSONObject(it) }
        .firstOrNull { it.opt("type") == "mmproj" }
    val missingRequiredProjector = projectorStatus?.opt("required") == true &&
        projectorStatus.opt("present") == false
    val registeredProjector = !checkpoints?.nonBlankString("mmproj").isNullOrBlank() ||
        !model.nonBlankString("mmproj").isNullOrBlank() || projectorStatus != null
    val hasProjector = projectorStatus?.opt("present") != false && registeredProjector
    val mainCheckpoint = checkpoints?.nonBlankString("main") ?: model.nonBlankString("checkpoint")
    val options = model.optJSONObject("recipe_options")
    // The modern Lemonade registry lists every configured checkpoint. Legacy rows may omit the map.
    val absentProjector = recipe == "llamacpp" && checkpoints?.nonBlankString("main") != null &&
        !vision && !registeredProjector && (options != null && !options.has("llamacpp_args"))
    val unavailableReason = when {
        missingRequiredProjector -> "サーバーに動画用ファイル（mmproj）がありません"
        declaredVideo == false -> "サーバーがこのモデルの動画入力を無効と報告しています"
        declaredVideo != true && absentProjector -> "このモデルには動画用ファイル（mmproj）が登録されていません"
        else -> null
    }
    val support = if (unavailableReason != null) false else declaredVideo
    return LemonadeVideoMetadata(
        support = support,
        unavailableReason = unavailableReason,
        missingRequiredProjector = missingRequiredProjector,
        configurationKey = if (recipe == null || mainCheckpoint == null) null else {
            val files = JSONObject().put("main", mainCheckpoint)
            for (role in listOf("mmproj", "draft")) {
                files.put(role, checkpoints?.nonBlankString(role) ?: model.nonBlankString(role) ?: JSONObject.NULL)
            }
            val fileAvailability = JSONObject()
            for (index in 0 until (checkpointStatus?.length() ?: 0)) {
                val entry = checkpointStatus?.optJSONObject(index) ?: continue
                val type = entry.nonBlankString("type") ?: continue
                if (type in listOf("main", "mmproj", "draft")) {
                    fileAvailability.put(type, JSONObject().put("present", entry.opt("present"))
                        .put("required", entry.opt("required")))
                }
            }
            videoConfigurationKey(JSONObject()
                .put("recipe", recipe)
                .put("checkpoints", files)
                .put("checkpoint_status", fileAvailability)
                .put("recipe_options", options ?: JSONObject()))
        },
        isProbeCandidate = support == null && (vision || hasProjector),
    )
}

private fun JSONObject.nonBlankString(name: String): String? =
    (opt(name) as? String)?.takeIf { it.isNotBlank() }

private fun videoConfigurationKey(value: JSONObject): String =
    MessageDigest.getInstance("SHA-256").digest(canonicalVideoJson(value).toByteArray(Charsets.UTF_8))
        .joinToString(separator = "") { "%02x".format(it) }

private fun canonicalVideoJson(value: Any?): String = when (value) {
    is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") { key ->
        "${JSONObject.quote(key)}:${canonicalVideoJson(value.opt(key))}"
    }
    is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonicalVideoJson(value.opt(it)) }
    is String -> JSONObject.quote(value)
    else -> value.toString()
}

internal data class LemonadeVideoReadyModel(val serverVersion: String?)

internal suspend fun fetchIdleLemonadeVideoModel(baseUrl: String, modelName: String): LemonadeVideoReadyModel? {
    if (modelName.isBlank()) return null
    val provider = RemoteProvider.LEMONADE
    val url = lemonadeVideoBaseUrl(provider, baseUrl)?.resolve("health") ?: return null
    val request = Request.Builder()
        .url(url)
        .header("Accept", "application/json")
        .apply {
            provider.toOpenAiCompatibleConfig(baseUrl).defaultApiKey?.let { header("Authorization", "Bearer $it") }
        }
        .get()
        .build()
    return videoHealthClient.readVideoResponse(
        request,
        maxBytes = 256 * 1024L,
        onReadFailure = { _, _ -> null },
    ) { code, body ->
        if (code in 200..299) parseIdleLemonadeVideoModel(body, modelName) else null
    }
}

internal fun parseIdleLemonadeVideoModel(response: String, modelName: String): LemonadeVideoReadyModel? {
    if (modelName.isBlank()) return null
    val health = runCatching { JSONObject(response) }.getOrNull() ?: return null
    if (health.opt("status") != "ok") return null
    val loaded = health.optJSONArray("all_models_loaded") ?: return null
    val selected = (0 until loaded.length()).asSequence().mapNotNull(loaded::optJSONObject)
        .singleOrNull { it.opt("model_name") == modelName } ?: return null
    if (selected.opt("status") != "ready" || selected.opt("loaded") == false ||
        selected.opt("is_busy") != false || selected.opt("is_streaming") != false ||
        selected.opt("backend_alive") == false || selected.nonBlankString("backend_health")?.let { it != "ready" } == true
    ) return null
    return LemonadeVideoReadyModel(serverVersion = health.nonBlankString("version"))
}

/**
 * Sends two bundled clips with opposite color sequences to the selected model.
 * Requiring both answers rules out a server that skips the videos and gives the same answer.
 */
internal suspend fun probeRemoteVideoSupport(
    context: Context,
    provider: RemoteProvider,
    baseUrl: String,
    modelName: String,
    manual: Boolean = false,
    beforeSample: suspend (VideoProbeSample) -> Boolean = { true },
): RemoteVideoProbeResult {
    val url = remoteVideoProbeUrl(provider, baseUrl)
    if (url == null || modelName.isBlank()) return failedVideoProbe(RemoteVideoProbeFailure.INVALID_TARGET)
    val apiKey = provider.toOpenAiCompatibleConfig(baseUrl).defaultApiKey
    val client = if (manual) manualVideoProbeClient else videoProbeClient
    return verifyRemoteVideoSamples(beforeSample) { sample ->
        probeRemoteVideoSample(context, client, url, apiKey, modelName, sample)
    }
}

internal suspend fun verifyRemoteVideoSamples(
    beforeSample: suspend (VideoProbeSample) -> Boolean = { true },
    probe: suspend (VideoProbeSample) -> RemoteVideoProbeResult,
): RemoteVideoProbeResult {
    for (sample in VideoProbeSample.entries) {
        if (!beforeSample(sample)) return failedVideoProbe(RemoteVideoProbeFailure.DEFERRED)
        val result = probe(sample)
        if (result.support != RemoteVideoSupport.SUPPORTED) return result
    }
    return RemoteVideoProbeResult(RemoteVideoSupport.SUPPORTED)
}

internal suspend fun probeRemoteVideoAudioSupport(
    context: Context,
    provider: RemoteProvider,
    baseUrl: String,
    modelName: String,
    transcribesVideoAudioSeparately: Boolean,
): RemoteVideoProbeResult {
    val url = remoteVideoProbeUrl(provider, baseUrl)
    if (url == null || modelName.isBlank()) return failedVideoProbe(RemoteVideoProbeFailure.INVALID_TARGET)
    var sampleFile: File? = null
    var prepared: RemoteChatAttachments? = null
    val uploadContext = currentCoroutineContext()
    return try {
        val payload = withContext(Dispatchers.IO) {
            val source = File.createTempFile("video-audio-check-", ".mp4", context.cacheDir)
            sampleFile = source
            context.resources.openRawResource(VideoAudioProbeSample.resourceId).use { input ->
                source.outputStream().use { input.copyTo(it) }
            }
            currentCoroutineContext().ensureActive()
            val attachments = RemoteChatAttachments.prepare(
                context, imageUris = emptyList(), audioUri = null, videoUri = Uri.fromFile(source), includeVideoAudio = true,
            )
            prepared = attachments
            val video = attachments.videoFile ?: return@withContext null
            val wav = attachments.base64Audio ?: return@withContext null
            val request = buildRemoteVideoAudioProbeRequest(modelName, STREAMED_MP4_DATA, wav, transcribesVideoAudioSeparately)
            request.toOpenAiCompatibleRequestBody(video.takeUnless { transcribesVideoAudioSeparately }) {
                uploadContext.ensureActive()
            }
        } ?: return failedVideoProbe(RemoteVideoProbeFailure.INVALID_RESPONSE)
        val apiKey = provider.toOpenAiCompatibleConfig(baseUrl).defaultApiKey
        manualVideoProbeClient.sendVideoProbeRequest(url, apiKey, payload, ::interpretRemoteVideoAudioProbeResponse)
    } catch (_: IOException) {
        failedVideoProbe(RemoteVideoProbeFailure.INVALID_RESPONSE)
    } finally {
        prepared?.delete()
        withContext(Dispatchers.IO + NonCancellable) { sampleFile?.delete() }
    }
}

internal fun buildRemoteVideoAudioProbeRequest(
    modelName: String,
    base64Mp4: String,
    base64Wav: String,
    transcribesVideoAudioSeparately: Boolean,
): JSONObject = if (transcribesVideoAudioSeparately) {
    // The production two-pass path also transcribes WAV by itself before adding the text to the visual request.
    buildLemonadeVideoAudioTranscriptionRequest(modelName, base64Wav)
} else {
    buildOpenAiCompatibleChatRequest(
        model = modelName,
        prompt = promptWithExtractedVideoAudio(VideoAudioProbeSample.prompt),
        base64Wav = base64Wav,
        base64Mp4 = base64Mp4,
        includesExtractedVideoAudio = true,
    ).put("stream", false)
        .put("temperature", 0)
        .put("max_tokens", 128)
        .put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
}

private suspend fun probeRemoteVideoSample(
    context: Context,
    client: ServerHttpClient,
    url: HttpUrl,
    apiKey: String?,
    modelName: String,
    sample: VideoProbeSample,
): RemoteVideoProbeResult {
    val clip = withContext(Dispatchers.IO) {
        context.resources.openRawResource(sample.resourceId).use { it.readBytes() }
    }
    val requestJson = buildOpenAiCompatibleChatRequest(
        model = modelName,
        prompt = VIDEO_PROBE_PROMPT,
        base64Mp4 = Base64.encodeToString(clip, Base64.NO_WRAP),
    ).put("stream", false)
        .put("temperature", 0)
        .put("max_tokens", 128)
        .put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
    return client.sendVideoProbeRequest(url, apiKey, requestJson.toOpenAiCompatibleRequestBody()) { code, body ->
        interpretRemoteVideoProbeResponse(code, body, sample)
    }
}

private suspend fun ServerHttpClient.sendVideoProbeRequest(
    url: HttpUrl,
    apiKey: String?,
    payload: RequestBody,
    parse: (Int, String) -> RemoteVideoProbeResult,
): RemoteVideoProbeResult {
    val request = Request.Builder()
        .url(url)
        .header("Accept", "application/json")
        .apply { apiKey?.let { header("Authorization", "Bearer $it") } }
        .post(payload)
        .build()

    return readVideoResponse(
        request,
        maxBytes = 64 * 1024L,
        onReadFailure = ::failedVideoProbe,
        parse = parse,
    )
}

private suspend fun <T> ServerHttpClient.readVideoResponse(
    request: Request,
    maxBytes: Long,
    onReadFailure: (RemoteVideoProbeFailure, Int?) -> T,
    parse: (Int, String) -> T,
): T = suspendCancellableCoroutine { continuation ->
    val call = newCall(request)
    continuation.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            continuation.resume(onReadFailure(classifyVideoProbeIOException(e), null))
        }

        override fun onResponse(call: Call, response: Response) {
            val result = response.use {
                val code = it.code
                val bodyFailure = if (it.isSuccessful) RemoteVideoProbeFailure.INVALID_RESPONSE
                    else RemoteVideoProbeFailure.SERVER_ERROR
                val source = it.body?.source() ?: return@use onReadFailure(bodyFailure, code)
                try {
                    if (source.request(maxBytes + 1L)) return@use onReadFailure(bodyFailure, code)
                    parse(code, source.readUtf8())
                } catch (error: IOException) {
                    val failure = if (it.isSuccessful) classifyVideoProbeIOException(error) else bodyFailure
                    onReadFailure(failure, code)
                }
            }
            continuation.resume(result)
        }
    })
}

internal fun classifyVideoProbeIOException(error: IOException): RemoteVideoProbeFailure =
    if (error is SocketTimeoutException ||
        (error is InterruptedIOException && error.message.equals("timeout", ignoreCase = true))
    ) RemoteVideoProbeFailure.TIMEOUT else RemoteVideoProbeFailure.NETWORK

private val probeAnswer = Regex(
    """(?:(?:the )?(?:correct )?answer(?: is|:)\s*)?\(?([AB])\)?(?:\s*[:.—-]\s*(blue then red|red then blue))?[.!]?""",
    RegexOption.IGNORE_CASE,
)

private val standaloneProbeAnswer = Regex("""answer(?:\s+is)?[:\s]+\(?([AB])\)?[.!]?""", RegexOption.IGNORE_CASE)
private val competingProbeAnswer = Regex(
    """\b(?:answer\s+(?:is\s+)?[AB]\b|answer\s*:\s*[AB]\b|[AB]\s*[:.)-]\s*(?:blue|red)\b)""",
    RegexOption.IGNORE_CASE,
)
private val describedProbeSequence = Regex(
    """\b(blue|red)(?:\s+screen)?\s*(?:,?\s+(?:(?:and\s+)?then|followed by)\s+|(?:→|->)\s*)""" +
        """(?:(?:switches|changes)\s+to\s+)?(?:a\s+)?(blue|red)\b""",
    RegexOption.IGNORE_CASE,
)

internal fun matchesVideoProbeAnswer(content: String, sample: VideoProbeSample): Boolean {
    val normalized = content.replace("**", "").trim()
    val lines = normalized.lines().map(String::trim).filter(String::isNotEmpty)
    val answers = lines.map { probeAnswer.matchEntire(it) ?: standaloneProbeAnswer.matchEntire(it) }
    if (answers.firstOrNull() == null && answers.lastOrNull() == null) return false
    // Some models state the answer before explaining it, then repeat it at the end.
    // Every explicit answer and color sequence must still agree with the clip.
    if (answers.filterNotNull().any { match ->
            val choice = match.groupValues[1]
            val sequence = match.groupValues.getOrNull(2).orEmpty()
            !choice.equals(sample.choice, ignoreCase = true) ||
                (sequence.isNotEmpty() && !sequence.equals(sample.sequence, ignoreCase = true))
        }
    ) return false
    val explanation = lines.filterIndexed { index, _ -> answers[index] == null }
    if (explanation.any { competingProbeAnswer.containsMatchIn(it) }) return false
    return describedProbeSequence.findAll(explanation.joinToString(" ")).all { sequence ->
        val (start, end) = sequence.destructured
        "$start then $end".equals(sample.sequence, ignoreCase = true)
    }
}

internal fun interpretRemoteVideoProbeResponse(
    httpCode: Int,
    response: String,
    sample: VideoProbeSample,
): RemoteVideoProbeResult {
    val json = runCatching { JSONObject(response) }.getOrNull()
    if (httpCode in 200..299) {
        val content = json?.videoProbeContent()
            ?: return failedVideoProbe(RemoteVideoProbeFailure.INVALID_RESPONSE, httpCode)
        return if (matchesVideoProbeAnswer(content, sample)) RemoteVideoProbeResult(RemoteVideoSupport.SUPPORTED)
        else failedVideoProbe(RemoteVideoProbeFailure.ANSWER_MISMATCH, httpCode)
    }
    val error = json.videoProbeError()
    val explicitVideoRejection = error == "video input is not supported" ||
        error.startsWith("video input is not supported - hint:") ||
        error == "video decoding is not supported" ||
        error == "content part type must be text, image_url, or video_url"
    return if (
        when (httpCode) {
            400, 415, 422, 501 -> explicitVideoRejection || "unsupported content[].type" in error
            500 -> explicitVideoRejection
            else -> false
        }
    ) RemoteVideoProbeResult(RemoteVideoSupport.UNSUPPORTED)
    else failedVideoProbe(RemoteVideoProbeFailure.SERVER_ERROR, httpCode)
}

internal fun interpretRemoteVideoAudioProbeResponse(httpCode: Int, response: String): RemoteVideoProbeResult {
    val json = runCatching { JSONObject(response) }.getOrNull()
    if (httpCode in 200..299) {
        val content = json?.videoProbeContent()
            ?: return failedVideoProbe(RemoteVideoProbeFailure.INVALID_RESPONSE, httpCode)
        return if (VideoAudioProbeSample.matchesAnswer(content)) RemoteVideoProbeResult(RemoteVideoSupport.SUPPORTED)
        else failedVideoProbe(RemoteVideoProbeFailure.ANSWER_MISMATCH, httpCode)
    }
    val error = json.videoProbeError()
    val explicitAudioRejection = error == "audio input is not supported" ||
        error.startsWith("audio input is not supported - hint:") ||
        error == "audio decoding is not supported"
    return if (httpCode in setOf(400, 415, 422, 500, 501) && explicitAudioRejection) {
        RemoteVideoProbeResult(RemoteVideoSupport.UNSUPPORTED)
    } else {
        failedVideoProbe(RemoteVideoProbeFailure.SERVER_ERROR, httpCode)
    }
}

private fun JSONObject.videoProbeContent(): String? =
    optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.nonBlankString("content")

private fun JSONObject?.videoProbeError(): String = this?.optJSONObject("error")?.optString("message").orEmpty()
    .ifBlank { this?.opt("error") as? String ?: this?.optString("message").orEmpty() }
    .trim().lowercase()
