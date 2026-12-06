package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import io.github.ninbyo02.lami.viewmodels.ToolProbeResult
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class ModelCheckHistoryStoreTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val subject = ModelCheckSubject.remote(RemoteProvider.LEMONADE,
        "http://lemonade:13305/api/v1/chat/completions", "Gemma", "projector-v1")

    @Test
    fun `reopening retains successes failures timestamps and reasons`() {
        val store = ModelCheckHistoryStore(context)
        assertTrue(store.record(subject, ModelCheckHistoryEntry(id = "pass", feature = ModelCheckFeature.TOOLS,
            outcome = ModelCheckOutcome.PASSED, checkedAtMs = 1_000, resultCode = "VERIFIED")))
        assertTrue(store.record(subject, ModelCheckHistoryEntry(id = "fail", feature = ModelCheckFeature.TOOLS,
            outcome = ModelCheckOutcome.FAILED, checkedAtMs = 2_000, detail = "通信エラー", resultCode = "ERROR")))

        val saved = ModelCheckHistoryStore(context).read(subject)
        assertEquals(listOf(ModelCheckOutcome.PASSED, ModelCheckOutcome.FAILED), saved.map { it.outcome })
        assertEquals(listOf(1_000L, 2_000L), saved.map { it.checkedAtMs })
        assertEquals("通信エラー", saved.last().detail)
        assertEquals("ERROR", saved.last().resultCode)
        assertEquals("projector-v1", saved.last().configurationKey)
        assertEquals(subject.environment, saved.last().environment)
    }

    @Test
    fun `models providers endpoints and local files have separate journals`() {
        val store = ModelCheckHistoryStore(context)
        store.record(subject, ModelCheckHistoryEntry(feature = ModelCheckFeature.IMAGE, outcome = ModelCheckOutcome.PASSED))
        val others = listOf(
            subject.copy(modelId = "Other model"),
            subject.copy(provider = RemoteProvider.OPENAI_COMPATIBLE),
            subject.copy(endpoint = "http://other:13305/api/v1/chat/completions"),
            ModelCheckSubject.local("/models/a.gguf", "Gemma", "CPU"),
            ModelCheckSubject.local("/models/b.gguf", "Gemma", "CPU"),
        )
        others.forEach { assertTrue(store.read(it).isEmpty()) }
        assertEquals(1, store.read(subject.copy(configurationKey = "new-projector")).size)
        assertEquals("projector-v1", store.read(subject).single().configurationKey)
    }

    @Test
    fun `reimporting a record cannot inflate the number of results`() {
        val store = ModelCheckHistoryStore(context)
        val entry = ModelCheckHistoryEntry(id = "import-1", feature = ModelCheckFeature.IMAGE,
            outcome = ModelCheckOutcome.PASSED, source = "検証ログから取り込み")
        assertTrue(store.record(subject, entry))
        assertTrue(ModelCheckHistoryStore(context).record(subject, entry))
        assertEquals(1, store.read(subject).size)
    }

    @Test
    fun `retention of frequent function tests preserves other features`() {
        val store = ModelCheckHistoryStore(context)
        store.record(subject, ModelCheckHistoryEntry(id = "video", feature = ModelCheckFeature.VIDEO,
            outcome = ModelCheckOutcome.PASSED, checkedAtMs = 1))
        repeat(ModelCheckHistoryStore.MAX_PER_FEATURE + 5) { index ->
            store.record(subject, ModelCheckHistoryEntry(id = "tool-$index", feature = ModelCheckFeature.TOOLS,
                outcome = ModelCheckOutcome.PASSED, checkedAtMs = index + 2L))
        }
        val saved = store.read(subject)
        assertEquals(1, saved.count { it.feature == ModelCheckFeature.VIDEO })
        val tools = saved.filter { it.feature == ModelCheckFeature.TOOLS }
        assertEquals(ModelCheckHistoryStore.MAX_PER_FEATURE, tools.size)
        assertEquals("tool-5", tools.first().id)
    }

    @Test
    fun `migrates dated video and audio results without expiring or rewriting them`() {
        val old = context.getSharedPreferences("remote_video_configuration_verification", Context.MODE_PRIVATE)
        val key = "lemonade\nhttp://lemonade:13305\nGemma\nprojector-v1"
        old.edit().putString(key, "1000\nsupported")
            .putString("$key\nlast_failure", "2000\nNETWORK:")
            .putString("$key:audio-v1:true", "3000\nsupported").commit()

        val store = ModelCheckHistoryStore(context)
        val records = store.read(subject)
        assertEquals(3, records.size)
        assertEquals(listOf(1_000L, 2_000L, 3_000L), records.map { it.checkedAtMs })
        assertEquals(ModelCheckOutcome.FAILED, records[1].outcome)
        assertTrue(records[1].detail.orEmpty().contains("通信"))
        assertEquals(ModelCheckFeature.VIDEO_AUDIO, records[2].feature)
        assertEquals(3, ModelCheckHistoryStore(context).read(subject).size)
        assertEquals("1000\nsupported", old.getString(key, null))
    }

    @Test
    fun `legacy function results retain an unknown execution date`() {
        val key = requireNotNull(ModelToolCheckConfiguration(listOf("lemonade", requireNotNull(subject.endpoint),
            subject.modelId, subject.configurationKey.orEmpty())).storageKey())
        context.getSharedPreferences("model_tool_checks", Context.MODE_PRIVATE).edit()
            .putString(key, ToolProbeResult.VERIFIED.name).commit()
        val entry = ModelCheckHistoryStore(context).read(subject).single()
        assertEquals(ModelCheckFeature.TOOLS, entry.feature)
        assertEquals(ModelCheckOutcome.PASSED, entry.outcome)
        assertNull(entry.checkedAtMs)
        assertEquals("旧バージョンの記録", entry.source)
    }

    @Test
    fun `local legacy verification is seeded once and cannot overwrite a newer failure`() {
        val local = ModelCheckSubject.local("/models/gemma.gguf", "Gemma", "CPU", "file-stamp")
        val store = ModelCheckHistoryStore(context)
        store.seedLegacy(local, ModelCheckFeature.VIDEO, ModelCheckOutcome.PASSED, "file-stamp")
        store.record(local, ModelCheckHistoryEntry(feature = ModelCheckFeature.VIDEO, outcome = ModelCheckOutcome.FAILED,
            checkedAtMs = 3_000, detail = "回答不一致"))
        store.seedLegacy(local, ModelCheckFeature.VIDEO, ModelCheckOutcome.PASSED, "file-stamp")
        val entries = store.read(local)
        assertEquals(2, entries.size)
        assertEquals(ModelCheckOutcome.FAILED, entries.last().outcome)
        assertNull(entries.first().checkedAtMs)
    }

    @Test
    fun `concurrent writers do not lose results`() {
        val executor = Executors.newFixedThreadPool(4)
        try {
            val jobs = (1..20).map { index -> executor.submit {
                ModelCheckHistoryStore(context).record(subject, ModelCheckHistoryEntry(id = "parallel-$index",
                    feature = ModelCheckFeature.TOOLS, outcome = ModelCheckOutcome.PASSED))
            } }
            jobs.forEach { it.get(5, TimeUnit.SECONDS) }
            assertEquals(20, ModelCheckHistoryStore(context).read(subject).size)
        } finally {
            executor.shutdownNow()
        }
    }
}
