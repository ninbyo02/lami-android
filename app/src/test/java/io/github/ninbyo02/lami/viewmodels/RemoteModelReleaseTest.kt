package io.github.ninbyo02.lami.viewmodels

import io.github.ninbyo02.lami.ui.screens.settings.LemonadeAutoUnloadMode
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class RemoteModelReleaseTest {
    @Test
    fun lmStudioReleasesOnlyTheChosenLoadedInstance() = runBlocking {
        val released = CopyOnWriteArrayList<String>()
        LocalStreamingChatServer(management = { line, headers, body ->
            val authorized = headers.lineSequence().any { it.equals("Authorization: Bearer studio-fixture", ignoreCase = true) }
            when {
                !authorized -> 401 to JSONObject()
                line.startsWith("GET /lab/api/v1/models ") -> {
                    val instances = JSONArray()
                    listOf("family:1", "family:2").filter { it !in released }.forEach { id ->
                        instances.put(JSONObject().put("id", id))
                    }
                    200 to JSONObject().put("models", JSONArray().put(JSONObject()
                        .put("key", "family").put("loaded_instances", instances)))
                }
                line.startsWith("POST /lab/api/v1/models/unload ") -> {
                    val instance = JSONObject(body).getString("instance_id")
                    released += instance
                    200 to JSONObject().put("instance_id", instance)
                }
                else -> 404 to JSONObject()
            }
        }).use { server ->
            val url = "${server.url}/lab/v1"
            val release = RemoteModelRelease(RemoteProvider.LM_STUDIO, url, StrataConnectionSettings(url, "studio-fixture", true))
            assertEquals(listOf("family:1", "family:2"), release.models().map { it.id })
            assertTrue(release.release("family"))
            assertTrue(released.isEmpty())
            assertTrue(release.release("family:2"))
            assertEquals(listOf("family:2"), released)
            assertEquals(listOf("family:1"), release.models().map { it.id })
        }
    }

    @Test
    fun lmStudioTtlUsesServerIdleTimeAndLeavesOtherProvidersAlone() {
        assertEquals(1L, RemoteProvider.LM_STUDIO.lmStudioIdleTtl(LemonadeAutoUnloadMode.AFTER_RESPONSE))
        assertEquals(300L, RemoteProvider.LM_STUDIO.lmStudioIdleTtl(LemonadeAutoUnloadMode.AFTER_5_MIN))
        assertNull(RemoteProvider.LM_STUDIO.lmStudioIdleTtl(LemonadeAutoUnloadMode.OFF))
        assertNull(RemoteProvider.VLLM.lmStudioIdleTtl(LemonadeAutoUnloadMode.AFTER_5_MIN))
    }

    @Test
    fun strataProxyUnloadsTheChosenModelUsingItsEncodedId() = runBlocking {
        val unloadedPaths = CopyOnWriteArrayList<String>()
        LocalStreamingChatServer(management = { line, _, _ ->
            when {
                line.startsWith("GET /running ") -> {
                    val running = JSONArray().put(JSONObject().put("model", "other").put("state", "ready"))
                    if (unloadedPaths.isEmpty()) running.put(JSONObject().put("model", "author/chosen"))
                    200 to JSONObject().put("running", running)
                }
                line.startsWith("POST /api/models/unload/") -> {
                    unloadedPaths += line.split(' ')[1]
                    200 to JSONObject()
                }
                else -> 404 to JSONObject()
            }
        }).use { server ->
            val url = "${server.url}/v1"
            val release = RemoteModelRelease(RemoteProvider.STRATA, url, StrataConnectionSettings(url, exactApiPath = true))
            assertTrue(release.release("author/chosen"))
            assertEquals(listOf("/api/models/unload/author%2Fchosen"), unloadedPaths)
            assertEquals(listOf("other"), release.models().map { it.id })
        }
    }

    @Test
    fun nativeStrataRequiresAnIdleMatchingModel() = runBlocking {
        val loaded = AtomicBoolean(true)
        val busy = AtomicBoolean(true)
        val unloaded = CopyOnWriteArrayList<String>()
        LocalStreamingChatServer(management = { line, _, body ->
            when {
                line.startsWith("GET /v1/status ") -> {
                    200 to JSONObject().put("service", "strata").put("model", "native")
                        .put("loaded", loaded.get())
                        .put("activity", JSONObject().put("in_flight", if (busy.get()) 1 else 0))
                }
                line.startsWith("POST /v1/unload ") -> {
                    unloaded += JSONObject(body).getString("model")
                    loaded.set(false)
                    200 to JSONObject().put("status", "unloaded")
                }
                else -> 404 to JSONObject()
            }
        }).use { server ->
            val url = "${server.url}/v1"
            val release = RemoteModelRelease(RemoteProvider.STRATA, url, StrataConnectionSettings(url, exactApiPath = true))
            assertTrue(release.models().single().busy)
            assertNotNull(runCatching { release.release("native") }.exceptionOrNull())
            assertTrue(release.release("other"))
            assertTrue(unloaded.isEmpty())
            busy.set(false)
            assertTrue(release.release("native"))
            assertEquals(listOf("native"), unloaded)
        }
    }

    @Test
    fun lemonadeChecksLastUseAndReleasesOnlyTheRequestedModel() = runBlocking {
        val released = CopyOnWriteArrayList<String>()
        LocalStreamingChatServer(management = { line, headers, body ->
            when {
                line.startsWith("GET /api/v1/health ") -> {
                    val loaded = JSONArray()
                    listOf("chosen", "other").filter { it !in released }.forEach { name ->
                        loaded.put(JSONObject().put("model_name", name).put("last_use", 200L))
                    }
                    200 to JSONObject().put("all_models_loaded", loaded).put("model_loaded", "other")
                }
                line.startsWith("POST /api/v1/unload ") -> {
                    val authorized = headers.lineSequence().any {
                        it.substringBefore(':').equals("Authorization", ignoreCase = true) &&
                            it.substringAfter(':').trim() == "Bearer fixture"
                    }
                    if (authorized) {
                        released += JSONObject(body).getString("model_name")
                        200 to JSONObject()
                    } else {
                        401 to JSONObject()
                    }
                }
                else -> 404 to JSONObject()
            }
        }).use { server ->
            val url = "${server.url}/api/v1"
            val release = RemoteModelRelease(RemoteProvider.LEMONADE, url, StrataConnectionSettings(url, "fixture", true))
            assertFalse(release.release("chosen", expectedLastUse = 100L))
            assertEquals(emptyList<String>(), released)
            assertTrue(release.release("chosen", expectedLastUse = 200L))
            assertEquals(listOf("chosen"), released)
            assertEquals(listOf("other"), release.models().map { it.id })
        }
    }
}
