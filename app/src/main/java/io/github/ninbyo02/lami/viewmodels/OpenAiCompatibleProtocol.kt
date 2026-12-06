package io.github.ninbyo02.lami.viewmodels

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

enum class RemoteProvider(
    val storageValue: String,
    val displayName: String,
    val description: String,
) {
    OLLAMA(
        storageValue = "ollama",
        displayName = "Ollama",
        description = "Ollama の /api/chat と /api/tags を使います。",
    ),
    OPENAI_COMPATIBLE(
        storageValue = "openai_compatible",
        displayName = "OpenAI互換",
        description = "OpenAI互換の /v1/chat/completions と /v1/models を使います。",
    ),
    LEMONADE(
        storageValue = "lemonade",
        displayName = "Lemonade",
        description = "Lemonade Server 向け。例: http://PC-IP:13305/api/v1。APIキーは通常 lemonade で未使用です。",
    ),
    STRATA(
        storageValue = "strata",
        displayName = "Strata",
        description = "Strata サーバー向け。標準ポートは 8080 です。",
    ),
    CODEX(
        storageValue = "codex",
        displayName = "Codex（PC）",
        description = "PCにインストールしたCodexで作業を実行します。接続先と接続キーを設定してください。",
    ),
    LM_STUDIO(
        storageValue = "lm_studio",
        displayName = "LM Studio",
        description = "LM Studio のローカルサーバー向け。画像添付と、端末で文字起こしした音声を送信できます。",
    );

    internal fun usesOpenAiCompatibleApi(): Boolean = this != OLLAMA

    internal fun supportsOllamaModelDetails(): Boolean = this == OLLAMA || this == LEMONADE

    internal fun usesConnectionApiKey(): Boolean = this == STRATA || this == CODEX

    internal fun supportsCodexExecution(): Boolean = this == STRATA || this == LEMONADE || this == OLLAMA

    internal fun toOpenAiCompatibleConfig(
        rawBaseUrl: String,
        strata: StrataConnectionSettings = StrataConnectionSettings(),
    ): OpenAiCompatibleConfig {
        val strataUrl = if (usesConnectionApiKey()) strataEndpoint(rawBaseUrl) else null
        val normalized = strataUrl?.toString() ?: normalizeOpenAiCompatibleBaseUrl(rawBaseUrl, this)
        val useStrataSettings = strataUrl != null && strata.matches(rawBaseUrl)
        return OpenAiCompatibleConfig(
            baseUrl = normalized,
            defaultApiKey = when (this) {
                LEMONADE -> "lemonade"
                STRATA, CODEX -> strata.apiKey.takeIf { useStrataSettings && it.isNotBlank() }
                else -> null
            },
        )
    }

    companion object {
        fun fromStorage(raw: String?): RemoteProvider =
            entries.firstOrNull { it.storageValue == raw || it.name == raw } ?: OLLAMA
    }
}

internal data class OpenAiCompatibleConfig(
    val baseUrl: String,
    val defaultApiKey: String? = null,
)

internal data class StrataConnectionSettings(
    val baseUrl: String = "",
    val apiKey: String = "",
) {
    fun matches(url: String): Boolean = strataEndpoint(baseUrl)?.let { it == strataEndpoint(url) } == true
}

private fun strataEndpoint(rawUrl: String): okhttp3.HttpUrl? {
    val input = rawUrl.trim().takeIf(String::isNotEmpty) ?: return null
    val url = (if ("://" in input) input else "http://$input").toHttpUrlOrNull() ?: return null
    if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null) {
        return null
    }
    val path = url.encodedPath.trimEnd('/')
    val versionPath = if (path.endsWith("/v1")) path else "$path/v1"
    return url.newBuilder().encodedPath("$versionPath/").build()
}

internal data class OpenAiCompatibleStreamChunk(
    val text: String?,
    val reasoningText: String? = null,
    val done: Boolean,
    val finishReason: String? = null,
    val model: String? = null,
    val toolCalls: JSONArray? = null,
)

internal fun effectiveRemoteVideoPrompt(prompt: String): String =
    prompt.ifBlank { "この動画の内容を説明して。" }

internal fun promptWithExtractedVideoAudio(prompt: String): String =
    "$prompt\n\n添付音声はこの動画から抽出した音声です。"

internal fun buildLemonadeVideoAudioTranscriptionRequest(model: String, base64Wav: String): JSONObject =
    buildOpenAiCompatibleChatRequest(
        model = model,
        prompt = "Transcribe the spoken sentence in the language spoken. Return the transcript only. " +
            "If no speech is audible, answer exactly $NO_SPEECH_TRANSCRIPT.",
        base64Wav = base64Wav,
        includesExtractedVideoAudio = true,
    ).put("stream", false)
        .put("cache_prompt", false)
        .put("temperature", 0)
        .put("max_tokens", 512)
        .put("chat_template_kwargs", JSONObject().put("enable_thinking", false))

internal fun buildOpenAiCompatibleChatRequest(
    model: String,
    prompt: String,
    base64Images: List<String> = emptyList(),
    base64Wav: String? = null,
    base64Mp4: String? = null,
    includesExtractedVideoAudio: Boolean = false,
): JSONObject {
    val content: Any = if (base64Images.isEmpty() && base64Wav == null && base64Mp4 == null) {
        prompt
    } else {
        JSONArray().apply {
            for (image in base64Images) {
                put(JSONObject()
                    .put("type", "image_url")
                    .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$image")))
            }
            val audioPart = base64Wav?.let { wav ->
                JSONObject().put("type", "input_audio")
                    .put("input_audio", JSONObject().put("data", wav).put("format", "wav"))
            }
            if (audioPart != null && !includesExtractedVideoAudio) put(audioPart)
            if (base64Mp4 != null) {
                put(JSONObject()
                    .put("type", "input_video")
                    .put("input_video", JSONObject().put("data", base64Mp4).put("format", "mp4")))
            }
            val effectivePrompt = if (base64Mp4 != null) effectiveRemoteVideoPrompt(prompt) else prompt
            if (effectivePrompt.isNotEmpty()) {
                put(JSONObject().put("type", "text").put("text", effectivePrompt))
            }
            if (audioPart != null && includesExtractedVideoAudio) put(audioPart)
        }
    }
    val userMessage = JSONObject().put("role", "user").put("content", content)
    return JSONObject()
        .put("model", model)
        .put("messages", JSONArray().put(userMessage))
        .put("stream", true)
        .apply {
            // Older llama.cpp builds may reuse decoded video frames for an identical prompt.
            if (base64Mp4 != null) put("cache_prompt", false)
        }
}

internal fun parseOpenAiCompatibleModels(
    response: String,
    provider: RemoteProvider = RemoteProvider.OPENAI_COMPATIBLE,
): List<ModelInfo> {
    val json = JSONObject(response)
    val data = json.getJSONArray("data")
    val models = mutableListOf<ModelInfo>()
    for (index in 0 until data.length()) {
        val model = data.getJSONObject(index)
        val id = model.optString("id").takeIf { it.isNotBlank() }
        if (id != null) {
            if (provider == RemoteProvider.LEMONADE && model.hasLemonadeMetadata()) {
                val video = readLemonadeVideoMetadata(model)
                models.add(ModelInfo(
                    name = id,
                    contextWindow = model.optInt("context_length").takeIf { it > 0 },
                    capabilities = parseLemonadeModelCapabilities(model, video),
                    videoConfigurationKey = video.configurationKey,
                    isVideoProbeCandidate = video.isProbeCandidate,
                    transcribesVideoAudioSeparately = hasLemonadeGemma4AudioProjector(model),
                ))
            } else {
                models.add(ModelInfo(name = id, contextWindow = model.optInt("context_length").takeIf { it > 0 },
                    capabilities = parseDeclaredModelCapabilities(model)))
            }
        }
    }
    return models
}

private fun JSONObject.hasLemonadeMetadata(): Boolean =
    listOf("labels", "recipe", "checkpoints", "checkpoint_status").any(::has)

/** Read capabilities advertised by Strata, llama-swap and other OpenAI-compatible servers. */
private fun parseDeclaredModelCapabilities(model: JSONObject): ModelInputCapabilities {
    val capabilities = model.optJSONObject("capabilities")
    val modalities = model.optJSONObject("modalities")
    val inputs = model.optJSONObject("architecture")?.optStringSet("input_modalities")
    val parameters = model.optStringSet("supported_parameters")
    return ModelInputCapabilities(
        text = modalities.declaredBoolean("text") ?: capabilities.declaredBoolean("text", "completion")
            ?: inputs?.contains("text"),
        image = modalities.declaredBoolean("image", "vision") ?: capabilities.declaredBoolean("vision", "image")
            ?: inputs?.contains("image"),
        audio = modalities.declaredBoolean("audio") ?: capabilities.declaredBoolean("audio")
            ?: inputs?.contains("audio"),
        // An image declaration alone does not establish support for video files.
        video = modalities.declaredBoolean("video") ?: capabilities.declaredBoolean("video")
            ?: inputs?.contains("video"),
        tools = capabilities.declaredBoolean("function_calling", "tools") ?: parameters?.contains("tools"),
    )
}

private fun JSONObject?.declaredBoolean(vararg names: String): Boolean? =
    names.firstNotNullOfOrNull { name -> this?.opt(name) as? Boolean }

private fun parseLemonadeModelCapabilities(
    model: JSONObject,
    video: LemonadeVideoMetadata,
): ModelInputCapabilities {
    val labels = model.optStringSet("labels")
    val missingProjector = video.missingRequiredProjector
    val vision = labels?.contains("vision")
    val declaredAudio = model.optJSONObject("modalities")?.opt("audio") as? Boolean
    val inputs = model.optJSONObject("architecture")?.optStringSet("input_modalities")
    val audio = declaredAudio ?: inputs?.contains("audio") ?: when {
        labels?.contains("chat-transcription") == true -> true
        hasLemonadeGemma4AudioProjector(model) -> true
        else -> labels?.let { false }
    }
    return ModelInputCapabilities(
        text = labels?.contains("chat"),
        image = vision?.let { it && !missingProjector },
        audio = audio?.let { it && !missingProjector },
        video = video.support,
        tools = labels?.contains("tool-calling"),
        reasons = buildMap {
            if (vision == true && missingProjector) put(ModelCapability.IMAGE, "サーバーに画像用ファイル（mmproj）がありません")
            if (audio == true && missingProjector) put(ModelCapability.AUDIO, "サーバーに音声用ファイル（mmproj）がありません")
            video.unavailableReason?.let { put(ModelCapability.VIDEO, it) }
        },
    )
}

private fun hasLemonadeGemma4AudioProjector(model: JSONObject): Boolean {
    // Lemonade omits its audio label for this Gemma 4 12B registration, although
    // llama.cpp exposes audio input with this projector. Aliases share the checkpoint.
    val checkpoints = model.optJSONObject("checkpoints") ?: return false
    val modelRepo = "unsloth/gemma-4-12b-it-GGUF"
    return model.optString("recipe") == "llamacpp" &&
        checkpoints.optString("main").startsWith("$modelRepo:", ignoreCase = true) &&
        checkpoints.optString("mmproj").equals("$modelRepo:mmproj-F16.gguf", ignoreCase = true)
}

internal fun parseOllamaModelCapabilities(response: String): ModelInputCapabilities {
    val capabilities = JSONObject(response).optStringSet("capabilities") ?: return ModelInputCapabilities()
    return ModelInputCapabilities(
        text = "completion" in capabilities,
        image = "vision" in capabilities,
        audio = "audio" in capabilities,
        tools = "tools" in capabilities,
    )
}

private fun JSONObject.optStringSet(name: String): Set<String>? =
    optJSONArray(name)?.let { values ->
        (0 until values.length()).mapNotNull { index -> values.opt(index) as? String }.toSet()
    }?.takeIf { it.isNotEmpty() }

internal fun parseOpenAiCompatibleStreamingLine(line: String): OpenAiCompatibleStreamChunk? {
    val trimmed = line.trim()
    if (trimmed.isEmpty()) return null
    if (!trimmed.startsWith("data:")) return null
    val payload = trimmed.removePrefix("data:").trim()
    if (payload == "[DONE]") {
        return OpenAiCompatibleStreamChunk(text = null, done = true)
    }

    val json = JSONObject(payload)
    json.optJSONObject("error")?.optNullableStringCompat("message")?.let { throw IOException(it) }
    // Strata publishes server-side MCP progress as its own event with an empty delta.
    if (json.optJSONObject("strata_mcp") != null) return null
    val choice = json.optJSONArray("choices")?.optJSONObject(0)
    val delta = choice?.optJSONObject("delta")
    val finishReason = choice?.optNullableStringCompat("finish_reason")
    return OpenAiCompatibleStreamChunk(
        // A delta containing only a space or newline is still part of the source.
        text = delta?.opt("content") as? String,
        reasoningText = delta?.opt("reasoning_content") as? String,
        done = finishReason != null,
        finishReason = finishReason,
        model = json.optNullableStringCompat("model"),
        toolCalls = delta?.optJSONArray("tool_calls"),
    )
}

private fun normalizeOpenAiCompatibleBaseUrl(rawBaseUrl: String, provider: RemoteProvider): String {
    val trimmed = rawBaseUrl.trim().trimEnd('/')
    val withScheme = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
        trimmed
    } else {
        "http://$trimmed"
    }
    val withVersionPath = when {
        provider == RemoteProvider.LM_STUDIO && withScheme.endsWith("/api/v1") ->
            "${withScheme.removeSuffix("/api/v1")}/v1"
        withScheme.endsWith("/v1") || withScheme.endsWith("/api/v1") -> withScheme
        provider == RemoteProvider.LEMONADE -> "$withScheme/api/v1"
        else -> "$withScheme/v1"
    }
    return "$withVersionPath/"
}

private fun JSONObject.optNullableStringCompat(name: String): String? =
    if (has(name) && !isNull(name)) optString(name).takeIf { it.isNotBlank() } else null
