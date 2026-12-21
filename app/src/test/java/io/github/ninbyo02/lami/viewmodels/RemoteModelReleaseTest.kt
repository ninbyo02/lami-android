package io.github.ninbyo02.lami.viewmodels

import io.github.ninbyo02.lami.ui.screens.settings.LemonadeAutoUnloadMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
        val busy = AtomicBoolean(false)
        val released = CopyOnWriteArrayList<String>()
        LocalStreamingChatServer(management = { line, headers, body ->
            when {
                line.startsWith("GET /api/v1/health ") -> {
                    val loaded = JSONArray()
                    listOf("chosen", "other").filter { it !in released }.forEach { name ->
                        loaded.put(JSONObject().put("model_name", name).put("last_use", 200L)
                            .put("busy", name == "chosen" && busy.get()))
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
            assertFalse(release.release("chosen", expectedLastUse = 200L, allowRelease = { false }))
            busy.set(true)
            assertNotNull(runCatching { release.release("chosen", expectedLastUse = 200L) }.exceptionOrNull())
            busy.set(false)
            assertEquals(emptyList<String>(), released)
            assertTrue(release.release("chosen", expectedLastUse = 200L))
            assertEquals(listOf("chosen"), released)
            assertEquals(listOf("other"), release.models().map { it.id })
        }
    }

    @Test
    fun cancellingPendingHealthCheckDoesNotSendAnUnload() = runBlocking {
        val healthStarted = CountDownLatch(1)
        val finishHealth = CountDownLatch(1)
        val unloads = CopyOnWriteArrayList<String>()
        LocalStreamingChatServer(management = { line, _, _ ->
            if (line.startsWith("GET /api/v1/health ")) {
                healthStarted.countDown()
                finishHealth.await(10, TimeUnit.SECONDS)
                200 to JSONObject().put("all_models_loaded", JSONArray().put(
                    JSONObject().put("model_name", "chosen").put("last_use", 200L)))
            } else {
                unloads += line
                200 to JSONObject()
            }
        }).use { server ->
            val url = "${server.url}/api/v1"
            val release = RemoteModelRelease(RemoteProvider.LEMONADE, url, StrataConnectionSettings(url))
            val job = launch { release.release("chosen", expectedLastUse = 200L) }
            try {
                assertTrue(withContext(Dispatchers.IO) { healthStarted.await(5, TimeUnit.SECONDS) })
                withTimeout(2_000) { job.cancelAndJoin() }
                assertTrue(unloads.isEmpty())
            } finally {
                finishHealth.countDown()
                job.cancelAndJoin()
            }
        }
    }

    @Test
    fun yasakaniListsResidentModelsAndQueuesReleaseThroughTheRegisteredBridge() = runBlocking {
        val loaded = AtomicBoolean(false)
        val queued = AtomicBoolean(false)
        LocalStreamingChatServer(management = { line, headers, body ->
            when {
                line.startsWith("GET /health ") && headers.contains("Bearer engine-key") ->
                    200 to JSONObject().put("model", "qwen4").put("loaded", loaded.get())
                line.startsWith("POST /bridge/v1/model-release ") && headers.contains("Bearer bridge-key") -> {
                    if (JSONObject(body).getString("action") == "unload") {
                        assertEquals("qwen4", JSONObject(body).getString("model"))
                        queued.set(true)
                        loaded.set(false)
                        200 to JSONObject().put("model", "qwen4").put("status", "pending").put("id", "release-id")
                    } else {
                        200 to JSONObject().put("model", "qwen4").put("status", if (queued.get()) "unloaded" else "idle")
                            .put("id", "release-id")
                    }
                }
                else -> 401 to JSONObject()
            }
        }).use { server ->
            val api = "${server.url}/v1"
            val release = RemoteModelRelease(
                RemoteProvider.YASAKANI, api, StrataConnectionSettings(api, "engine-key", exactApiPath = true),
                StrataConnectionSettings("${server.url}/bridge/v1", "bridge-key", exactApiPath = true),
            )
            assertEquals("qwen4", release.registeredYasakaniModel())
            assertTrue(release.models().isEmpty())
            assertTrue(release.release("qwen4"))
            assertFalse(queued.get())
            loaded.set(true)
            assertEquals(listOf("qwen4"), release.models().map { it.id })
            assertTrue(release.release("qwen4"))
            assertTrue(queued.get())
            assertTrue(release.models().isEmpty())
        }
    }

    @Test
    fun termuxUsesItsUnloadApiOnlyWhenAdvertised() = runBlocking {
        val supported = AtomicBoolean(false)
        val busy = AtomicBoolean(false)
        val closed = AtomicBoolean(false)
        LocalStreamingChatServer(management = { line, headers, body ->
            when {
                line.startsWith("GET /api/ps ") -> {
                    val models = JSONArray()
                    if (!closed.get()) models.put(JSONObject().put("name", "lami:latest").put("busy", busy.get()))
                    200 to JSONObject().put("models", models).put("supports_unload", supported.get())
                }
                line.startsWith("POST /api/unload ") && headers.contains("Bearer termux-key") -> {
                    assertEquals("lami:latest", JSONObject(body).getString("model"))
                    closed.set(true)
                    200 to JSONObject()
                }
                else -> 404 to JSONObject()
            }
        }).use { server ->
            val release = RemoteModelRelease(
                RemoteProvider.LAMI_TERMUX, server.url, StrataConnectionSettings(server.url, "termux-key"),
            )
            assertNotNull(runCatching { release.release("lami:latest") }.exceptionOrNull())
            assertFalse(closed.get())
            supported.set(true)
            busy.set(true)
            assertNotNull(runCatching { release.release("lami:latest") }.exceptionOrNull())
            assertFalse(closed.get())
            busy.set(false)
            assertTrue(release.release("lami:latest"))
            assertTrue(closed.get())
        }
    }

    @Test
    fun vllmSleepsItsServerAndUsesTheSleepingStatusToConfirmReleaseAndWake() = runBlocking {
        val sleeping = AtomicBoolean(false)
        val requested = CopyOnWriteArrayList<String>()
        LocalStreamingChatServer(management = { line, headers, _ ->
            if (!headers.contains("Bearer vllm-key")) {
                401 to JSONObject()
            } else when {
                line.startsWith("GET /inference/is_sleeping ") ->
                    200 to JSONObject().put("is_sleeping", sleeping.get())
                line.startsWith("GET /inference/v1/models ") ->
                    200 to JSONObject().put("data", JSONArray().put(JSONObject().put("id", "qwen")))
                line.startsWith("POST /inference/sleep?level=1&mode=wait ") -> {
                    requested += "sleep"
                    sleeping.set(true)
                    200 to JSONObject()
                }
                line.startsWith("POST /inference/wake_up ") -> {
                    requested += "wake"
                    sleeping.set(false)
                    200 to JSONObject()
                }
                else -> 404 to JSONObject()
            }
        }).use { server ->
            val url = "${server.url}/inference/v1"
            val release = RemoteModelRelease(RemoteProvider.VLLM, url, StrataConnectionSettings(url, "vllm-key", true))
            assertEquals(listOf("qwen"), release.models().map { it.id })
            assertNotNull(runCatching { release.release("previous-model") }.exceptionOrNull())
            assertTrue(requested.isEmpty())
            assertTrue(release.release("qwen"))
            assertTrue(release.readState().sleeping)
            assertTrue(release.release("qwen"))
            assertTrue(release.wakeVllm())
            assertFalse(release.readState().sleeping)
            assertEquals(listOf("sleep", "wake"), requested)
        }
    }

    @Test
    fun openAiCompatibilityAloneDoesNotAuthorizeUnloadingButRouterStatusDoes() = runBlocking {
        val router = AtomicBoolean(false)
        val released = AtomicBoolean(false)
        LocalStreamingChatServer(management = { line, _, body ->
            when {
                line.startsWith("GET /proxy/models ") -> {
                    val model = JSONObject().put("id", "owner/model")
                    if (router.get()) model.put("status", JSONObject().put("value", if (released.get()) "unloaded" else "loaded"))
                    200 to JSONObject().put("data", JSONArray().put(model))
                }
                line.startsWith("POST /proxy/models/unload ") -> {
                    assertEquals("owner/model", JSONObject(body).getString("model"))
                    released.set(true)
                    200 to JSONObject().put("success", true)
                }
                else -> 404 to JSONObject()
            }
        }).use { server ->
            val url = "${server.url}/proxy/v1"
            val release = RemoteModelRelease(RemoteProvider.OPENAI_COMPATIBLE, url, StrataConnectionSettings(url))
            assertNotNull(runCatching { release.release("owner/model") }.exceptionOrNull())
            assertFalse(released.get())
            router.set(true)
            assertTrue(release.release("owner/model"))
            assertTrue(released.get())
            assertTrue(release.models().isEmpty())
        }
    }
}
