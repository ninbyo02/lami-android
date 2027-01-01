package io.github.ninbyo02.lami.tts

import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.os.Looper
import android.os.PersistableBundle
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowService
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [SpeechQualityJobServiceTest.JobServiceShadow::class])
class SpeechQualityJobServiceTest {
    private lateinit var controller: ServiceController<SpeechQualityJobService>
    private val service get() = controller.get()
    private val completed get() = Shadow.extract<JobServiceShadow>(service).completed
    private val store get() = SpeechQualityStore.production(service)

    @Before fun createService() {
        controller = Robolectric.buildService(SpeechQualityJobService::class.java).create()
    }

    @After fun destroyService() {
        controller.destroy()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun failedCleanupReadPreservesStateAndAllowsTheNextJob() {
        val first = job("read failure")
        val stateFile = store.directory.resolve("state.json")
        assertTrue(service.startAudit(first, runPass = { store, _, _ ->
            store.update { it.runningUntil = 100 }
            stateFile.writeText("{broken")
            false
        }))

        awaitFinished(first, retry = true)
        assertEquals("{broken", stateFile.readText())
        assertTrue(stateFile.delete())
        runNextJob()
    }

    @Test fun failedCleanupWritePreservesStateAndAllowsTheNextJob() {
        val first = job("write failure")
        val temporaryPath = store.directory.resolve("state.json.new")
        assertTrue(service.startAudit(first, runPass = { store, _, _ ->
            store.update { it.runningUntil = 100 }
            check(temporaryPath.mkdir())
            false
        }))

        awaitFinished(first, retry = true)
        assertEquals(100L, store.readRequired().runningUntil)
        assertTrue(temporaryPath.delete())
        runNextJob()
    }

    @Test fun cancellationStillClearsRunningStateAndFinishesTheJob() {
        val first = job("cancellation")
        assertTrue(service.startAudit(first, runPass = { store, _, _ ->
            store.update { it.runningUntil = 100 }
            val context = currentCoroutineContext()
            context.cancel()
            context.ensureActive()
            false
        }))

        awaitFinished(first, retry = false)
        assertEquals(0L, store.readRequired().runningUntil)
        assertEquals("", store.readRequired().lastError)
        runNextJob()
    }

    @Test fun aStoppedAuditCannotClearTheReplacementJobsRunningState() {
        val first = job("stop")
        val replacement = job("replacement")
        val firstStarted = CountDownLatch(1)
        val replacementStarted = CountDownLatch(1)
        val oldFinishing = CountDownLatch(1)
        val finishOld = CompletableDeferred<Unit>()
        val finishReplacement = CompletableDeferred<Unit>()
        val replacementRunningUntil = AtomicLong()
        try {
            assertTrue(service.startAudit(first, runPass = { store, _, _ ->
                store.update { it.runningUntil = 100 }
                firstStarted.countDown()
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        finishOld.await()
                        oldFinishing.countDown()
                    }
                }
            }))
            assertTrue(firstStarted.await(10, TimeUnit.SECONDS))
            assertTrue(service.onStopJob(first))
            assertEquals(100L, store.readRequired().runningUntil)

            assertTrue(service.startAudit(replacement, runPass = { store, _, _ ->
                assertEquals(0L, SpeechQualityJobs.recoverInterruptedAudit(store).runningUntil)
                store.update { it.runningUntil = 200 }
                replacementStarted.countDown()
                finishReplacement.await()
                replacementRunningUntil.set(store.readRequired().runningUntil)
                false
            }))
            assertTrue(replacementStarted.await(10, TimeUnit.SECONDS))
            finishOld.complete(Unit)
            assertTrue(oldFinishing.await(10, TimeUnit.SECONDS))
            finishReplacement.complete(Unit)

            awaitFinished(replacement, retry = false)
            assertEquals(200L, replacementRunningUntil.get())
            assertFalse(completed.any { it.first == first })
            runNextJob()
        } finally {
            finishOld.complete(Unit)
            finishReplacement.complete(Unit)
        }
    }

    @Test fun rejectedContinuationRetainsPendingWorkAndAllowsTheNextJob() {
        val first = job("continuation")
        val continued = CountDownLatch(1)
        var attempts = 0
        assertTrue(service.startAudit(first, runPass = { store, _, _ ->
            store.setCollectionEnabled(true)
            store.requestUserAudit()
            store.update { it.runningUntil = 100 }
            true
        }, continueManual = { _, _ ->
            try {
                SpeechQualityJobs.enqueueManual(service, first.extras) {
                    attempts++
                    JobScheduler.RESULT_FAILURE
                }
            } finally {
                continued.countDown()
            }
        }))

        awaitFinished(first, retry = false)
        assertTrue(continued.await(10, TimeUnit.SECONDS))
        assertEquals(2, attempts)
        assertTrue(store.shouldResumeUserAudit())
        assertEquals(0L, store.readRequired().runningUntil)
        val next = job("resume")
        assertTrue(service.startAudit(next, runPass = { _, _, _ -> false }))
        awaitFinished(next, retry = true)
    }

    private fun runNextJob() {
        val next = job("next")
        assertTrue(service.onStartJob(next))
        awaitFinished(next, retry = false)
        assertEquals(0L, store.readRequired().runningUntil)
    }

    private fun awaitFinished(parameters: JobParameters, retry: Boolean) {
        val main = shadowOf(Looper.getMainLooper())
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (completed.none { it.first == parameters } && System.nanoTime() < deadline) {
            main.idle()
            Thread.sleep(5)
        }
        assertEquals(listOf(parameters to retry), completed.filter { it.first == parameters })
    }

    private fun job(token: String): JobParameters = Shadow.newInstanceOf(JobParameters::class.java).apply {
        ReflectionHelpers.setField(this, "jobId", SpeechQualityJobs.MANUAL)
        ReflectionHelpers.setField(this, "extras", PersistableBundle().apply {
            putBoolean("manual", true)
            putBoolean("importUserReadings", true)
            putString("runToken", token)
        })
    }

    @Implements(JobService::class)
    class JobServiceShadow : ShadowService() {
        val completed = mutableListOf<Pair<JobParameters, Boolean>>()

        @Implementation
        fun jobFinished(parameters: JobParameters, retry: Boolean) {
            completed += parameters to retry
        }
    }
}
