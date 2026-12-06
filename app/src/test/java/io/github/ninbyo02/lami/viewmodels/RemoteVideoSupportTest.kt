package io.github.ninbyo02.lami.viewmodels

import io.github.ninbyo02.lami.viewmodels.VideoProbeSample.BLUE_THEN_RED
import io.github.ninbyo02.lami.viewmodels.VideoProbeSample.RED_THEN_BLUE
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class RemoteVideoSupportTest {
    @Test
    fun `probes the same validated Lemonade endpoint as chat`() {
        assertEquals(
            "http://192.168.52.99:13305/api/v1/chat/completions",
            remoteVideoProbeUrl(RemoteProvider.LEMONADE, "http://192.168.52.99:13305").toString(),
        )
        assertEquals(
            "https://example.net/lemonade/v1/chat/completions",
            remoteVideoProbeUrl(RemoteProvider.LEMONADE, "https://example.net/lemonade/v1/").toString(),
        )
        assertNull(remoteVideoProbeUrl(RemoteProvider.LEMONADE, "http://example.net"))
        assertNull(remoteVideoProbeUrl(RemoteProvider.LEMONADE, "http://a:b@localhost:13305"))
        assertNull(remoteVideoProbeUrl(RemoteProvider.OPENAI_COMPATIBLE, "http://localhost:13305"))
    }

    @Test
    fun `image only metadata allows checking without claiming video`() {
        assertTrue(canProbeRemoteVideo(RemoteProvider.LEMONADE, "http://localhost", "qwen", ModelInputCapabilities(image = true)))
        assertTrue(canProbeRemoteVideo(RemoteProvider.LEMONADE, "http://localhost", "qwen", ModelInputCapabilities(image = false)))
        assertFalse(canProbeRemoteVideo(RemoteProvider.LEMONADE, "http://localhost", "qwen", ModelInputCapabilities(video = false)))
        assertTrue(canProbeRemoteVideo(RemoteProvider.LEMONADE, "http://localhost", "qwen", ModelInputCapabilities(image = false, video = true)))
        assertNull(parseLemonadeVideoCapability(JSONObject("""{"labels":["vision"]}""")))
        assertEquals(true, parseLemonadeVideoCapability(JSONObject("""{"labels":["video-input"]}""")))
        assertEquals(false, parseLemonadeVideoCapability(JSONObject("""{"labels":["vision"],"modalities":{"video":false}}""")))
        assertEquals(true, parseLemonadeVideoCapability(JSONObject("""{"architecture":{"input_modalities":["text","video"]}}""")))
        assertNull(parseLemonadeVideoCapability(JSONObject("""{"architecture":{"input_modalities":["text","image"]}}""")))
    }

    @Test
    fun `health requires the exact model to be ready and idle`() {
        val health = JSONObject("""
            {
              "status":"ok",
              "version":"2026.45.3",
              "model_loaded":"some-other-model",
              "all_models_loaded":[
                {"model_name":"some-other-model","status":"ready","is_busy":false,"is_streaming":false},
                {"model_name":"video-model","status":"ready","is_busy":false,"is_streaming":false,
                 "loaded":true,"backend_alive":true,"backend_health":"ready","backend_url":"http://127.0.0.1:9999/v1"}
              ]
            }
        """.trimIndent())
        val selected = health.getJSONArray("all_models_loaded").getJSONObject(1)

        assertEquals(LemonadeVideoReadyModel("2026.45.3"), parseIdleLemonadeVideoModel(health.toString(), "video-model"))
        assertNull(parseIdleLemonadeVideoModel(health.toString(), "video-Model"))
        val unavailableFields = mapOf(
            "status" to "downsized",
            "is_busy" to true,
            "is_streaming" to true,
            "loaded" to false,
            "backend_alive" to false,
            "backend_health" to "busy",
        )
        for ((field, value) in unavailableFields) {
            val previous = selected.get(field)
            selected.put(field, value)
            assertNull("Health field $field", parseIdleLemonadeVideoModel(health.toString(), "video-model"))
            selected.put(field, previous)
        }
        selected.remove("is_streaming")
        assertNull(parseIdleLemonadeVideoModel(health.toString(), "video-model"))
        assertNull(parseIdleLemonadeVideoModel("""{"status":"ok","model_loaded":"video-model"}""", "video-model"))
    }

    @Test
    fun `recognizes a bare option and a matching color sequence`() {
        assertEquals(RemoteVideoSupport.SUPPORTED, probeAnswer("A", BLUE_THEN_RED))
        assertEquals(RemoteVideoSupport.SUPPORTED, probeAnswer("B", RED_THEN_BLUE))
        assertEquals(RemoteVideoSupport.SUPPORTED, probeAnswer("The correct answer is A: blue then red.", BLUE_THEN_RED))
        assertEquals(RemoteVideoSupport.SUPPORTED, probeAnswer("The correct answer is B: red then blue.", RED_THEN_BLUE))
        assertEquals(RemoteVideoSupport.UNAVAILABLE, probeAnswer("The correct answer is A: red then blue.", BLUE_THEN_RED))
        assertEquals(RemoteVideoSupport.UNAVAILABLE, probeAnswer("A: blue then red. B: red then blue.", BLUE_THEN_RED))
        assertEquals(RemoteVideoSupport.UNAVAILABLE, probeAnswer("No video provided.", BLUE_THEN_RED))
        assertEquals(RemoteVideoSupport.UNAVAILABLE, interpretRemoteVideoProbeResponse(200, "<!DOCTYPE html>", BLUE_THEN_RED).support)
    }

    @Test
    fun `soundtrack probes follow the selected model production transport`() {
        val combined = buildRemoteVideoAudioProbeRequest("probe-model", "original-mp4", "decoded-wav", false)
        val parts = combined.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
        assertEquals(3, parts.length())
        assertEquals("original-mp4", parts.getJSONObject(0).getJSONObject("input_video").getString("data"))
        assertTrue(parts.getJSONObject(1).getString("text").contains(VideoAudioProbeSample.prompt))
        assertFalse(parts.getJSONObject(1).getString("text").contains("copper lantern", ignoreCase = true))
        assertEquals("decoded-wav", parts.getJSONObject(2).getJSONObject("input_audio").getString("data"))
        assertFalse(combined.getBoolean("stream"))
        assertFalse(combined.getBoolean("cache_prompt"))

        val transcription = buildRemoteVideoAudioProbeRequest("probe-model", "original-mp4", "decoded-wav", true)
        assertEquals(buildLemonadeVideoAudioTranscriptionRequest("probe-model", "decoded-wav").toString(), transcription.toString())
        assertFalse(transcription.toString().contains("input_video"))
        assertFalse(transcription.toString().contains("copper lantern", ignoreCase = true))
    }

    @Test
    fun `soundtrack requires spoken words and reports audio rejection independently`() {
        fun audioAnswer(answer: String) = interpretRemoteVideoAudioProbeResponse(
            200, """{"choices":[{"message":{"content":${JSONObject.quote(answer)}}}]}""",
        )
        assertEquals(RemoteVideoSupport.SUPPORTED, audioAnswer("Copper lantern. Copper lantern.").support)
        assertEquals(RemoteVideoProbeFailure.ANSWER_MISMATCH, audioAnswer("Gray screen").failure)
        assertEquals(RemoteVideoProbeFailure.ANSWER_MISMATCH, audioAnswer("[NO_SPEECH]").failure)
        assertEquals(RemoteVideoProbeFailure.INVALID_RESPONSE, interpretRemoteVideoAudioProbeResponse(200, "{}").failure)
        assertEquals(RemoteVideoSupport.UNSUPPORTED, interpretRemoteVideoAudioProbeResponse(
            400, """{"error":{"message":"audio input is not supported - hint: provide the mmproj"}}""",
        ).support)
        assertEquals(RemoteVideoProbeFailure.SERVER_ERROR, interpretRemoteVideoAudioProbeResponse(
            400, """{"error":{"message":"video input is not supported"}}""",
        ).failure)
    }

    @Test
    fun `accepts observed Gemma explanations with a final unambiguous answer`() {
        assertEquals(RemoteVideoSupport.SUPPORTED, probeAnswer(
            "The video starts with a blue screen and then switches to a red screen.\n\nAnswer A",
            BLUE_THEN_RED,
        ))
        assertEquals(RemoteVideoSupport.SUPPORTED, probeAnswer(
            "The video starts with a red screen and then switches to a blue screen.\n\n" +
                "Therefore, the correct sequence is red then blue.\n\nAnswer B",
            RED_THEN_BLUE,
        ))
        assertEquals(RemoteVideoSupport.SUPPORTED, probeAnswer("The sequence is blue then red.\n**Answer: A.**", BLUE_THEN_RED))
        assertEquals(RemoteVideoSupport.UNAVAILABLE, probeAnswer("The sequence is red then blue.\nAnswer A", BLUE_THEN_RED))
        assertEquals(RemoteVideoSupport.UNAVAILABLE, probeAnswer("Answer B.\nAnswer A", BLUE_THEN_RED))
        assertEquals(RemoteVideoSupport.UNAVAILABLE, probeAnswer(
            "A: blue then red. B: red then blue.\nAnswer A",
            BLUE_THEN_RED,
        ))
    }

    @Test
    fun `accepts observed Qwen4 explanations with consistent repeated answers`() {
        val answer = "A. blue then red.\n\n" +
            "The video starts with a solid blue frame (0.0s and 1.0s), then transitions to a solid red frame " +
            "(2.0s and 3.0s). So the sequence is blue → red.\n\nAnswer: A"
        assertEquals(RemoteVideoSupport.SUPPORTED, probeAnswer(answer, BLUE_THEN_RED))
        assertEquals(RemoteVideoSupport.UNAVAILABLE, probeAnswer(answer, RED_THEN_BLUE))
        assertEquals(RemoteVideoSupport.SUPPORTED, probeAnswer("B. red then blue.", RED_THEN_BLUE))
        assertEquals(RemoteVideoSupport.UNAVAILABLE, probeAnswer("B. red then blue.", BLUE_THEN_RED))
    }

    @Test
    fun `repeated answers must agree with each other and every described sequence`() {
        for (answer in listOf(
            "B. red then blue.\nAnswer: A",
            "A. red then blue.\nAnswer: A",
            "A. blue then red.\nThe sequence is red → blue.\nAnswer: A",
            "A. blue then red.\nThe sequence is red then blue.\nAnswer: A",
            "A. blue then red. B. red then blue.\nAnswer: A",
        )) {
            assertEquals(answer, RemoteVideoSupport.UNAVAILABLE, probeAnswer(answer, BLUE_THEN_RED))
        }
    }

    @Test
    fun `reports Loom rejection of the MP4 content type as unsupported`() {
        val response = """{"error":{"code":"INVALID_ARGUMENT","message":
            "content part type must be text, image_url, or video_url","type":"loom_request_error"}}"""
        assertEquals(RemoteVideoSupport.UNSUPPORTED, interpretRemoteVideoProbeResponse(400, response, BLUE_THEN_RED).support)
        assertEquals(RemoteVideoSupport.UNAVAILABLE, interpretRemoteVideoProbeResponse(503, response, BLUE_THEN_RED).support)
    }

    @Test
    fun `requires both video samples to get the expected answer`() = runBlocking {
        val checked = mutableListOf<VideoProbeSample>()
        assertEquals(RemoteVideoSupport.SUPPORTED, verifyRemoteVideoSamples {
            checked += it
            when (it) {
                BLUE_THEN_RED -> probeAnswerResult("A", it)
                RED_THEN_BLUE -> probeAnswerResult("B", it)
            }
        }.support)
        assertEquals(listOf(BLUE_THEN_RED, RED_THEN_BLUE), checked)
        assertEquals(RemoteVideoProbeFailure.ANSWER_MISMATCH, verifyRemoteVideoSamples { probeAnswerResult("A", it) }.failure)
        assertEquals(RemoteVideoProbeFailure.ANSWER_MISMATCH, verifyRemoteVideoSamples { probeAnswerResult("B", it) }.failure)
    }

    @Test
    fun `stops after the server explicitly rejects a sample`() = runBlocking {
        val checked = mutableListOf<VideoProbeSample>()
        assertEquals(RemoteVideoSupport.UNSUPPORTED, verifyRemoteVideoSamples {
            checked += it
            RemoteVideoProbeResult(RemoteVideoSupport.UNSUPPORTED)
        }.support)
        assertEquals(listOf(BLUE_THEN_RED), checked)
    }

    @Test
    fun `reports a deferred sample separately from an inconclusive answer`() = runBlocking {
        val checked = mutableListOf<VideoProbeSample>()
        val result = verifyRemoteVideoSamples(beforeSample = { it == BLUE_THEN_RED }) {
            checked += it
            probeAnswerResult("A", it)
        }
        assertEquals(RemoteVideoSupport.UNAVAILABLE, result.support)
        assertEquals(RemoteVideoProbeFailure.DEFERRED, result.failure)
        assertEquals(listOf(BLUE_THEN_RED), checked)
    }

    @Test
    fun `distinguishes explicit rejection from service and model errors`() {
        assertEquals(
            RemoteVideoSupport.UNSUPPORTED,
            interpretRemoteVideoProbeResponse(
                400, """{"error":{"message":"unsupported content[].type"}}""", BLUE_THEN_RED,
            ).support,
        )
        assertEquals(
            RemoteVideoSupport.UNSUPPORTED,
            interpretRemoteVideoProbeResponse(
                400, """{"error":{"message":"video input is not supported"}}""", BLUE_THEN_RED,
            ).support,
        )
        assertEquals(
            RemoteVideoSupport.UNSUPPORTED,
            interpretRemoteVideoProbeResponse(
                500,
                """{"error":{"message":"video input is not supported - hint: if this is unexpected, you may need to provide the mmproj"}}""",
                BLUE_THEN_RED,
            ).support,
        )
        assertEquals(
            RemoteVideoSupport.UNAVAILABLE,
            interpretRemoteVideoProbeResponse(
                500, """{"error":{"message":"could not load model weights"}}""", BLUE_THEN_RED,
            ).support,
        )
        assertEquals(
            RemoteVideoSupport.UNAVAILABLE,
            interpretRemoteVideoProbeResponse(
                503, """{"error":{"message":"video input is not supported"}}""", BLUE_THEN_RED,
            ).support,
        )
        assertEquals(
            RemoteVideoSupport.UNAVAILABLE,
            interpretRemoteVideoProbeResponse(
                404, """{"error":{"message":"model not found"}}""", BLUE_THEN_RED,
            ).support,
        )
    }

    @Test
    fun `diagnostics distinguish malformed replies wrong answers server errors and timeouts`() {
        assertEquals(
            RemoteVideoProbeResult(RemoteVideoSupport.UNAVAILABLE, RemoteVideoProbeFailure.INVALID_RESPONSE, 200),
            interpretRemoteVideoProbeResponse(200, "<html>incomplete response</html>", BLUE_THEN_RED),
        )
        assertEquals(
            RemoteVideoProbeFailure.INVALID_RESPONSE,
            interpretRemoteVideoProbeResponse(200, """{"choices":[{"message":{"content":""}}]}""", BLUE_THEN_RED).failure,
        )
        assertEquals(
            RemoteVideoProbeResult(RemoteVideoSupport.UNAVAILABLE, RemoteVideoProbeFailure.ANSWER_MISMATCH, 200),
            probeAnswerResult("B", BLUE_THEN_RED),
        )
        assertEquals(
            RemoteVideoProbeResult(RemoteVideoSupport.UNAVAILABLE, RemoteVideoProbeFailure.SERVER_ERROR, 502),
            interpretRemoteVideoProbeResponse(502, "<html>bad gateway</html>", BLUE_THEN_RED),
        )
        assertEquals(RemoteVideoProbeFailure.TIMEOUT, classifyVideoProbeIOException(SocketTimeoutException()))
        assertEquals(RemoteVideoProbeFailure.TIMEOUT, classifyVideoProbeIOException(InterruptedIOException("timeout")))
        assertEquals(RemoteVideoProbeFailure.NETWORK, classifyVideoProbeIOException(ConnectException("connection refused")))
    }

    private fun probeAnswer(content: String, sample: VideoProbeSample): RemoteVideoSupport =
        probeAnswerResult(content, sample).support

    private fun probeAnswerResult(content: String, sample: VideoProbeSample): RemoteVideoProbeResult =
        interpretRemoteVideoProbeResponse(200, """{"choices":[{"message":{"content":${JSONObject.quote(content)}}}]}""", sample)
}
