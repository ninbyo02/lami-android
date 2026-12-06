package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ModelCheckHistoryPersistenceInstrumentedTest {
    /** Run write and read in separate instrumentation processes. */
    @Test
    fun savedResultsSurviveProcessRestart() {
        val phase = InstrumentationRegistry.getArguments().getString("historyPersistencePhase")
        assumeTrue(phase in listOf("write", "read"))
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("history_persistence_test_$name", mode)
        }
        val subject = ModelCheckSubject.remote(RemoteProvider.LEMONADE,
            "http://history.invalid:13305/api/v1/chat/completions", "persistence-fixture", "fixture-config")
        if (phase == "write") {
            app.deleteSharedPreferences("history_persistence_test_${ModelCheckHistoryStore.PREFERENCES}")
            val store = ModelCheckHistoryStore(context)
            ModelCheckFeature.entries.forEachIndexed { index, feature ->
                assertTrue(store.record(subject, ModelCheckHistoryEntry(id = "fixture-${feature.name}", feature = feature,
                    outcome = if (feature == ModelCheckFeature.VIDEO_AUDIO) ModelCheckOutcome.FAILED else ModelCheckOutcome.PASSED,
                    checkedAtMs = 1_800_000_000_000L + index, detail = "通信エラー".takeIf { feature == ModelCheckFeature.VIDEO_AUDIO })))
            }
        } else {
            val entries = ModelCheckHistoryStore(context).read(subject)
            assertEquals(4, entries.size)
            assertEquals(ModelCheckFeature.entries.toList(), entries.map { it.feature })
            assertEquals(listOf(ModelCheckOutcome.PASSED, ModelCheckOutcome.PASSED, ModelCheckOutcome.FAILED,
                ModelCheckOutcome.PASSED), entries.map { it.outcome })
            assertEquals(1_800_000_000_002L, entries[2].checkedAtMs)
            assertEquals("通信エラー", entries[2].detail)
            assertTrue(entries.all { it.configurationKey == "fixture-config" })
            app.deleteSharedPreferences("history_persistence_test_${ModelCheckHistoryStore.PREFERENCES}")
        }
    }

    /** Explicitly imports evidence from an earlier diagnostic run, without running a model. */
    @Test
    fun importPreviousDiagnosticResults() {
        val filename = InstrumentationRegistry.getArguments().getString("historyImportFile")
        assumeTrue(filename != null)
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val source = context.filesDir.resolve(requireNotNull(filename))
        require(source.canonicalFile.parentFile == context.filesDir.canonicalFile)
        val rows = JSONArray(source.readText())
        val store = ModelCheckHistoryStore(context)
        for (index in 0 until rows.length()) {
            val row = rows.getJSONObject(index)
            val target = row.getJSONObject("subject")
            val provider = requireNotNull(RemoteProvider.entries.firstOrNull { it.storageValue == target.getString("provider") })
            val subject = ModelCheckSubject.remote(provider, target.getString("endpoint"), target.getString("model"),
                target.opt("configurationKey") as? String)
            val entry = row.getJSONObject("entry")
            assertTrue(store.record(subject, ModelCheckHistoryEntry(id = entry.getString("id"),
                feature = ModelCheckFeature.valueOf(entry.getString("feature")),
                outcome = ModelCheckOutcome.valueOf(entry.getString("outcome")),
                checkedAtMs = (entry.opt("checkedAtMs") as? Number)?.toLong(), detail = entry.opt("detail") as? String,
                resultCode = entry.opt("resultCode") as? String, source = entry.getString("source"))))
        }
        assertTrue(rows.length() > 0)
    }
}
