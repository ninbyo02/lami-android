package io.github.ninbyo02.lami.assistant

import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AssistantModelOverlapContractTest {
    @Test fun integratedCaptureWaitsForResumedChatAndPlaybackCleanup() {
        val main = File("src/main/java/io/github/ninbyo02/lami/MainActivity.kt").readText()
        assertTrue(main.contains("Lifecycle.State.RESUMED"))
        assertTrue(main.contains("IntegratedAssistantRequests.markDestinationReady(request.id, destination.id)"))
        assertTrue(main.contains("StartupBackendSplash("))
        assertTrue(main.contains("onFinished = { showStartupSplash = false }"))
        val capture = File("src/main/java/io/github/ninbyo02/lami/assistant/AssistantCaptureEffect.kt").readText()
        assertTrue(capture.contains("requests.captureDestinationId == destinationId"))
        assertTrue(capture.indexOf("if (!resumed) return@LaunchedEffect") < capture.indexOf("val owned = IntegratedAssistantRequests.claim"))
        assertTrue(capture.indexOf("latestPrepareCapture()") < capture.indexOf("val result = captureOnce("))
    }
    @Test fun modelFactoryHasNoInputRouteRecorderOrRecognitionAndReleasesItsProbeSession() {
        val source = File("src/main/java/io/github/ninbyo02/lami/asr/LamiAssistantRecognizer.kt").readText()
        val owner = source.substringAfter("private val models =").substringBefore("fun prepareModel()")
        assertTrue(owner.contains("loadOrInstall()"))
        assertTrue(owner.contains("engine.open(model).close()"))
        assertFalse(owner.contains("route.start()")); assertFalse(owner.contains("AudioRecord("))
        assertFalse(owner.contains("recordUtterance()"))
        assertTrue(source.indexOf("beforeCapture()") < source.indexOf("recognize(controller, bluetooth)"))
    }
    @Test fun activityStopCancelsCaptureAndTheAudioRouteIsAlwaysReleased() {
        val main = File("src/main/java/io/github/ninbyo02/lami/MainActivity.kt").readText()
        assertTrue(main.contains("IntegratedAssistantRequests.cancelLatest()"))
        assertTrue(main.contains("heldEngineLifecycleBridge.onTrimMemory"))
        val capture = File("src/main/java/io/github/ninbyo02/lami/assistant/AssistantCaptureEffect.kt").readText()
        assertTrue(capture.contains("onDispose"))
        assertTrue(capture.contains("IntegratedAssistantRequests::cancelIfInFlight"))
        assertTrue(capture.contains("route.close()"))
    }
    @Test fun readyModelCannotStartCaptureBeforeSplashCleanupAndCueComplete() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        var loaded = false; var captures = 0
        val owner = AssistantPreparedModelOwner(scope, { loaded = true; "model" }, { it }, { it }, { })
        val model = owner.prepare()
        val splash = CompletableDeferred<Unit>(); val cleanup = CompletableDeferred<Unit>(); val cue = CompletableDeferred<Unit>()
        val invocation = launch {
            splash.await(); cleanup.await()
            val lease = owner.acquire(model.await())
            try { cue.await(); captures++ } finally { lease.close() }
        }
        runCurrent(); assertTrue(loaded); assertEquals(0, captures)
        splash.complete(Unit); runCurrent(); assertEquals(0, captures)
        cleanup.complete(Unit); runCurrent(); assertEquals(0, captures)
        cue.complete(Unit); runCurrent(); invocation.join(); assertEquals(1, captures)
        owner.close(); runCurrent(); scope.cancel()
    }
    @Test fun finishedSplashCannotStartCaptureBeforeModelReadyOrAfterCancellation() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val load = CompletableDeferred<Unit>(); var captures = 0
        val owner = AssistantPreparedModelOwner(scope, { load.await(); "model" }, { it }, { it }, { })
        val model = owner.prepare()
        val old = launch { val lease = owner.acquire(model.await()); try { captures++ } finally { lease.close() } }
        runCurrent(); assertEquals(0, captures); old.cancelAndJoin()
        load.complete(Unit); runCurrent(); assertEquals(0, captures)
        owner.acquire(model.await()).close(); owner.close(); runCurrent(); scope.cancel()
    }
}
