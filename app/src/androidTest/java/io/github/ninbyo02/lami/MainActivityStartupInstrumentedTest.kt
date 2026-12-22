package io.github.ninbyo02.lami

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.Lifecycle
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.assistant.AssistantLauncher
import io.github.ninbyo02.lami.assistant.IntegratedAssistantRequests
import io.github.ninbyo02.lami.assistant.isAssistantInputUnlocked
import io.github.ninbyo02.lami.db.AppDatabase
import io.github.ninbyo02.lami.db.entity.BaseUrl
import io.github.ninbyo02.lami.navigation.Routes
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.tts.NeuralTtsStartupDiagnostics
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MainActivityStartupInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun slowDatabaseStillAllowsFirstDrawAndActivityRecreation() {
        val database = AppDatabase.getDatabase(context)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val transaction = CoroutineScope(Dispatchers.IO).async {
            database.withTransaction {
                entered.complete(Unit)
                // Bound the delay so even a regression in synchronous startup can finish the test.
                withTimeoutOrNull(30_000) { release.await() }
            }
        }
        try {
            runBlocking { withTimeout(10_000) { entered.await() } }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                awaitNode("startup-preparing")
                compose.onNodeWithTag("startup-preparing").assertIsDisplayed()
                assertFalse(transaction.isCompleted)

                scenario.recreate()
                awaitNode("startup-preparing")
                assertFalse(transaction.isCompleted)
                scenario.moveToState(Lifecycle.State.CREATED)
                release.complete(Unit)
                runBlocking { withTimeout(10_000) { transaction.await() } }
                scenario.moveToState(Lifecycle.State.RESUMED)
                awaitNode("chat-composer-input")
            }
        } finally {
            release.complete(Unit)
            runBlocking { withTimeout(10_000) { transaction.await() } }
        }
    }

    @Test
    fun launcherAndAssistantDuringStartupWithSavedSettingsSettleOnChat() {
        assertTrue("The assistant test requires an unlocked device", isAssistantInputUnlocked(context))
        val preferences = SettingsPreferences(context)
        val previousRoute = runBlocking { preferences.lastRoute.first() }
        runBlocking { preferences.saveLastRoute(Routes.SETTINGS) }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val transaction = CoroutineScope(Dispatchers.IO).async {
            AppDatabase.getDatabase(context).withTransaction {
                entered.complete(Unit)
                withTimeoutOrNull(60_000) { release.await() }
            }
        }
        var requestId = 0L
        try {
            runBlocking { withTimeout(10_000) { entered.await() } }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                awaitNode("startup-preparing")
                openFromLauncher(scenario)
                val before = IntegratedAssistantRequests.state.value.latestId
                scenario.onActivity { AssistantLauncher.launchAssist(it, autoSubmit = false) }
                val requested = runBlocking {
                    withTimeout(10_000) {
                        IntegratedAssistantRequests.state.first { it.latestId > before && it.pending != null }
                    }
                }
                requestId = requested.latestId
                assertFalse(checkNotNull(requested.pending).autoSubmit)
                assertFalse(transaction.isCompleted)
                openFromLauncher(scenario)
                assertFalse(transaction.isCompleted)

                // Observe the real hand-off on the main thread and cancel before voice capture can submit.
                val settled = CoroutineScope(Dispatchers.Main.immediate).async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(25_000) {
                        IntegratedAssistantRequests.state.first {
                            it.latestId != requestId || it.captureDestinationId != null || !it.isBusy
                        }.also { IntegratedAssistantRequests.cancel(requestId) }
                    }
                }
                try {
                    release.complete(Unit)
                    runBlocking { withTimeout(10_000) { transaction.await() } }
                    // Advance the Compose clock through the splash and navigation transitions.
                    awaitNode("chat-composer-input")
                    compose.waitUntil(25_000) { settled.isCompleted }
                    val destination = runBlocking { settled.await() }
                    assertEquals(requestId, destination.latestId)
                    assertNotNull("The assistant request ended before its destination was ready", destination.captureDestinationId)
                    compose.onNodeWithTag("chat-composer-input").assertIsDisplayed()
                } finally {
                    settled.cancel()
                }
            }
        } finally {
            if (requestId != 0L) IntegratedAssistantRequests.cancel(requestId)
            release.complete(Unit)
            runBlocking {
                try {
                    withTimeout(10_000) { transaction.await() }
                } finally {
                    if (previousRoute != null) preferences.saveLastRoute(previousRoute)
                    else clearSavedRoute()
                }
            }
        }
    }

    @Test
    fun failedLegacyImportDisplaysRetryAndPreservesTheEndpoint() {
        val database = AppDatabase.getDatabase(context)
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val address = "startup-$suffix.invalid"
        val url = "https://$address"
        val trigger = "startup_failure_$suffix"
        val endpointId = runBlocking { database.baseUrlDao().insert(BaseUrl(url = url)).toInt() }
        val sqlite = database.openHelper.writableDatabase
        try {
            sqlite.execSQL(
                "CREATE TRIGGER $trigger BEFORE INSERT ON server_host WHEN NEW.address = '$address' " +
                    "BEGIN SELECT RAISE(ABORT, 'startup test failure'); END",
            )
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                awaitNode("startup-failed")
                compose.onNodeWithTag("startup-failed").assertIsDisplayed()
                // The failed migration must leave the original endpoint available for retry.
                val original = runBlocking { database.baseUrlDao().getAll().single { it.id == endpointId } }
                assertTrue(original.url == url && original.hostId == null)

                sqlite.execSQL("DROP TRIGGER $trigger")
                compose.onNodeWithTag("startup-retry").performClick()
                awaitNode("chat-composer-input")
                val migrated = runBlocking { database.baseUrlDao().getAll().single { it.id == endpointId } }
                assertTrue(migrated.hostId != null)
                // Also verify navigation can be restored when the initialized Activity is recreated.
                scenario.recreate()
                awaitNode("chat-composer-input")
            }
        } finally {
            sqlite.execSQL("DROP TRIGGER IF EXISTS $trigger")
            runBlocking {
                database.baseUrlDao().deleteById(endpointId)
                database.serverProfileDao().hosts().filter { it.address == address }.forEach {
                    database.serverProfileDao().deleteHost(it.id)
                }
            }
        }
    }

    @Test
    fun probeReportWriteFailureDoesNotEscapeTheDiagnostic() {
        val directory = File(context.cacheDir, "startup-probe-${UUID.randomUUID()}")
        val report = directory.resolve("neural_tts_probe.txt")
        assertTrue(report.mkdirs())
        val failedReportContext = object : ContextWrapper(context) {
            override fun getFilesDir(): File = directory
        }
        try {
            runBlocking { withTimeout(10_000) { NeuralTtsStartupDiagnostics.runProbe(failedReportContext) } }
            assertTrue(report.isDirectory)
        } finally {
            report.delete()
            directory.delete()
        }
    }

    @Test
    fun debugProbeIntentWithUnwritableReportStillOpensChat() {
        val report = context.filesDir.resolve("neural_tts_probe.txt")
        assumeTrue("Preserve any existing diagnostic report", !report.exists())
        assertTrue(report.mkdir())
        try {
            val intent = Intent(context, MainActivity::class.java)
                .putExtra("lami_neural_tts_main_load_probe", true)
            ActivityScenario.launch<MainActivity>(intent).use { scenario ->
                scenario.onActivity { assertFalse(it.intent.hasExtra("lami_neural_tts_main_load_probe")) }
                awaitNode("chat-composer-input")
                assertTrue(report.isDirectory)
            }
        } finally {
            report.delete()
        }
    }

    private fun awaitNode(tag: String) {
        compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun openFromLauncher(scenario: ActivityScenario<MainActivity>) {
        scenario.onActivity { activity ->
            activity.startActivity(Intent(activity, MainActivity::class.java).apply {
                action = Intent.ACTION_MAIN
                addCategory(Intent.CATEGORY_LAUNCHER)
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            })
        }
        compose.waitUntil(5_000) {
            var received = false
            scenario.onActivity { activity ->
                received = activity.intent.action == Intent.ACTION_MAIN && activity.intent.hasCategory(Intent.CATEGORY_LAUNCHER)
            }
            received
        }
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun clearSavedRoute() {
        val getter = Class.forName("io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferencesKt")
            .getDeclaredMethod("getDataStore", Context::class.java)
        getter.isAccessible = true
        val store = getter.invoke(null, context) as DataStore<Preferences>
        store.edit { it.remove(stringPreferencesKey("last_route")) }
    }
}
