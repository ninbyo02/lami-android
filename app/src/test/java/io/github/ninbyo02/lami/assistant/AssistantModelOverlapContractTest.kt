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
        val navigation = File("src/main/java/io/github/ninbyo02/lami/MainActivityNavigation.kt").readText()
        val collectRequests = main.indexOf("navigationRequests.collectRequests(navController)")
        assertTrue(main.indexOf("if (showStartupSplash) return@LaunchedEffect") in 0 until collectRequests)
        assertTrue(navigation.contains("state == Lifecycle.State.RESUMED -> true"))
        assertTrue(navigation.contains("if (settled == true) IntegratedAssistantRequests.markDestinationReady(request.id, destination.id)"))
        assertTrue(main.contains("StartupBackendSplash("))
        assertTrue(main.contains("onFinished = { showStartupSplash = false }"))
        val capture = File("src/main/java/io/github/ninbyo02/lami/assistant/AssistantCaptureEffect.kt").readText()
        assertTrue(capture.contains("val destinationId = (lifecycleOwner as? NavBackStackEntry)?.id ?: return"))
        assertTrue(capture.contains("requests.isCaptureDestination(destinationId)"))
        assertTrue(capture.indexOf("if (!resumed) return@LaunchedEffect") < capture.indexOf("val owned = IntegratedAssistantRequests.claim"))
        assertTrue(capture.indexOf("latestPrepareCapture()") in 0 until capture.indexOf("?: captureOnce("))
    }
    @Test fun activityStopCancelsCaptureAndTheAudioRouteIsAlwaysReleased() {
        val main = File("src/main/java/io/github/ninbyo02/lami/MainActivity.kt").readText()
        assertTrue(main.contains("IntegratedAssistantRequests.cancelLatest()"))
        assertTrue(main.contains("heldEngineLifecycleBridge.onTrimMemory"))
        val capture = File("src/main/java/io/github/ninbyo02/lami/assistant/AssistantCaptureEffect.kt").readText()
        assertTrue(capture.contains("onDispose"))
        assertTrue(capture.contains("requestId?.let { IntegratedAssistantRequests.cancelForDestination(it, destinationId) }"))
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
