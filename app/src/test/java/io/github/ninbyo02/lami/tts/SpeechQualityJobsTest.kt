package io.github.ninbyo02.lami.tts

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.os.PersistableBundle
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SpeechQualityJobsTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun periodicChecksRequireChargingButDoNotWaitForSystemIdle() {
        SpeechQualityJobs.schedule(context)
        val job = context.getSystemService(JobScheduler::class.java).getPendingJob(SpeechQualityJobs.PERIODIC)!!
        assertTrue(job.isRequireCharging)
        assertTrue(job.isRequireBatteryNotLow)
        assertTrue(job.isRequireStorageNotLow)
        assertTrue(job.isPeriodic)
        assertTrue(job.isPersisted)
        assertFalse(job.isRequireDeviceIdle)
        assertEquals(15 * 60_000L, job.intervalMillis)
    }

    @Test fun stoppingChecksStillCancelsJobsWhenTheStateCannotBeRead() {
        SpeechQualityJobs.schedule(context)
        val scheduler = context.getSystemService(JobScheduler::class.java)
        assertNotNull(scheduler.getPendingJob(SpeechQualityJobs.PERIODIC))
        val store = SpeechQualityStore.production(context)
        store.directory.mkdirs()
        val file = store.directory.resolve("state.json")
        file.writeText("{broken")

        SpeechQualityJobs.stop(context)

        assertNull(scheduler.getPendingJob(SpeechQualityJobs.PERIODIC))
        assertEquals("{broken", file.readText())
    }

    @Test fun retentionRemainsScheduledWhenCollectionAndAuditAreOff() {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val cleanup = scheduler.forNamespace(SpeechQualityJobs.RETENTION_NAMESPACE)
        SpeechQualityJobs.scheduleRetention(context, cleanup)
        SpeechQualityJobs.stop(context)
        val retention = cleanup.getPendingJob(SpeechQualityJobs.RETENTION)!!
        assertTrue(retention.isPeriodic)
        assertTrue(retention.isPersisted)
        assertFalse(retention.isRequireCharging)
        assertFalse(retention.isRequireDeviceIdle)
    }

    @Test fun anOldIdleConstrainedReservationIsReplacedOnUpgrade() {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        scheduler.schedule(JobInfo.Builder(SpeechQualityJobs.PERIODIC, ComponentName(context, SpeechQualityJobService::class.java))
            .setRequiresCharging(true).setRequiresDeviceIdle(true).setRequiresBatteryNotLow(true)
            .setRequiresStorageNotLow(true).setPeriodic(15 * 60_000L).setPersisted(true).build())
        SpeechQualityJobs.schedule(context)
        assertFalse(scheduler.getPendingJob(SpeechQualityJobs.PERIODIC)!!.isRequireDeviceIdle)
    }

    @Test fun explicitChecksUseAnExpeditedJobWithoutTimingOrIdleConstraints() {
        val jobs = mutableListOf<JobInfo>()
        val expedited = SpeechQualityJobs.enqueueManual(context, PersistableBundle().apply { putBoolean("manual", true) }) {
            jobs += it; JobScheduler.RESULT_SUCCESS
        }
        assertTrue(expedited)
        val job = jobs.single()
        assertTrue(job.isExpedited)
        assertEquals(JobInfo.PRIORITY_MAX, job.priority)
        assertEquals(0L, job.minLatencyMillis)
        assertFalse(job.isRequireCharging)
        assertFalse(job.isRequireDeviceIdle)
        assertTrue(job.extras.getBoolean("manual"))
    }

    @Test fun anExpeditedQuotaRejectionFallsBackToAPreservedOrdinaryRequest() {
        val jobs = mutableListOf<JobInfo>()
        val extras = PersistableBundle().apply { putBoolean("manual", true); putBoolean("importUserReadings", true) }
        assertFalse(SpeechQualityJobs.enqueueManual(context, extras) {
            jobs += it; if (it.isExpedited) JobScheduler.RESULT_FAILURE else JobScheduler.RESULT_SUCCESS
        })
        assertEquals(2, jobs.size)
        assertTrue(jobs.first().isExpedited)
        assertFalse(jobs.last().isExpedited)
        assertTrue(jobs.last().extras.getBoolean("importUserReadings"))
        assertEquals(jobs.first().id, jobs.last().id)
    }

    @Test fun completeSchedulingRejectionDoesNotEraseTheSavedReadingOrResumeRequest() {
        val store = SpeechQualityStore.production(context)
        store.setCollectionEnabled(true)
        store.adoptFingerprint("f".repeat(64))
        store.addUserReading("科学", "かがく"); store.requestUserAudit()
        assertThrows(IllegalStateException::class.java) {
            SpeechQualityJobs.enqueueManual(context, PersistableBundle()) { JobScheduler.RESULT_FAILURE }
        }
        assertTrue(store.shouldResumeUserAudit())
        assertEquals("かがく", store.read().rules.single().profile.nativeText)
    }

    @Test fun pausingForLiveSpeechReleasesOnlyTheOldLeaseAndRetainsCheckpoints() {
        val store = SpeechQualityStore.production(context)
        store.setCollectionEnabled(true)
        store.adoptFingerprint("f".repeat(64))
        store.addUserReading("科学", "かがく"); store.requestUserAudit()
        store.syncUserChecks(store.read().fingerprint, SpeechQualityUserReadings.plans(store.read()))
        val old = store.claim("old-native-worker")!!
        store.update { state -> state.userChecks[0] = state.userChecks[0].copy(progress = SpeechQualityUserProgress(rendered = 2)) }
        SpeechQualityJobs.stop(context, cancelUserAudit = false)
        assertTrue(store.shouldResumeUserAudit())
        assertEquals(2, store.read().userChecks.single().progress!!.rendered)
        assertEquals("pending", store.read().userChecks.single().status)
        val resumed = store.claim("resumed-native-worker")!!
        assertEquals(old.id, resumed.id)
        assertNotEquals(old.owner, resumed.owner)
        store.finishUserCheck(old, "deferred", "古い処理は書き戻せません。")
        assertTrue(store.read().userChecks.single().pending)
        assertEquals("かがく", store.read().rules.single().profile.nativeText)
    }

    @Test fun aFullRecheckCountsItsNewSamplesAsProgressEvenBeforeItOvertakesTheOldPass() {
        val check = SpeechQualityUserCheck("science", "signature", "科学", "かがく", emptyList(), status = "verified",
            progress = SpeechQualityUserProgress(rendered = 8))
        val state = SpeechQualityState(userAuditRequested = true, forceUserAudit = true, userAuditRequestId = "new-request",
            lastUserAuditRequest = "old-request", userChecks = mutableListOf(check))
        val before = SpeechQualityJobs.progressBaseline(state)
        state.userChecks[0] = check.copy(status = "pending", progress = SpeechQualityUserProgress(rendered = 3))
        assertTrue(state.userChecks.any { (it.progress?.rendered ?: 0) > (before[it.signature] ?: 0) })
        state.lastUserAuditRequest = state.userAuditRequestId; state.forceUserAudit = false
        assertEquals(3, SpeechQualityJobs.progressBaseline(state)[check.signature])
    }

    private fun queuedPlayback(now: Long): Pair<SpeechQualityStore, String> {
        val store = SpeechQualityStore(java.nio.file.Files.createTempDirectory("speech-playback-priority-").toFile())
        val fp = "f".repeat(64)
        store.setCollectionEnabled(true)
        store.adoptFingerprint(fp)
        store.addUserReading("天気", "てんき")
        store.syncUserChecks(fp, SpeechQualityUserReadings.plans(store.read()))
        store.enqueue(SpeechQualityTask(speechQualityHash("legacy"), fp, "天気", "天気。", 5, true,
            null, null, "legacy", now, captureId = "old-capture", evidenceFingerprint = "old"))
        val capture = "a".repeat(64); val context = "$capture:0"; val id = speechQualityHash(fp + context)
        store.enqueue(SpeechQualityTask(id, fp, "天気", "天気。", 5, true, null, null, context, now,
            captureId = capture, evidenceFingerprint = fp, sampleKind = "live_playback"), FloatArray(4_800) { .1f })
        return store to id
    }

    @Test fun freshPcmRunsBeforeSavedWordChecksAndLegacyWorkWithoutChangingItsProvenance() {
        val now = System.currentTimeMillis(); val (store, id) = queuedPlayback(now)
        val original = store.read().tasks.single { it.id == id }
        val check = SpeechQualityJobs.beginPlaybackCheck(store, now)!!
        assertEquals(1, check.count)
        val claimed = store.claim("recording-auditor", now + 1)!!
        assertEquals(id, claimed.id)
        assertEquals(original.evidenceFingerprint, claimed.evidenceFingerprint)
        assertEquals(original.sampleKind, claimed.sampleKind)
        assertEquals(original.pcm, claimed.pcm)
        SpeechQualityJobs.finishPlaybackCheck(store, check)
        assertEquals("recording-auditor", store.read().tasks.single { it.id == id }.owner)
        assertNotNull(store.claim("saved-reading-auditor", now + 2)!!.userRuleId)
        assertEquals(3, store.read().tasks.size)
    }

    @Test fun oldOrTestAudioDoesNotReserveAnActualPlaybackWindow() {
        val now = System.currentTimeMillis(); val (store, id) = queuedPlayback(now)
        store.update { state ->
            val at = state.tasks.indexOfFirst { it.id == id }
            state.tasks[at] = state.tasks[at].copy(sampleKind = "test_playback")
        }
        val before = store.read().tasks.toList()
        assertNull(SpeechQualityJobs.beginPlaybackCheck(store, now))
        assertEquals(before, store.read().tasks)
    }

    @Test fun releasingThePlaybackWindowCannotReleaseANewlyClaimedManualCheck() {
        val now = System.currentTimeMillis(); val (store, _) = queuedPlayback(now)
        val window = SpeechQualityJobs.beginPlaybackCheck(store, now)!!
        store.update(SpeechQualityJobs::pauseState)
        val manual = store.claim("new-worker", now + 1)!!
        assertNotNull(manual.userRuleId)
        SpeechQualityJobs.finishPlaybackCheck(store, window)
        assertEquals("new-worker", store.read().tasks.single { it.id == manual.id }.owner)
        assertEquals("", store.read().tasks.single { it.context == "legacy" }.owner)
    }

    @Test fun anActivePlaybackOwnerIsNeverPreemptedByPriorityScheduling() {
        val now = System.currentTimeMillis(); val (store, id) = queuedPlayback(now)
        store.update { state ->
            val at = state.tasks.indexOfFirst { it.id == id }
            state.tasks[at] = state.tasks[at].copy(owner = "active-worker", leaseUntil = now + 120_000)
        }
        val before = store.read().tasks.toList()
        assertNull(SpeechQualityJobs.beginPlaybackCheck(store, now))
        assertEquals(before, store.read().tasks)
    }
}
