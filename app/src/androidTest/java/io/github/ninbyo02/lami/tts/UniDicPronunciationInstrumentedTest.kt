package io.github.ninbyo02.lami.tts

import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class UniDicPronunciationInstrumentedTest {
    @Test fun measuresOfflineDictionaryWithoutStartingSpeech() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("unidicBenchmark") == "true")
        val report = withContext(Dispatchers.Default) {
            val runtime = Runtime.getRuntime()
            val before = runtime.totalMemory() - runtime.freeMemory()
            val start = SystemClock.elapsedRealtime()
            val count = LamiUniDicPronunciation.prepare()
            val initialization = SystemClock.elapsedRealtime() - start
            val rows = JSONArray()
            val times = mutableListOf<Long>()
            for (text in listOf("雰囲気を確認しました。", "読みました。挨拶を伝えます。", "佐藤さんは20歳です。",
                "科学、よーやく、（めえる）。", "保存した設定を共有します。", "あ".repeat(29) + "雰囲気を確かめます。")) {
                val started = SystemClock.elapsedRealtimeNanos()
                val result = LamiUniDicPronunciation.analyze(text)
                val nanos = SystemClock.elapsedRealtimeNanos() - started
                times += nanos
                rows.put(JSONObject().put("source", text).put("spoken", result.text)
                    .put("milliseconds", nanos / 1_000_000.0).put("changed_words", result.changes.size))
            }
            // Test-only GC measures retained rather than decompression scratch memory.
            System.gc()
            val after = runtime.totalMemory() - runtime.freeMemory()
            assertEquals(327_819, count)
            assertTrue(LamiUniDicPronunciation.isPrepared)
            assertTrue("Dictionary initialization stalled: $initialization", initialization < 4_000)
            assertTrue("Dictionary exceeds the ordinary app heap", after < runtime.maxMemory() * 3 / 4)
            assertTrue("A short render exceeded50ms", times.max() < 50_000_000L)
            JSONObject().put("entries", count).put("initialization_ms", initialization)
                .put("heap_before", before).put("heap_retained_after_gc", after).put("heap_limit", runtime.maxMemory())
                .put("render_cases", rows).put("network_required", false).put("speech_started", false)
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("unidic_benchmark", report.toString()) })
    }
}
