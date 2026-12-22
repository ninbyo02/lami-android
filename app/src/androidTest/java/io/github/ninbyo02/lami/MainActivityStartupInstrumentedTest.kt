package io.github.ninbyo02.lami

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.db.AppDatabase
import io.github.ninbyo02.lami.db.entity.BaseUrl
import io.github.ninbyo02.lami.tts.NeuralTtsStartupDiagnostics
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertFalse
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
}
