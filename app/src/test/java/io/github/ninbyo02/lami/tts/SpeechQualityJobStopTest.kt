package io.github.ninbyo02.lami.tts

import android.app.job.JobParameters
import android.os.PersistableBundle
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SpeechQualityJobStopTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun stoppingReturnsForRetryWhileAnotherProcessHoldsTheStoreLock() {
        val store = SpeechQualityStore.production(context)
        val abandoned = checkpointedClaim(store)
        val params = manualParameters(JobParameters.STOP_REASON_TIMEOUT)
        val controller = Robolectric.buildService(SpeechQualityJobService::class.java).create()
        val service = controller.get()
        try {
            val lockReady = store.directory.resolve("test-lock-ready")
            val helper = SpeechQualityTestFileLock::class.java
            val helperClass = checkNotNull(helper.getResource("${helper.simpleName}.class")).toURI()
            val classes = File(helperClass.resolve("../".repeat(helper.packageName.split('.').size)))
            val lockOwner = ProcessBuilder(
                File(System.getProperty("java.home"), "bin/java").path,
                "-cp", classes.path, helper.name,
                store.directory.resolve("state.lock").path, lockReady.path,
            ).start()
            try {
                await("child process to hold state.lock") { lockReady.isFile }
                assertTrue(service.onStartJob(params))
                await("audit worker to reach the locked store") {
                    Thread.getAllStackTraces().any { (thread, stack) ->
                        thread.name.startsWith("SpeechQualityAudit") && stack.any {
                            it.className == SpeechQualityStore::class.java.name && it.methodName == "locked"
                        }
                    }
                }

                val started = System.nanoTime()
                assertTrue(service.onStopJob(params))
                assertTrue("onStopJob must respond within two seconds", System.nanoTime() - started < TimeUnit.SECONDS.toNanos(2))
                assertTrue("The child must still hold state.lock", lockOwner.isAlive)
                assertFalse(service.onStopJob(params))
            } finally {
                runCatching { lockOwner.outputStream.use { it.write(0) } }
                if (!lockOwner.waitFor(5, TimeUnit.SECONDS)) lockOwner.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
            }
        } finally {
            controller.destroy()
        }

        val resumed = Robolectric.buildService(SpeechQualityJobService::class.java).create()
        try {
            assertTrue(resumed.get().onStartJob(params))
            await("the restarted service to clear the abandoned claim") {
                store.read().tasks.any { it.id == abandoned.id && it.owner.isEmpty() }
            }
            val saved = store.read()
            assertEquals(0L, saved.runningUntil)
            assertEquals(2, saved.userChecks.single().progress!!.rendered)
            assertEquals("pending", saved.userChecks.single().status)
            assertEquals("request-before-stop", saved.userAuditRequestId)
            val newClaim = checkNotNull(store.claim("resumed-worker"))
            assertEquals(abandoned.id, newClaim.id)
            assertNotEquals(abandoned.owner, newClaim.owner)
            store.finishUserCheck(abandoned, "deferred", "stale result")
            assertEquals("resumed-worker", store.read().tasks.single { it.id == newClaim.id }.owner)
        } finally {
            resumed.destroy()
        }
    }

    @Test fun explicitCancellationDoesNotRequestRetry() {
        val controller = Robolectric.buildService(SpeechQualityJobService::class.java).create()
        try {
            val service = controller.get()
            val params = manualParameters(JobParameters.STOP_REASON_CANCELLED_BY_APP)
            assertTrue(service.onStartJob(params))
            assertFalse(service.onStopJob(params))
        } finally {
            controller.destroy()
        }
    }

    private fun checkpointedClaim(store: SpeechQualityStore): SpeechQualityTask {
        val fingerprint = "f".repeat(64)
        store.setCollectionEnabled(true)
        store.adoptFingerprint(fingerprint)
        store.addUserReading("科学", "かがく")
        store.requestUserAudit(requestId = "request-before-stop")
        store.syncUserChecks(fingerprint, SpeechQualityUserReadings.plans(store.read()))
        val claim = checkNotNull(store.claim("interrupted-worker"))
        store.update { state ->
            state.runningUntil = System.currentTimeMillis() + 180_000
            state.userChecks[0] = state.userChecks[0].copy(progress = SpeechQualityUserProgress(rendered = 2))
        }
        return claim
    }

    private fun manualParameters(stopReason: Int): JobParameters =
        ReflectionHelpers.newInstance(JobParameters::class.java).apply {
            ReflectionHelpers.setField(this, "jobId", SpeechQualityJobs.MANUAL)
            ReflectionHelpers.setField(this, "mStopReason", stopReason)
            ReflectionHelpers.setField(this, "extras", PersistableBundle().apply {
                putBoolean("manual", true)
                putBoolean("importUserReadings", true)
                putString("runToken", "manual-test-run")
            })
        }

    private fun await(description: String, ready: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!ready()) {
            check(System.nanoTime() < deadline) { "Timed out waiting for $description" }
            Thread.sleep(10)
        }
    }
}
