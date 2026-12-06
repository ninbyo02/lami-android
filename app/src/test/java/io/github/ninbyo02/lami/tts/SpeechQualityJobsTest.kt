package io.github.ninbyo02.lami.tts

import android.app.job.JobInfo
import android.app.job.JobScheduler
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
        store.update { it.fingerprint = "f".repeat(64) }
        store.addUserReading("科学", "かがく"); store.requestUserAudit()
        assertThrows(IllegalStateException::class.java) {
            SpeechQualityJobs.enqueueManual(context, PersistableBundle()) { JobScheduler.RESULT_FAILURE }
        }
        assertTrue(store.shouldResumeUserAudit())
        assertEquals("かがく", store.read().rules.single().profile.nativeText)
    }

    @Test fun pausingForLiveSpeechReleasesOnlyTheOldLeaseAndRetainsCheckpoints() {
        val store = SpeechQualityStore.production(context)
        store.update { it.fingerprint = "f".repeat(64) }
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
}
