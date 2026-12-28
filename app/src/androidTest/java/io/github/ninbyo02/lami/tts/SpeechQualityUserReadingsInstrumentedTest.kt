package io.github.ninbyo02.lami.tts

import android.app.job.JobScheduler
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Real offline jobs, using an isolated store and the installed voice read-only. */
class SpeechQualityUserReadingsInstrumentedTest {
    @Test fun manualJobsImportSavedReadingsReuseResultsAndForceARecheckWithoutErasingTheDictionary() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("userReadingAudit") == "true")
        val context = instrumentation.targetContext
        val directory = context.filesDir.resolve("diagnostics/speech-quality-test-user-import-${System.currentTimeMillis()}")
        check(directory.mkdirs())
        val store = SpeechQualityStore(directory)
        store.setCollectionEnabled(true)
        val fingerprint = checkNotNull(SpeechQualityFingerprint.load(context, directory))
        store.adoptFingerprint(fingerprint)
        store.update { it.supportedVoice = true }
        val firstScience = store.addUserReading("科学", "れきし")
        store.addUserReading("Nature Remo", "ねいちゃーりも")
        store.addUserReading("17日", "じゅうしちにち")
        val relative = directory.relativeTo(context.filesDir).path
        val report = JSONObject().put("directory", directory.path)
        var longestResumeWait = 0L
        val observedRuns = mutableSetOf<Long>()
        val foreground = QwenBenchmarkForeground.launch(context)
        instrumentation.sendStatus(0, Bundle().apply { putString("user_reading_directory", directory.path) })
        fun dictionary(state: SpeechQualityState) = state.rules.filter { it.active && it.origin == "user" }
            .associate { it.aliases.first() to it.profile.nativeText }
        suspend fun waitForRun(after: Long = 0): SpeechQualityState = withTimeout(600_000) {
            var pausedAt: Long? = null
            while (true) {
                val state = store.read()
                if (state.lastRun > after) observedRuns += state.lastRun
                val now = android.os.SystemClock.elapsedRealtime()
                val unfinished = state.lastRun > after && state.userChecks.any { it.pending }
                if (unfinished && state.runningUntil == 0L && pausedAt == null) pausedAt = now
                if (pausedAt != null && (state.runningUntil > 0L || !unfinished)) {
                    longestResumeWait = maxOf(longestResumeWait, now - pausedAt)
                    pausedAt = null
                }
                if (pausedAt != null) check(now - pausedAt < 90_000) { "手動検査の続きが90秒以上待機しています。" }
                if (state.lastRun > after && state.runningUntil == 0L && state.userChecks.size == 3 && state.userChecks.none { it.pending } &&
                    context.getSystemService(JobScheduler::class.java).getPendingJob(SpeechQualityJobs.MANUAL) == null)
                    return@withTimeout state
                delay(200)
            }
            @Suppress("UNREACHABLE_CODE") error("Unreachable")
        }
        try {
            val saved = dictionary(store.read())
            SpeechQualityJobs.manual(context, relative, importUserReadings = true)
            val first = waitForRun()
            assertEquals(saved, dictionary(first))
            assertEquals(3, first.userChecks.size)
            assertEquals(4, first.userChecks.single { it.word == "科学" }.cases.size)
            assertEquals(4, first.userChecks.single { it.word == "Nature Remo" }.cases.size)
            assertEquals(1, first.userChecks.single { it.word == "17日" }.cases.size)
            assertTrue(first.tasks.none { it.userRuleId != null })
            report.put("first", rows(first))

            SpeechQualityJobs.manual(context, relative, importUserReadings = true)
            val cached = waitForRun(first.lastRun)
            assertEquals(first.userChecks, cached.userChecks)
            assertEquals(saved, dictionary(cached))
            report.put("unchanged_results_reused", true)

            SpeechQualityJobs.manual(context, relative, forceUserReadings = true, importUserReadings = true)
            val forced = waitForRun(cached.lastRun)
            assertEquals(saved, dictionary(forced))
            for (check in forced.userChecks) assertTrue(check.word, check.checkedAt > first.userChecks.single { it.ruleId == check.ruleId }.checkedAt)
            report.put("forced", rows(forced)).put("dictionary_kept_during_reset", true)

            val untouched = forced.userChecks.filter { it.ruleId != firstScience }.associateBy { it.word }
            val revised = store.addUserReading("科学", "かがく")
            SpeechQualityJobs.manual(context, relative, importUserReadings = true)
            val updated = waitForRun(forced.lastRun)
            assertFalse(updated.userChecks.any { it.ruleId == firstScience })
            assertEquals("かがく", updated.userChecks.single { it.ruleId == revised }.reading)
            for ((word, check) in untouched) assertEquals(check, updated.userChecks.single { it.word == word })
            assertEquals("かがく", dictionary(updated)["科学"])
            assertFalse(store.shouldResumeUserAudit())
            assertTrue("予算で区切った検査の続きが新しいジョブで実行されます", observedRuns.size >= 6)
            report.put("changed", rows(updated)).put("only_changed_word_rechecked", true)
                .put("longest_resume_wait_ms", longestResumeWait).put("observed_job_runs", observedRuns.size).put("passed", true)
        } finally {
            context.getSystemService(JobScheduler::class.java).cancel(SpeechQualityJobs.MANUAL)
            directory.resolve("report.json").writeText(report.toString(2))
            instrumentation.sendStatus(0, Bundle().apply { putString("user_reading_report", report.toString()) })
            foreground.close()
        }
    }

    private fun rows(state: SpeechQualityState): JSONArray = JSONArray(state.userChecks.map { check ->
        JSONObject().put("word", check.word).put("reading", check.reading).put("conditions", check.cases.size)
            .put("status", check.status).put("detail", check.detail).put("checked_at", check.checkedAt)
    })
}
