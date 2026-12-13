package io.github.ninbyo02.lami.viewmodels

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class OpenAiCompatibleModelCapabilitiesTest {
    @Test
    fun `Strata gateway advertises text images and tools without claiming audio or video`() {
        val response = """
            {"data":[
              {"id":"qwen4-35b-a3b-ud-q4_k_xl","owned_by":"llama-swap",
               "architecture":{"input_modalities":["text","image"],"output_modalities":["text"]},
               "capabilities":{"function_calling":true,"vision":true},
               "supported_parameters":["tools","tool_choice"]},
              {"id":"qwen3.8-flash-next-unsloth-ud-q4_k_xl",
               "architecture":{"input_modalities":["text","image"]},
               "capabilities":{"function_calling":true,"vision":true}}
            ]}
        """.trimIndent()
        val expected = ModelInputCapabilities(text = true, image = true, audio = false, video = false, tools = true)

        for (provider in listOf(RemoteProvider.STRATA, RemoteProvider.OPENAI_COMPATIBLE, RemoteProvider.LEMONADE)) {
            val models = parseOpenAiCompatibleModels(response, provider)

            assertEquals(listOf(expected, expected), models.map { it.capabilities })
            assertFalse(models.any { it.isVideoProbeCandidate })
        }
    }

    @Test
    fun `direct Strata metadata works without gateway capability extensions`() {
        val model = parseOpenAiCompatibleModels(
            """{"data":[{"id":"vision-model","architecture":{"input_modalities":["text","image"]}}]}""",
            RemoteProvider.STRATA,
        ).single()

        assertEquals(ModelInputCapabilities(text = true, image = true, audio = false, video = false), model.capabilities)
    }

    @Test
    fun `top level vision is a boolean only fallback and does not imply audio video or tools`() {
        val response = """
            {"data":[
              {"id":"yasakani-vision","vision":true,"context_length":65536},
              {"id":"text-only","vision":false},
              {"id":"malformed","vision":"true"},
              {"id":"disabled","vision":true,"capabilities":{"vision":false}},
              {"id":"enabled","vision":false,"modalities":{"image":true}}
            ]}
        """.trimIndent()
        val models = parseOpenAiCompatibleModels(response)
        assertEquals(65536, models[0].contextWindow)
        assertEquals(
            listOf(
                ModelInputCapabilities(image = true),
                ModelInputCapabilities(image = false),
                ModelInputCapabilities(),
                ModelInputCapabilities(image = false),
                ModelInputCapabilities(image = true),
            ),
            models.map { it.capabilities },
        )
    }

    @Test
    fun `explicit disabled capabilities override a broad modality list`() {
        val response = """
            {"data":[{"id":"disabled","architecture":{"input_modalities":["text","image","audio","video"]},
              "modalities":{"audio":false,"video":false},
              "capabilities":{"vision":false,"function_calling":false},"supported_parameters":["tools"]}]}
        """.trimIndent()

        assertEquals(
            ModelInputCapabilities(text = true, image = false, audio = false, video = false, tools = false),
            parseOpenAiCompatibleModels(response, RemoteProvider.STRATA).single().capabilities,
        )
    }

    @Test
    fun `omitted and malformed metadata stays unknown`() {
        val response = """
            {"data":[{"id":"unknown"},{"id":"malformed",
              "architecture":{"input_modalities":[null,42]},
              "capabilities":{"vision":"true","audio":1,"function_calling":"false"}}]}
        """.trimIndent()

        assertEquals(
            listOf(ModelInputCapabilities(), ModelInputCapabilities()),
            parseOpenAiCompatibleModels(response, RemoteProvider.STRATA).map { it.capabilities },
        )
    }

    @Test
    fun `explicit video declaration and supported tool parameter are read independently`() {
        val response = """
            {"data":[{"id":"video","modalities":{"text":true,"video":true},
              "supported_parameters":["tools","temperature"]},
              {"id":"plain","supported_parameters":["temperature"]}]}
        """.trimIndent()
        val models = parseOpenAiCompatibleModels(response, RemoteProvider.STRATA)

        assertEquals(ModelInputCapabilities(text = true, video = true, tools = true), models[0].capabilities)
        assertEquals(ModelInputCapabilities(tools = false), models[1].capabilities)
    }
}
