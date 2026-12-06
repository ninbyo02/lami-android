package io.github.ninbyo02.lami.tts

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicit experimental model only; restores every process-local option in finally. */
class LamiQwenStudentInstrumentedTest {
    @Test
    fun runsExplicitStudentThroughProductionVoice() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e qwenStudent true", args.getString("qwenStudent") == "true")
        val mode = args.getString("qwenStudentMode") ?: "quality"
        require(mode == "quality" || mode == "npu")
        val selector = requireNotNull(args.getString("qwenStudentModel"))
        val manifest = requireNotNull(args.getString("qwenStudentManifestSha256"))
        val threads = args.getString("qwenStudentThreads") ?: "2"
        require(selector.matches(Regex("[a-z0-9][a-z0-9_-]{0,63}")))
        require(manifest.matches(Regex("[0-9a-f]{64}")))
        require(threads in setOf("1", "2", "4"))
        if (mode == "quality") {
            require(args.getString("voiceQuality") == "true")
            require(args.getString("voiceQualityVoice") == "realtime")
        } else {
            require(args.getString("qwenNpuConcurrent") == "true")
        }
        val props = mapOf(
            LamiQwenTailStudent.SELECTOR_PROPERTY to selector,
            LamiQwenTailStudent.MANIFEST_PROPERTY to manifest,
            LamiQwenTailStudent.THREADS_PROPERTY to threads,
        )
        val old = props.keys.associateWith(System::getProperty)
        val diagnosticRoot = InstrumentationRegistry.getInstrumentation().targetContext.filesDir
            .resolve(if (mode == "quality") "diagnostics/qwen-quality" else "diagnostics/qwen-realtime")
        val before = diagnosticRoot.listFiles()?.map { it.name }?.toSet().orEmpty()
        try {
            props.forEach { (key, value) -> System.setProperty(key, value) }
            if (mode == "quality") {
                LamiQwenVoiceQualityInstrumentedTest().capturesOriginalAndRealtimeVoiceReferences()
            } else {
                LamiQwenNpuConcurrentInstrumentedTest().runsActualNpuWithRealtimeSpeech()
            }
            val reports = diagnosticRoot.listFiles().orEmpty()
                .filter { it.isDirectory && it.name !in before }
                .map { it.resolve("report.json") }.filter { it.isFile }
            assertEquals("Expected exactly one production-path report", 1, reports.size)
            val report = JSONObject(reports.single().readText())
            assertTrue(report.getBoolean("passed"))
            val prepared = report.getJSONObject(if (mode == "quality") "prepared_backend" else "tts_warmed_diagnostics")
            val experiment = prepared.getJSONObject("experimental_tail")
            assertTrue(experiment.getBoolean("experimental"))
            assertEquals(manifest, experiment.getString("manifest_sha256"))
            assertEquals(threads.toInt(), experiment.getInt("threads"))
            val rows = report.getJSONArray(if (mode == "quality") "results" else "runs")
            assertTrue(rows.length() > 0)
            repeat(rows.length()) { index ->
                val row = rows.getJSONObject(index)
                val after = row.getJSONObject(if (mode == "quality") "backend_after" else "after")
                val student = after.getJSONObject("experimental_tail")
                val previous = row.getJSONObject(if (mode == "quality") "backend_before" else "before")
                    .getJSONObject("experimental_tail")
                val frames = student.getLong("calls") - previous.getLong("calls")
                assertTrue("The requested student must execute in every round", frames > 0)
                assertEquals(manifest, student.getString("manifest_sha256"))
                assertEquals(frames, student.getLong("completed_frames") - previous.getLong("completed_frames"))
                assertEquals(frames * (16 - student.getInt("keep_codebooks")),
                    student.getLong("steps") - previous.getLong("steps"))
                assertEquals("eos", after.getString("last_attempt_status"))
                assertEquals(16, after.getInt("codebooks"))
                assertEquals(0, after.getInt("full_decoder_fallbacks"))
            }
        } finally {
            old.forEach { (key, value) ->
                if (value == null) System.clearProperty(key) else System.setProperty(key, value)
            }
        }
    }
}
