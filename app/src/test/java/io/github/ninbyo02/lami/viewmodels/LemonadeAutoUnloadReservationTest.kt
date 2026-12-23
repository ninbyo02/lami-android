package io.github.ninbyo02.lami.viewmodels

import androidx.lifecycle.viewModelScope
import io.github.ninbyo02.lami.UiState
import io.github.ninbyo02.lami.api.RetrofitClient
import io.github.ninbyo02.lami.db.AppDatabase
import io.github.ninbyo02.lami.db.entity.BaseUrl
import io.github.ninbyo02.lami.db.repository.BaseUrlProvider
import io.github.ninbyo02.lami.db.repository.BaseUrlRepository
import io.github.ninbyo02.lami.db.repository.ChatRepository
import io.github.ninbyo02.lami.db.repository.ModelPreferenceRepository
import io.github.ninbyo02.lami.ui.screens.settings.LemonadeAutoUnloadMode
import io.github.ninbyo02.lami.ui.screens.settings.PendingLemonadeAutoUnload
import io.github.ninbyo02.lami.ui.screens.settings.ServerProfiles
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import java.io.BufferedWriter
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LemonadeAutoUnloadReservationTest {
    // Real delays keep five-minute reservations pending while the HTTP and
    // DataStore transactions are deliberately interleaved.
    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

    @Before
    fun setUp() = Dispatchers.setMain(main)

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        main.close()
    }

    @Test
    fun legacyAndNewReservationIdsPreventStaleDeletion() = runBlocking(main) {
        withLemonadeSettings { settings ->
            val legacy = expiredReservation("http://localhost:13305")
            val replacement = legacy.copy(reservationId = "first")
            val newer = replacement.copy(reservationId = "second")
            settings.savePendingLemonadeAutoUnload(legacy)
            settings.savePendingLemonadeAutoUnload(replacement)
            settings.clearPendingLemonadeAutoUnload(legacy)
            assertEquals(replacement, settings.getPendingLemonadeAutoUnloadOrNull())
            settings.savePendingLemonadeAutoUnload(newer)
            settings.clearPendingLemonadeAutoUnload(replacement)
            assertEquals(newer, settings.getPendingLemonadeAutoUnloadOrNull())
        }
    }

    @Test
    fun staleSaveChecksOwnershipAfterEarlierDataStoreTransaction() = runBlocking(main) {
        withLemonadeSettings { settings ->
            val old = expiredReservation("http://localhost:13305").copy(reservationId = "old")
            val replacement = old.copy(reservationId = "new")
            val transactionEntered = CountDownLatch(1)
            val finishTransaction = CountDownLatch(1)
            val oldCurrent = AtomicBoolean(true)
            val writer = async(Dispatchers.IO) {
                settings.savePendingLemonadeAutoUnload(replacement) { _, _ ->
                    transactionEntered.countDown()
                    check(finishTransaction.await(10, TimeUnit.SECONDS))
                    true
                }
            }
            try {
                await(transactionEntered)
                val staleWriter = async(start = CoroutineStart.UNDISPATCHED) {
                    settings.savePendingLemonadeAutoUnload(old) { _, _ -> oldCurrent.get() }
                }
                oldCurrent.set(false)
                finishTransaction.countDown()
                assertTrue(writer.await())
                assertFalse(staleWriter.await())
                assertFalse(settings.savePendingLemonadeAutoUnload(old) { stored, _ -> stored == null })
                assertEquals(replacement, settings.getPendingLemonadeAutoUnloadOrNull())
            } finally {
                finishTransaction.countDown()
            }
        }
    }

    @Test
    fun queuedModeChangeIsVisibleWhenAnOldReservationRequestsAdmission() = runBlocking(main) {
        withLemonadeSettings { settings ->
            val pending = expiredReservation("http://localhost:13305")
            settings.savePendingLemonadeAutoUnload(pending)
            val transactionEntered = CountDownLatch(1)
            val finishTransaction = CountDownLatch(1)
            val writer = async(Dispatchers.IO) {
                settings.savePendingLemonadeAutoUnload(pending) { _, _ ->
                    transactionEntered.countDown()
                    check(finishTransaction.await(10, TimeUnit.SECONDS))
                    true
                }
            }
            try {
                await(transactionEntered)
                val changeMode = async(start = CoroutineStart.UNDISPATCHED) {
                    settings.saveLemonadeAutoUnloadMode(LemonadeAutoUnloadMode.AFTER_15_MIN)
                }
                val staleSave = async(start = CoroutineStart.UNDISPATCHED) {
                    settings.savePendingLemonadeAutoUnload(pending.copy(reservationId = "stale")) { _, current ->
                        current.provider == RemoteProvider.LEMONADE && current.unloadMode == pending.mode
                    }
                }
                val oldAdmission = async(start = CoroutineStart.UNDISPATCHED) {
                    settings.consumePendingLemonadeAutoUnload(pending) { current ->
                        current.provider == RemoteProvider.LEMONADE && current.unloadMode == pending.mode
                    }
                }
                finishTransaction.countDown()
                assertTrue(writer.await())
                changeMode.await()
                assertFalse(staleSave.await())
                assertFalse(oldAdmission.await())
                assertEquals(pending, settings.getPendingLemonadeAutoUnloadOrNull())
            } finally {
                finishTransaction.countDown()
            }
        }
    }

    @Test
    fun admittedDelayedUnloadFinishesBeforeNewInferenceAndItsReservation() = runBlocking(main) {
        withLemonadeSettings { settings ->
            val unloadStarted = CountDownLatch(1)
            val finishUnload = CountDownLatch(1)
            val inferenceReady = CountDownLatch(1)
            val chatStarted = CountDownLatch(1)
            val oldLoaded = AtomicBoolean(true)
            val posts = CopyOnWriteArrayList<String>()
            LocalStreamingChatServer(management = { line, _, body ->
                when {
                    line.startsWith("GET /v1/health ") ->
                        200 to if (oldLoaded.get()) health("fixture-model", "new-model") else health("new-model")
                    line.startsWith("POST /v1/unload ") -> {
                        posts += JSONObject(body).getString("model_name")
                        unloadStarted.countDown()
                        check(finishUnload.await(10, TimeUnit.SECONDS))
                        oldLoaded.set(false)
                        200 to JSONObject()
                    }
                    else -> 200 to JSONObject()
                }
            }) { _, out ->
                chatStarted.countDown()
                writeReply(out)
            }.use { server ->
                val url = "${server.url}/v1"
                val old = expiredReservation(url).copy(reservationId = "admitted")
                settings.savePendingLemonadeAutoUnload(old)
                withModel(settings, url) { vm ->
                    try {
                        await(unloadStarted)
                        assertNull(settings.getPendingLemonadeAutoUnloadOrNull())
                        val next = async {
                            vm.sendPrompt("new question", "new-model", includeHistory = false,
                                onInferenceStarting = { inferenceReady.countDown() })
                        }
                        await(inferenceReady)
                        assertFalse(withContext(Dispatchers.IO) { chatStarted.await(200, TimeUnit.MILLISECONDS) })
                        finishUnload.countDown()
                        next.await()
                        await(chatStarted)
                        val replacement = requireNotNull(awaitReservation(settings) { it?.targetModel == "new-model" })
                        assertNotNull(replacement.reservationId)
                        assertEquals(listOf("fixture-model"), posts.toList())
                    } finally {
                        finishUnload.countDown()
                    }
                }
            }
        }
    }

    @Test
    fun modeChangeDuringLastUseCaptureCannotSaveAnObsoleteReservation() = runBlocking(main) {
        withLemonadeSettings { settings ->
            val captureStarted = CountDownLatch(1)
            val finishCapture = CountDownLatch(1)
            val captureReturned = CountDownLatch(1)
            val healthCalls = AtomicInteger()
            val posts = CopyOnWriteArrayList<String>()
            LocalStreamingChatServer(management = { line, _, body ->
                when {
                    line.startsWith("GET /v1/health ") -> {
                        if (healthCalls.incrementAndGet() == 1) {
                            captureStarted.countDown()
                            check(finishCapture.await(10, TimeUnit.SECONDS))
                            captureReturned.countDown()
                        }
                        200 to health("fixture-model", "new-model")
                    }
                    line.startsWith("POST /v1/unload ") -> {
                        posts += JSONObject(body).getString("model_name")
                        200 to JSONObject()
                    }
                    else -> 200 to JSONObject()
                }
            }) { _, out -> writeReply(out) }.use { server ->
                val url = "${server.url}/v1"
                try {
                    withModel(settings, url) { vm ->
                        vm.sendPrompt("first question", "fixture-model", includeHistory = false)
                        await(captureStarted)
                        settings.saveLemonadeAutoUnloadMode(LemonadeAutoUnloadMode.AFTER_15_MIN)
                        finishCapture.countDown()
                        await(captureReturned)
                        delay(300)
                        assertNull(settings.getPendingLemonadeAutoUnloadOrNull())

                        vm.sendPrompt("new question", "new-model", includeHistory = false)
                        val saved = requireNotNull(awaitReservation(settings) { it?.targetModel == "new-model" })
                        assertEquals(LemonadeAutoUnloadMode.AFTER_15_MIN, saved.mode)
                        assertNotNull(saved.reservationId)
                        assertEquals(10L, saved.expectedLastUse)
                        assertTrue(posts.isEmpty())
                    }
                    assertEquals("new-model", settings.getPendingLemonadeAutoUnloadOrNull()?.targetModel)
                } finally {
                    finishCapture.countDown()
                }
            }
        }
    }

    @Test
    fun restartDuringRestoredHealthCheckPreservesReservationAndReleasesOnlyItsModel() = runBlocking(main) {
        withLemonadeSettings { settings ->
            val firstHealthStarted = CountDownLatch(1)
            val finishFirstHealth = CountDownLatch(1)
            val unloaded = CountDownLatch(1)
            val chosenLoaded = AtomicBoolean(true)
            val healthCalls = AtomicInteger()
            val posts = CopyOnWriteArrayList<String>()
            LocalStreamingChatServer(management = { line, _, body ->
                when {
                    line.startsWith("GET /v1/health ") -> {
                        if (healthCalls.incrementAndGet() == 1) {
                            firstHealthStarted.countDown()
                            check(finishFirstHealth.await(10, TimeUnit.SECONDS))
                        }
                        200 to if (chosenLoaded.get()) health("other-model", "fixture-model") else health("other-model")
                    }
                    line.startsWith("POST /v1/unload ") -> {
                        posts += JSONObject(body).getString("model_name")
                        chosenLoaded.set(false)
                        unloaded.countDown()
                        200 to JSONObject()
                    }
                    else -> 200 to JSONObject()
                }
            }).use { server ->
                val url = "${server.url}/v1"
                val legacy = expiredReservation(url)
                settings.savePendingLemonadeAutoUnload(legacy)
                try {
                    // Terminate the first ViewModel before the health response is available.
                    withModel(settings, url) { await(firstHealthStarted) }
                    assertEquals(legacy, settings.getPendingLemonadeAutoUnloadOrNull())
                    finishFirstHealth.countDown()
                    withModel(settings, url) {
                        await(unloaded)
                        awaitReservation(settings) { it == null }
                        assertEquals(listOf("fixture-model"), posts.toList())
                    }
                } finally {
                    finishFirstHealth.countDown()
                }
            }
        }
    }

    @Test
    fun newInferenceRevokesRestoredReservationAndCanPersistItsOwn() = runBlocking(main) {
        withLemonadeSettings { settings ->
            val healthStarted = CountDownLatch(1)
            val finishHealth = CountDownLatch(1)
            val inferenceStarted = CountDownLatch(1)
            val finishInference = CountDownLatch(1)
            val healthCalls = AtomicInteger()
            val posts = CopyOnWriteArrayList<String>()
            LocalStreamingChatServer(management = { line, _, body ->
                when {
                    line.startsWith("GET /v1/health ") -> {
                        if (healthCalls.incrementAndGet() == 1) {
                            healthStarted.countDown()
                            check(finishHealth.await(10, TimeUnit.SECONDS))
                        }
                        200 to health("fixture-model", "new-model")
                    }
                    line.startsWith("POST /v1/unload ") -> {
                        posts += JSONObject(body).getString("model_name")
                        200 to JSONObject()
                    }
                    else -> 200 to JSONObject()
                }
            }) { _, out ->
                inferenceStarted.countDown()
                check(finishInference.await(10, TimeUnit.SECONDS))
                writeReply(out)
            }.use { server ->
                val url = "${server.url}/v1"
                val old = expiredReservation(url).copy(reservationId = "restored")
                settings.savePendingLemonadeAutoUnload(old)
                withModel(settings, url) { vm ->
                    try {
                        await(healthStarted)
                        val inference = async { vm.sendPrompt("new question", "new-model", includeHistory = false) }
                        await(inferenceStarted)
                        assertNull(settings.getPendingLemonadeAutoUnloadOrNull())
                        finishHealth.countDown()
                        delay(300)
                        assertTrue(vm.hasActiveRemoteRequest())
                        assertTrue(posts.isEmpty())
                        finishInference.countDown()
                        inference.await()
                        assertTrue(vm.uiState.value is UiState.Success)
                        val replacement = requireNotNull(awaitReservation(settings) { it?.targetModel == "new-model" })
                        assertNotNull(replacement.reservationId)
                        settings.clearPendingLemonadeAutoUnload(old)
                        assertEquals(replacement, settings.getPendingLemonadeAutoUnloadOrNull())
                    } finally {
                        finishHealth.countDown()
                        finishInference.countDown()
                    }
                }
            }
        }
    }

    @Test
    fun selectingAnotherLemonadeEndpointWithSameModeInvalidatesRestoredReservation() = runBlocking(main) {
        withLemonadeSettings { settings ->
            val healthStarted = CountDownLatch(1)
            val finishHealth = CountDownLatch(1)
            val posted = CountDownLatch(1)
            LocalStreamingChatServer(management = { line, _, _ ->
                when {
                    line.startsWith("GET /v1/health ") -> {
                        healthStarted.countDown()
                        check(finishHealth.await(10, TimeUnit.SECONDS))
                        200 to health("fixture-model")
                    }
                    line.startsWith("POST /v1/unload ") -> {
                        posted.countDown()
                        200 to JSONObject()
                    }
                    else -> 200 to JSONObject()
                }
            }).use { first ->
                LocalStreamingChatServer().use { second ->
                    val database = AppDatabase.getDatabase(RuntimeEnvironment.getApplication())
                    val dao = database.baseUrlDao()
                    val previous = dao.getActive()
                    val repository = BaseUrlRepository(dao)
                    val profiles = ServerProfiles(database)
                    val firstEndpoint = BaseUrl(url = "${first.url}/v1",
                        provider = RemoteProvider.LEMONADE.storageValue, unloadMode = LemonadeAutoUnloadMode.AFTER_5_MIN.storageValue)
                    val secondEndpoint = firstEndpoint.copy(url = "${second.url}/v1")
                    val a = firstEndpoint.copy(id = dao.insert(firstEndpoint).toInt())
                    val b = secondEndpoint.copy(id = dao.insert(secondEndpoint).toInt())
                    try {
                        profiles.selectEndpoint(a)
                        settings.savePendingLemonadeAutoUnload(expiredReservation(a.url))
                        withModel(settings, repository.activeBaseUrl) {
                            await(healthStarted)
                            profiles.selectEndpoint(b)
                            awaitReservation(settings) { it == null }
                            finishHealth.countDown()
                            assertFalse(withContext(Dispatchers.IO) { posted.await(500, TimeUnit.MILLISECONDS) })
                        }
                    } finally {
                        finishHealth.countDown()
                        dao.deleteById(a.id)
                        dao.deleteById(b.id)
                        if (previous != null) profiles.selectEndpoint(previous)
                        else repository.refreshActiveBaseUrl()
                    }
                }
            }
        }
    }

    @Test
    fun restoresAndReschedulesForEquivalentSavedUrl() = runBlocking(main) {
        withLemonadeSettings { settings ->
            val loaded = AtomicBoolean(true)
            val unloaded = CountDownLatch(1)
            val posts = CopyOnWriteArrayList<String>()
            LocalStreamingChatServer(management = { line, _, body ->
                when {
                    line.startsWith("GET /v1/health ") ->
                        200 to if (loaded.get()) health("other-model", "fixture-model") else health("other-model")
                    line.startsWith("POST /v1/unload ") -> {
                        posts += JSONObject(body).getString("model_name")
                        loaded.set(false)
                        unloaded.countDown()
                        200 to JSONObject()
                    }
                    else -> 200 to JSONObject()
                }
            }) { _, out ->
                loaded.set(true)
                writeReply(out)
            }.use { server ->
                val canonical = "${server.url}/v1"
                // Legacy settings accepted this spelling and the profile migration
                // retains the stored URL. Retrofit uses its canonical spelling.
                val endpoint = BaseUrl(
                    url = canonical.replaceFirst("http://", "HTTP://"),
                    provider = RemoteProvider.LEMONADE.storageValue,
                    unloadMode = LemonadeAutoUnloadMode.AFTER_5_MIN.storageValue,
                )
                val database = AppDatabase.getDatabase(RuntimeEnvironment.getApplication())
                val dao = database.baseUrlDao()
                val previous = dao.getActive()
                val repository = BaseUrlRepository(dao)
                val profiles = ServerProfiles(database)
                val saved = endpoint.copy(id = dao.insert(endpoint).toInt())
                try {
                    profiles.selectEndpoint(saved)
                    assertEquals(canonical, repository.activeBaseUrl.value)
                    settings.savePendingLemonadeAutoUnload(expiredReservation(canonical))
                    withModel(settings, repository.activeBaseUrl) { vm ->
                        await(unloaded)
                        awaitReservation(settings) { it == null }
                        assertEquals(listOf("fixture-model"), posts.toList())

                        vm.sendPrompt("new question", "fixture-model", includeHistory = false)
                        assertTrue(vm.uiState.value is UiState.Success)
                        val replacement = requireNotNull(awaitReservation(settings) { it?.targetModel == "fixture-model" })
                        assertEquals(canonical, replacement.baseUrl.trimEnd('/'))
                        assertNotNull(replacement.reservationId)
                        assertEquals(listOf("fixture-model"), posts.toList())
                    }
                } finally {
                    dao.deleteById(saved.id)
                    if (previous != null) profiles.selectEndpoint(previous)
                    else repository.refreshActiveBaseUrl()
                }
            }
        }
    }

    private suspend fun withLemonadeSettings(check: suspend (SettingsPreferences) -> Unit) {
        val settings = SettingsPreferences(RuntimeEnvironment.getApplication())
        val previous = settings.legacyServerSettings()
        val previousPending = settings.getPendingLemonadeAutoUnloadOrNull()
        val previousUrl = RetrofitClient.currentBaseUrl()
        try {
            previousPending?.let { settings.clearPendingLemonadeAutoUnload(it) }
            settings.saveRemoteProvider(RemoteProvider.LEMONADE)
            settings.saveLemonadeAutoUnloadMode(LemonadeAutoUnloadMode.AFTER_5_MIN)
            settings.saveCodexEnabled(false)
            check(settings)
        } finally {
            settings.getPendingLemonadeAutoUnloadOrNull()?.let { settings.clearPendingLemonadeAutoUnload(it) }
            previousPending?.let { settings.savePendingLemonadeAutoUnload(it) }
            settings.saveRemoteProvider(previous.provider)
            settings.saveLemonadeAutoUnloadMode(previous.unloadMode)
            settings.saveCodexEnabled(previous.codex.enabled)
            RetrofitClient.initialize(selectedServer(previousUrl))
        }
    }

    private suspend fun withModel(settings: SettingsPreferences, url: String, check: suspend (OllamaViewModel) -> Unit) {
        RetrofitClient.initialize(selectedServer(url))
        withModel(settings, MutableStateFlow(url), check)
    }

    private suspend fun withModel(settings: SettingsPreferences, url: StateFlow<String>, check: suspend (OllamaViewModel) -> Unit) {
        val vm = OllamaViewModel(ChatRepository(FakeMessageDao(), FakeChatDao()),
            ModelPreferenceRepository(FakeModelPreferenceDao()), settings, null, url, shouldAutoLoadModels = false)
        try {
            check(vm)
        } finally {
            vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    private fun selectedServer(url: String) = BaseUrlProvider {
        listOfNotNull(url.takeIf(String::isNotBlank)?.let { BaseUrl(url = it, isActive = true) })
    }

    private fun expiredReservation(url: String) = PendingLemonadeAutoUnload(
        url, "fixture-model", LemonadeAutoUnloadMode.AFTER_5_MIN, System.currentTimeMillis() - 1000L, 10L,
    )

    private fun health(vararg models: String) = JSONObject().put("all_models_loaded", JSONArray().apply {
        models.forEach { put(JSONObject().put("model_name", it).put("last_use", 10L)) }
    })

    private fun writeReply(out: BufferedWriter) {
        out.write("data: {\"choices\":[{\"delta\":{\"content\":\"回答\"}}]}\n\n")
        out.write("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n")
        out.flush()
    }

    private suspend fun await(latch: CountDownLatch) {
        assertTrue("Timed out waiting for the HTTP or DataStore fixture", withContext(Dispatchers.IO) {
            latch.await(5, TimeUnit.SECONDS)
        })
    }

    private suspend fun awaitReservation(
        settings: SettingsPreferences,
        matches: (PendingLemonadeAutoUnload?) -> Boolean,
    ): PendingLemonadeAutoUnload? = withTimeout(5_000) {
        var pending = settings.getPendingLemonadeAutoUnloadOrNull()
        while (!matches(pending)) {
            delay(10)
            pending = settings.getPendingLemonadeAutoUnloadOrNull()
        }
        pending
    }
}
