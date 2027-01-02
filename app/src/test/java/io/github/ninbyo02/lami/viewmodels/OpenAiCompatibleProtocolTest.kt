package io.github.ninbyo02.lami.viewmodels

import io.github.ninbyo02.lami.ui.screens.settings.LemonadeAutoUnloadMode

import java.io.File
import java.util.Base64
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class OpenAiCompatibleProtocolTest {
    @Test
    fun `GPU gateway contention is recognized from its structured response`() {
        val lemonade = remoteHttpResponseException(409, """{"error":{"type":"gpu_busy","code":"gpu_busy"}}""")
        val ollama = remoteHttpResponseException(503, """{"error":"GPU is busy","code":"gpu_memory_busy"}""")
        val ordinary = remoteHttpResponseException(409, """{"error":{"type":"conflict"}}""")
        assertEquals(RemoteResponseException.Reason.GPU_BUSY, lemonade.reason)
        assertEquals(RemoteResponseException.Reason.GPU_BUSY, ollama.reason)
        assertEquals(RemoteResponseException.Reason.HTTP_ERROR, ordinary.reason)
        assertEquals(RemoteResponseException.Reason.HTTP_ERROR, remoteHttpResponseException(503, "unavailable").reason)
    }

    @Test
    fun `streaming preserves whitespace-only deltas and JavaScript escapes`() {
        val fragments = listOf("```html", "\n", "<!doctype html>", "\n", "<style>nav{grid-template-columns:1fr", " ", "90px", " ", "1fr}</style>", "\n", "<script>const rows = text.split('\\n');</script>", "\n", "</html>", "\n", "```")
        val actual = fragments.joinToString("") { fragment ->
            val json = JSONObject().put("choices", org.json.JSONArray().put(JSONObject().put("delta",
                JSONObject().put("content", fragment).put("reasoning_content", "\n\t "))))
            val chunk = requireNotNull(parseOpenAiCompatibleStreamingLine("data: $json"))
            assertEquals("\n\t ", chunk.reasoningText)
            requireNotNull(chunk.text)
        }
        assertEquals(fragments.joinToString(""), actual)
        assertTrue(actual.contains("```html\n<!doctype html>"))
        assertTrue(actual.contains("1fr 90px 1fr"))
        assertTrue(actual.contains("split('\\n')"))
    }

    @Test
    fun `PC Codex scopes its key to the configured endpoint`() {
        val credentials = StrataConnectionSettings("http://pc.local:18081/v1", "codex-fixture")
        val config = RemoteProvider.CODEX.toOpenAiCompatibleConfig("http://pc.local:18081/v1/", credentials)
        assertEquals("codex-fixture", config.defaultApiKey)
        assertEquals("http://pc.local:18081/v1/", config.baseUrl)
        assertNull(RemoteProvider.CODEX.toOpenAiCompatibleConfig("http://other.local:18081/v1", credentials).defaultApiKey)
        assertEquals(RemoteProvider.CODEX, RemoteProvider.fromStorage("codex"))
    }

    @Test
    fun `keeps text-only chat content as a string`() {
        val payload = buildOpenAiCompatibleChatRequest("local-model", "こんにちは")
        val message = payload.getJSONArray("messages").getJSONObject(0)

        assertEquals("local-model", payload.getString("model"))
        assertTrue(payload.getBoolean("stream"))
        assertFalse(payload.has("cache_prompt"))
        assertFalse(payload.has("strata_mcp"))
        assertEquals("user", message.getString("role"))
        assertEquals("こんにちは", message.get("content"))
    }

    @Test
    fun `Strata credentials stay scoped and client owned search never enables server MCP`() {
        val settings = StrataConnectionSettings("https://strata.local:18080/gateway", "test-key")
        val endpoint = "https://STRATA.local:18080/gateway/v1/"
        val config = RemoteProvider.STRATA.toOpenAiCompatibleConfig(endpoint, settings)

        assertEquals("https://strata.local:18080/gateway/v1/", config.baseUrl)
        assertEquals("test-key", config.defaultApiKey)
        assertFalse(buildOpenAiCompatibleChatRequest("strata", "検索").has("strata_mcp"))

        for (otherEndpoint in listOf(
            "http://strata.local:18080/gateway",
            "https://other.local:18080/gateway",
            "https://strata.local:8080/gateway",
            "https://strata.local:18080/other",
        )) {
            val other = RemoteProvider.STRATA.toOpenAiCompatibleConfig(otherEndpoint, settings)
            assertNull(otherEndpoint, other.defaultApiKey)
        }
        assertThrows(IllegalArgumentException::class.java) {
            RemoteProvider.STRATA.toOpenAiCompatibleConfig("https://strata.local:18080/gateway?redirect=1", settings)
        }

        val otherProvider = RemoteProvider.LM_STUDIO.toOpenAiCompatibleConfig(endpoint, settings)
        assertNull(otherProvider.defaultApiKey)
        assertNull(RemoteProvider.LEMONADE.toOpenAiCompatibleConfig(endpoint, settings).defaultApiKey)
        assertEquals(RemoteProvider.STRATA, RemoteProvider.fromStorage("strata"))
    }

    @Test
    fun `OpenAI compatible credentials only accompany their normalized endpoint`() {
        val settings = StrataConnectionSettings("https://yasakani.local:8765/gateway", "yasakani-fixture")
        val provider = RemoteProvider.OPENAI_COMPATIBLE
        val config = provider.toOpenAiCompatibleConfig("https://YASAKANI.local:8765/gateway/v1/", settings)

        assertEquals("https://yasakani.local:8765/gateway/v1/", config.baseUrl)
        assertEquals("yasakani-fixture", config.defaultApiKey)
        assertNull(provider.toOpenAiCompatibleConfig(settings.baseUrl).defaultApiKey)
        for (otherEndpoint in listOf(
            "http://yasakani.local:8765/gateway",
            "https://other.local:8765/gateway",
            "https://yasakani.local:8766/gateway",
            "https://yasakani.local:8765/other",
        )) {
            assertNull(otherEndpoint, provider.toOpenAiCompatibleConfig(otherEndpoint, settings).defaultApiKey)
        }
        for (invalidEndpoint in listOf(
            "https://yasakani.local:8765/gateway?redirect=1",
            "https://yasakani.local:8765/gateway#fragment",
            "https://name:password@yasakani.local:8765/gateway",
        )) {
            assertThrows(invalidEndpoint, IllegalArgumentException::class.java) {
                provider.toOpenAiCompatibleConfig(invalidEndpoint, settings)
            }
        }
    }

    @Test
    fun `skips Strata MCP events before answer and stop`() {
        val lines = listOf(
            """data: {"choices":[{"delta":{},"finish_reason":null}],"strata_mcp":{"event":"call","name":"web_search"}}""",
            """data: {"choices":[{"delta":{},"finish_reason":null}],"strata_mcp":{"event":"result","ok":true,"text":"tool output"}}""",
            """data: {"choices":[{"delta":{"content":"回答"},"finish_reason":null}]}""",
            """data: {"choices":[{"delta":{},"finish_reason":"stop"}]}""",
        )

        val chunks = lines.mapNotNull(::parseOpenAiCompatibleStreamingLine)

        assertEquals(2, chunks.size)
        assertEquals("回答", chunks.first().text)
        assertFalse(chunks.first().done)
        assertTrue(chunks.last().done)
        assertEquals("stop", chunks.last().finishReason)
    }

    @Test
    fun `serializes multiple JPEGs and a WAV in one chat turn`() {
        val parts = buildOpenAiCompatibleChatRequest(
            model = "local-model",
            prompt = "添付した画像と音声について教えてください。",
            base64Images = listOf("aW1hZ2Ux", "aW1hZ2Uy"),
            base64Wav = "UklGRg==",
        ).getJSONArray("messages").getJSONObject(0).getJSONArray("content")

        assertEquals(4, parts.length())
        assertEquals("image_url", parts.getJSONObject(0).getString("type"))
        assertEquals(
            "data:image/jpeg;base64,aW1hZ2Ux",
            parts.getJSONObject(0).getJSONObject("image_url").getString("url"),
        )
        assertEquals(
            "data:image/jpeg;base64,aW1hZ2Uy",
            parts.getJSONObject(1).getJSONObject("image_url").getString("url"),
        )
        val audio = parts.getJSONObject(2)
        assertEquals("input_audio", audio.getString("type"))
        assertEquals("UklGRg==", audio.getJSONObject("input_audio").getString("data"))
        assertEquals("wav", audio.getJSONObject("input_audio").getString("format"))
        assertEquals("text", parts.getJSONObject(3).getString("type"))
        assertEquals("添付した画像と音声について教えてください。", parts.getJSONObject(3).getString("text"))
    }

    @Test
    fun `serializes audio without requiring image or prompt content`() {
        val parts = buildOpenAiCompatibleChatRequest("local-model", "", base64Wav = "UklGRg==")
            .getJSONArray("messages").getJSONObject(0).getJSONArray("content")

        assertEquals(1, parts.length())
        assertEquals("input_audio", parts.getJSONObject(0).getString("type"))
    }

    @Test
    fun `sends MP4 as native video and defaults a blank video prompt`() {
        val payload = buildOpenAiCompatibleChatRequest("video-model", " ", base64Mp4 = "AAAAIGZ0eXA=")
        val parts = payload.getJSONArray("messages").getJSONObject(0).getJSONArray("content")

        assertEquals(2, parts.length())
        assertEquals("input_video", parts.getJSONObject(0).getString("type"))
        assertEquals("AAAAIGZ0eXA=", parts.getJSONObject(0).getJSONObject("input_video").getString("data"))
        assertEquals("mp4", parts.getJSONObject(0).getJSONObject("input_video").getString("format"))
        assertEquals("text", parts.getJSONObject(1).getString("type"))
        assertEquals("この動画の内容を説明して。", parts.getJSONObject(1).getString("text"))
        assertTrue(payload.getBoolean("stream"))
        assertTrue(payload.has("cache_prompt"))
        assertFalse(payload.getBoolean("cache_prompt"))
    }

    @Test
    fun `file backed MP4 preserves the JSON and byte length on each write`() {
        val video = File.createTempFile("streamed-video-", ".mp4")
        try {
            val prompt = "動画の \"data\":\"$STREAMED_MP4_DATA\" を確認"
            val request = buildOpenAiCompatibleChatRequest("video-model", prompt, base64Mp4 = STREAMED_MP4_DATA)
            for (size in 16_384..16_386) {
                val original = ByteArray(size) { it.toByte() }
                video.writeBytes(original)
                val expected = Base64.getEncoder().encodeToString(original)
                val body = request.toOpenAiCompatibleRequestBody(video)
                repeat(2) {
                    val wire = Buffer()
                    body.writeTo(wire)
                    assertEquals(wire.size, body.contentLength())
                    val json = JSONObject(wire.readUtf8())
                    val parts = json.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
                    assertEquals(expected, parts.getJSONObject(0).getJSONObject("input_video").getString("data"))
                    assertEquals(prompt, parts.getJSONObject(1).getString("text"))
                    assertFalse(json.getBoolean("cache_prompt"))
                }
            }
        } finally {
            video.delete()
        }
    }

    @Test
    fun `parses OpenAI compatible models response ids`() {
        val json = """
            {
              "object": "list",
              "data": [
                {"id": "Qwen3-0.6B-GGUF", "object": "model"},
                {"id": "Gemma-4-E2B-it-GGUF", "object": "model"}
              ]
            }
        """.trimIndent()

        val models = parseOpenAiCompatibleModels(json)

        assertEquals(
            listOf(ModelInfo("Qwen3-0.6B-GGUF"), ModelInfo("Gemma-4-E2B-it-GGUF")),
            models,
        )
    }

    @Test
    fun `reads declared Lemonade chat input capabilities and tool calling`() {
        val response = """
            {"data":[{"id":"model","labels":["chat","vision","chat-transcription","tool-calling"],
            "checkpoint_status":[{"type":"mmproj","required":true,"present":true}]}]}
        """.trimIndent()

        val model = parseOpenAiCompatibleModels(response, RemoteProvider.LEMONADE).single()
        val capabilities = model.capabilities

        assertEquals(
            ModelInputCapabilities(text = true, image = true, audio = true, tools = true),
            capabilities,
        )
        assertNull(capabilities[ModelCapability.VIDEO])
        assertTrue(model.isVideoProbeCandidate)
    }

    @Test
    fun `keeps a declared projector requirement and unknown Lemonade models distinct`() {
        val response = """
            {"data":[
              {"id":"missing-projector","labels":["chat","vision","tool-calling"],
               "checkpoint_status":[{"type":"mmproj","required":true,"present":false}]},
              {"id":"text-model","labels":["chat","tool-calling"]},
              {"id":"model-without-labels"}
            ]}
        """.trimIndent()

        val (missing, text, unknown) = parseOpenAiCompatibleModels(response, RemoteProvider.LEMONADE)

        assertEquals(false, missing.capabilities.image)
        assertEquals(false, missing.capabilities.video)
        assertFalse(missing.isVideoProbeCandidate)
        assertTrue(missing.capabilities.reasons.getValue(ModelCapability.IMAGE).contains("mmproj"))
        assertEquals(ModelInputCapabilities(text = true, image = false, audio = false, tools = true), text.capabilities)
        assertEquals(ModelInputCapabilities(), unknown.capabilities)
    }

    @Test
    fun `Lemonade recognizes the Gemma 4 audio projector and honors explicit metadata`() {
        val response = """
            {"data":[
              {"id":"custom-alias","recipe":"llamacpp","labels":["chat","vision"],
               "checkpoints":{"main":"unsloth/gemma-4-12b-it-GGUF:Q4_K_M","mmproj":"unsloth/gemma-4-12b-it-GGUF:mmproj-F16.gguf"}},
              {"id":"unrelated-projector","recipe":"llamacpp","labels":["chat","vision"],
               "checkpoints":{"main":"unsloth/gemma-4-12b-it-GGUF:Q4_K_M","mmproj":"other/model:mmproj-F16.gguf"}},
              {"id":"disabled","recipe":"llamacpp","labels":["chat","vision"],"modalities":{"audio":false},
               "checkpoints":{"main":"unsloth/gemma-4-12b-it-GGUF:Q4_K_M","mmproj":"unsloth/gemma-4-12b-it-GGUF:mmproj-F16.gguf"}},
              {"id":"declared","labels":["chat"],"architecture":{"input_modalities":["text","audio"]}},
              {"id":"missing","modalities":{"audio":true},
               "checkpoint_status":[{"type":"mmproj","required":true,"present":false}]}
            ]}
        """.trimIndent()

        val models = parseOpenAiCompatibleModels(response, RemoteProvider.LEMONADE)

        assertEquals(listOf(true, false, false, true, false), models.map { it.capabilities.audio })
        assertTrue(models.first().transcribesVideoAudioSeparately)
        assertFalse(models[1].transcribesVideoAudioSeparately)
        assertTrue(models.last().capabilities.reasons.getValue(ModelCapability.AUDIO).contains("mmproj"))
    }

    @Test
    fun `explicit video metadata still requires a reported mandatory projector`() {
        val response = """
            {"data":[
              {"id":"video-model","labels":["chat","vision"],"modalities":{"video":true}},
              {"id":"missing-projector","modalities":{"video":true},
               "checkpoint_status":[{"type":"mmproj","required":true,"present":false}]}
            ]}
        """.trimIndent()

        val (available, missing) = parseOpenAiCompatibleModels(response, RemoteProvider.LEMONADE)

        assertEquals(true, available.capabilities.video)
        assertEquals(false, missing.capabilities.video)
        assertTrue(missing.capabilities.reasons.getValue(ModelCapability.VIDEO).contains("mmproj"))
    }

    @Test
    fun `allows projector-backed custom models without a vision label and rejects a complete text-only registration`() {
        val response = """
            {"data":[
              {"id":"custom-video-candidate","labels":["chat","custom"],"recipe":"llamacpp",
               "checkpoints":{"main":"model.gguf","mmproj":"projector.gguf"},
               "checkpoint_status":[{"type":"main","present":true},{"type":"mmproj","present":true}],"recipe_options":{}},
              {"id":"only-text","labels":["chat","custom"],"recipe":"llamacpp",
               "checkpoints":{"main":"model.gguf","draft":"draft.gguf"},"recipe_options":{}},
              {"id":"legacy-custom","labels":["chat","custom"],"recipe":"llamacpp","checkpoint":"model.gguf"},
              {"id":"custom-args","labels":["chat","custom"],"recipe":"llamacpp",
               "checkpoints":{"main":"model.gguf"},"recipe_options":{"llamacpp_args":"--additional-option"}}
            ]}
        """.trimIndent()

        val (candidate, text, legacy, customArgs) = parseOpenAiCompatibleModels(response, RemoteProvider.LEMONADE)

        assertTrue(candidate.isVideoProbeCandidate)
        assertNull(candidate.capabilities.video)
        assertEquals(false, candidate.capabilities.image)
        assertEquals(false, text.capabilities.video)
        assertTrue(text.capabilities.reasons.getValue(ModelCapability.VIDEO).contains("mmproj"))
        assertNull(legacy.capabilities.video)
        assertFalse(legacy.isVideoProbeCandidate)
        assertNull(customArgs.capabilities.video)
    }

    @Test
    fun `fingerprint is independent of JSON order and transient model status`() {
        val first = JSONObject("""
            {"id":"video","recipe":"llamacpp","downloaded":true,"update_available":true,
             "checkpoints":{"mmproj":"projector.gguf","main":"weights.gguf"},
             "checkpoint_status":[{"type":"main","present":true,"registry":"hf"},{"type":"mmproj","present":true,"required":true}],
             "recipe_options":{"llamacpp_args":"--parallel 1","nested":{"first":true,"second":false}}}
        """.trimIndent())
        val reordered = JSONObject("""
            {"id":"video","recipe":"llamacpp","downloaded":true,"update_available":false,
             "checkpoints":{"main":"weights.gguf","mmproj":"projector.gguf"},
             "checkpoint_status":[{"required":true,"present":true,"type":"mmproj"},{"registry":"local","present":true,"type":"main"}],
             "recipe_options":{"nested":{"second":false,"first":true},"llamacpp_args":"--parallel 1"}}
        """.trimIndent())
        val original = requireNotNull(modelWithMetadata(first).videoConfigurationKey)

        assertEquals(original, modelWithMetadata(reordered).videoConfigurationKey)
        val projector = reordered.getJSONObject("checkpoints")
        projector.put("mmproj", "replacement-projector.gguf")
        assertTrue(original != modelWithMetadata(reordered).videoConfigurationKey)
        projector.put("mmproj", "projector.gguf")
        val projectorStatus = reordered.getJSONArray("checkpoint_status").getJSONObject(0)
        projectorStatus.put("present", false)
        assertTrue(original != modelWithMetadata(reordered).videoConfigurationKey)
        projectorStatus.put("present", true)
        reordered.getJSONObject("recipe_options").put("llamacpp_args", "--parallel 2")
        assertTrue(original != modelWithMetadata(reordered).videoConfigurationKey)
    }

    private fun modelWithMetadata(model: JSONObject): ModelInfo =
        parseOpenAiCompatibleModels("""{"data":[$model]}""", RemoteProvider.LEMONADE).single()

    @Test
    fun `reads Ollama capabilities using the model details response`() {
        val capabilities = parseOllamaModelCapabilities("""{"capabilities":["completion","vision","tools"]}""")

        assertEquals(ModelInputCapabilities(text = true, image = true, audio = false, tools = true), capabilities)
        assertEquals(ModelInputCapabilities(), parseOllamaModelCapabilities("""{"details":{"family":"gemma"}}"""))
    }

    @Test
    fun `parses OpenAI compatible streaming content delta`() {
        val chunk = requireNotNull(parseOpenAiCompatibleStreamingLine(
            "data: {\"choices\":[{\"delta\":{\"content\":\"こんにちは\"},\"finish_reason\":null}]}"
        ))

        assertEquals("こんにちは", chunk.text)
        assertFalse(chunk.done)
        assertNull(chunk.finishReason)
        assertNull(chunk.usage)
    }

    @Test
    fun `reads the Codex report only on the completion event`() {
        val progress = requireNotNull(parseOpenAiCompatibleStreamingLine(
            """data: {"choices":[{"delta":{"content":"確認中"}}],"lami_codex_report":"早すぎる報告"}"""
        ))
        val completed = requireNotNull(parseOpenAiCompatibleStreamingLine(
            """data: {"choices":[{"finish_reason":"stop"}],"lami_codex_report":"テストが通りました。"}"""
        ))
        val silent = requireNotNull(parseOpenAiCompatibleStreamingLine(
            """data: {"choices":[{"finish_reason":"stop"}],"lami_codex_report":""}"""
        ))
        val legacy = requireNotNull(parseOpenAiCompatibleStreamingLine(
            """data: {"choices":[{"finish_reason":"stop"}]}"""
        ))

        assertEquals("確認中", progress.text)
        assertNull(progress.codexReport)
        assertNull(completed.text)
        assertEquals("テストが通りました。", completed.codexReport)
        assertEquals("", silent.codexReport)
        assertNull(legacy.codexReport)
    }

    @Test
    fun `parses llama cpp timings on a live delta and the final choice`() {
        val live = requireNotNull(parseOpenAiCompatibleStreamingLine(
            """data: {"choices":[{"delta":{"content":"あ"}}],"timings":{"prompt_n":12,"predicted_n":4,"predicted_ms":200.0}}"""
        ))
        val final = requireNotNull(parseOpenAiCompatibleStreamingLine(
            """data: {"choices":[{"finish_reason":"stop"}],"usage":{"prompt_tokens":40,"completion_tokens":8},"timings":{"prompt_ms":10.5,"predicted_n":8,"predicted_ms":500,"predicted_per_second":16}}"""
        ))
        val liveUsage = requireNotNull(live.usage)
        val finalUsage = requireNotNull(final.usage)

        assertFalse(live.done)
        assertNull(liveUsage.inputTokens)
        assertEquals(20.0, requireNotNull(liveUsage.decodeRate), 0.001)
        assertTrue(final.done)
        assertEquals(40, finalUsage.inputTokens)
        assertEquals(8, finalUsage.outputTokens)
        assertEquals(10_500_000L, finalUsage.promptDurationNs)
        assertEquals(16.0, requireNotNull(finalUsage.decodeRate), 0.001)
    }

    @Test
    fun `a model must declare support before requesting per token timings`() {
        val models = parseOpenAiCompatibleModels(
            """{"data":[{"id":"cpp","recipe":"llamacpp"},{"id":"other","recipe":"oga"}]}""",
            RemoteProvider.LEMONADE,
        )
        assertTrue(models.first().supportsStreamingTimings)
        assertFalse(models.last().supportsStreamingTimings)
    }

    @Test
    fun `parses Lemonade reasoning content separately from assistant content`() {
        val chunk = requireNotNull(parseOpenAiCompatibleStreamingLine(
            "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"考え中\",\"content\":\"答え\"},\"finish_reason\":null}]}"
        ))

        assertEquals("答え", chunk.text)
        assertEquals("考え中", chunk.reasoningText)
        assertFalse(chunk.done)
    }

    @Test
    fun `parses OpenAI compatible done sentinel`() {
        val chunk = requireNotNull(parseOpenAiCompatibleStreamingLine("data: [DONE]"))

        assertTrue(chunk.done)
        assertNull(chunk.text)
    }

    @Test
    fun `resolves Lemonade provider as OpenAI compatible preset`() {
        val config = RemoteProvider.LEMONADE.toOpenAiCompatibleConfig("http://127.0.0.1:13305")

        assertEquals("http://127.0.0.1:13305/api/v1/", config.baseUrl)
        assertNull(config.defaultApiKey)
        assertEquals(
            "http://127.0.0.1:13305/v1/",
            RemoteProvider.LEMONADE.toOpenAiCompatibleConfig("http://127.0.0.1:13305/v1/").baseUrl,
        )
    }

    @Test
    fun `resolves LM Studio provider through its OpenAI compatible endpoint`() {
        val provider = RemoteProvider.fromStorage("lm_studio")
        val config = provider.toOpenAiCompatibleConfig("localhost:1234")

        assertEquals(RemoteProvider.LM_STUDIO, provider)
        assertTrue(provider.usesOpenAiCompatibleApi())
        assertEquals("https://localhost:1234/v1/", config.baseUrl)
        assertEquals(config.baseUrl, provider.toOpenAiCompatibleConfig("localhost:1234/api/v1").baseUrl)
        assertNull(config.defaultApiKey)
    }

    @Test
    fun `Lemonade auto unload modes expose Ollama-like idle delays`() {
        assertEquals(LemonadeAutoUnloadMode.OFF, LemonadeAutoUnloadMode.fromStorage(null))
        assertEquals(LemonadeAutoUnloadMode.AFTER_15_MIN, LemonadeAutoUnloadMode.fromStorage("after_15_min"))
        assertEquals(15 * 60 * 1000L, LemonadeAutoUnloadMode.AFTER_15_MIN.delayMs)
        assertNull(LemonadeAutoUnloadMode.OFF.delayMs)
    }

    @Test
    fun `Lemonade unload event bridge is opt in and rejects public cleartext URLs`() {
        assertFalse(notifyLemonadeUnloadEvent(modelName = "Gemma-4"))
        assertFalse(
            notifyLemonadeUnloadEvent(
                modelName = "Gemma-4",
                eventUrl = "http://example.com:8650/lemonade/unloaded",
            ),
        )
    }

    @Test
    fun `builds Lemonade unload event payload`() {
        val payload = JSONObject(buildLemonadeUnloadEventJson("Gemma-4"))

        assertEquals("Gemma-4", payload.getString("model_name"))
        assertEquals("lami-android", payload.getString("source"))
    }


}
