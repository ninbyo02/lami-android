package io.github.ninbyo02.lami.ui.screens.home

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteControlChatModelLeaseTest {
    @Test fun normalCleanupSkipsMaintenanceWhileApplianceExecutionDrainsItWithoutAWaitCycle() = runTest {
        val releaseNormal = CompletableDeferred<Unit>()
        var cleanupAttempted = false
        var resourceCloses = 0
        var controlEntered = false
        val normal = launch {
            releaseNormal.await()
            cleanupAttempted = true
            assertFalse(RemoteControlChatModelLease.tryRunMaintenance { resourceCloses++ })
        }
        RemoteControlChatModelLease.trackNormal(normal)
        val control = async {
            RemoteControlChatModelLease.run { controlEntered = true; "completed" }
        }
        runCurrent()
        assertTrue(RemoteControlChatModelLease.busy.value)
        assertTrue(RemoteControlChatModelLease.normalDraining.value)
        assertFalse(controlEntered)
        releaseNormal.complete(Unit)
        withTimeout(1000) {
            normal.join()
            assertEquals("completed", control.await())
        }
        assertTrue(cleanupAttempted)
        assertTrue(controlEntered)
        assertEquals(0, resourceCloses)
        assertFalse(RemoteControlChatModelLease.busy.value)
        assertFalse(RemoteControlChatModelLease.normalDraining.value)
        assertTrue(RemoteControlChatModelLease.tryRunMaintenance { resourceCloses++ })
        assertEquals(1, resourceCloses)
    }

    @Test fun maintenanceWaitsForApplianceExecutionAndDoesNotRaiseTheBusyFlagItself() = runTest {
        val release = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val control = launch {
            RemoteControlChatModelLease.run {
                events.add("control-start")
                release.await()
                events.add("control-end")
            }
        }
        runCurrent()
        assertTrue(RemoteControlChatModelLease.busy.value)
        val maintenance = async {
            RemoteControlChatModelLease.runMaintenance {
                events.add("maintenance")
                assertFalse(RemoteControlChatModelLease.busy.value)
                "maintained"
            }
        }
        runCurrent()
        assertFalse(maintenance.isCompleted)
        assertEquals(listOf("control-start"), events)
        release.complete(Unit)
        control.join()
        assertEquals("maintained", maintenance.await())
        assertEquals(listOf("control-start", "control-end", "maintenance"), events)
        assertFalse(RemoteControlChatModelLease.busy.value)
    }

    @Test fun applianceExecutionWaitsForMaintenanceAndMaintenanceCancellationReleasesTheMutex() = runTest {
        var maintenanceEntered = false
        var controlEntered = false
        val maintenance = launch {
            RemoteControlChatModelLease.runMaintenance {
                maintenanceEntered = true
                assertFalse(RemoteControlChatModelLease.busy.value)
                awaitCancellation()
            }
        }
        runCurrent()
        assertTrue(maintenanceEntered)
        val control = async {
            RemoteControlChatModelLease.run {
                controlEntered = true
                assertTrue(RemoteControlChatModelLease.busy.value)
                "completed"
            }
        }
        runCurrent()
        assertFalse(controlEntered)
        assertFalse(RemoteControlChatModelLease.busy.value)
        maintenance.cancel()
        maintenance.join()
        assertEquals("completed", control.await())
        assertTrue(controlEntered)
        assertFalse(RemoteControlChatModelLease.busy.value)
        assertEquals("still-available", RemoteControlChatModelLease.runMaintenance { "still-available" })
    }

    @Test fun multipleCancelledNativeCleanupsRemainTrackedUntilEveryJobCompletes() = runTest {
        val registry = RemoteControlNormalDrainRegistry()
        val firstGate = CompletableDeferred<Unit>()
        val secondGate = CompletableDeferred<Unit>()
        val first = launch { try { awaitCancellation() } finally { withContext(NonCancellable) { firstGate.await() } } }
        val second = launch { try { awaitCancellation() } finally { withContext(NonCancellable) { secondGate.await() } } }
        runCurrent()
        registry.track(first); registry.track(second)
        first.cancel(); second.cancel(); runCurrent()
        assertTrue(registry.draining.value)
        assertFalse(first.isCompleted)
        firstGate.complete(Unit); first.join()
        assertTrue("後から中止した仕事で先のcleanup追跡を上書きしました。", registry.draining.value)
        secondGate.complete(Unit); second.join()
        assertFalse(registry.draining.value)
    }

    @Test fun awaitDrainAlsoWaitsForCleanupRegisteredWhileTheFirstSnapshotIsDraining() = runTest {
        val registry = RemoteControlNormalDrainRegistry()
        val firstGate = CompletableDeferred<Unit>()
        val secondGate = CompletableDeferred<Unit>()
        val first = launch { firstGate.await() }
        registry.track(first)
        val waiting = async { registry.awaitDrain() }
        runCurrent()
        val second = launch { secondGate.await() }
        registry.track(second)
        firstGate.complete(Unit); first.join(); runCurrent()
        assertFalse("追加cleanupの完了前に家電側の待機を解除しました。", waiting.isCompleted)
        secondGate.complete(Unit); waiting.await()
        assertFalse(registry.draining.value)
    }

    @Test fun completedAndDuplicateJobsDoNotLeakAHouseholdEntryBlock() = runTest {
        val registry = RemoteControlNormalDrainRegistry()
        val finished = launch { }
        finished.join(); registry.track(finished); registry.track(null)
        assertFalse(registry.draining.value)
        val gate = CompletableDeferred<Unit>()
        val current = launch { gate.await() }
        registry.track(current); registry.track(current)
        assertTrue(registry.draining.value)
        gate.complete(Unit); registry.awaitDrain()
        assertFalse(registry.draining.value)
    }

    @Test fun cancellingTheApplianceWaitDoesNotDiscardOutstandingNormalCleanup() = runTest {
        val registry = RemoteControlNormalDrainRegistry()
        val gate = CompletableDeferred<Unit>()
        val cleanup = launch { gate.await() }
        registry.track(cleanup)
        val waiting = launch { registry.awaitDrain() }
        runCurrent(); waiting.cancel(); waiting.join()
        assertTrue(registry.draining.value)
        assertFalse(cleanup.isCompleted)
        gate.complete(Unit); cleanup.join()
        assertFalse(registry.draining.value)
    }
}
