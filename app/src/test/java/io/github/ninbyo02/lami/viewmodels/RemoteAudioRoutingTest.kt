package io.github.ninbyo02.lami.viewmodels

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class RemoteAudioRoutingTest {
    @Test
    fun `native models probe retains the configured reverse proxy prefix`() {
        assertEquals("https://localhost:1234/api/v1/models", lmStudioNativeModelsUrl("localhost:1234").toString())
        assertEquals(
            "https://example.com/local-lm/api/v1/models",
            lmStudioNativeModelsUrl("https://example.com/local-lm/v1/").toString(),
        )
        assertEquals(
            "https://example.com/local-lm/api/v1/models",
            lmStudioNativeModelsUrl("https://example.com/local-lm/api/v1/").toString(),
        )
        assertNull(lmStudioNativeModelsUrl(""))
    }

    @Test
    fun `identifies LM Studio from its native model shape`() {
        assertTrue(isLmStudioNativeModelsResponse("""
            {"models":[{"type":"llm","publisher":"google","key":"google/gemma4","loaded_instances":[]}]}
        """.trimIndent()))
        assertFalse(isLmStudioNativeModelsResponse("""{"models":[{"name":"other-model"}]}"""))
        assertFalse(isLmStudioNativeModelsResponse("""{"data":[{"id":"google/gemma4"}]}"""))
        assertFalse(isLmStudioNativeModelsResponse("invalid response"))
    }

    @Test
    fun `explicit providers select audio transport without a network probe`() = runBlocking {
        assertEquals(RemoteAudioDelivery.LOCAL_TRANSCRIPT, resolveRemoteAudioDelivery(RemoteProvider.LM_STUDIO, ""))
        assertEquals(RemoteAudioDelivery.DIRECT, resolveRemoteAudioDelivery(RemoteProvider.OLLAMA, ""))
        assertEquals(RemoteAudioDelivery.DIRECT, resolveRemoteAudioDelivery(RemoteProvider.LEMONADE, ""))
    }

    @Test
    fun `transcript is appended while retaining the user's question`() {
        assertEquals(
            "短く要約して。\n\n添付音声の文字起こし\nまず左折します。",
            promptWithRemoteAudioTranscript("短く要約して。", "まず左折します。"),
        )
    }
}
