package io.github.ninbyo02.lami.geniex

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GenieXNpuActivityTest {
    @Test
    fun cancellingOneOverlappingRequestKeepsTheOtherNpuRequestActive() = runBlocking {
        withTimeout(5_000) {
            val tracker = GenieXNpuActivityTracker()
            val enteredFirst = CompletableDeferred<Unit>()
            val enteredSecond = CompletableDeferred<Unit>()
            val releaseSecond = CompletableDeferred<Unit>()
            val first = launch {
                tracker.during(ComputeTarget.NPU) {
                    enteredFirst.complete(Unit)
                    awaitCancellation()
                }
            }
            enteredFirst.await()
            val second = launch {
                tracker.during(ComputeTarget.NPU) {
                    enteredSecond.complete(Unit)
                    releaseSecond.await()
                }
            }
            enteredSecond.await()
            first.cancelAndJoin()
            assertTrue(tracker.active)
            releaseSecond.complete(Unit)
            second.join()
            assertFalse(tracker.active)
        }
    }

    @Test
    fun failureReleasesTheNpuAndCpuOrGpuRequestsDoNotOccupyIt() = runBlocking {
        val tracker = GenieXNpuActivityTracker()
        for (target in listOf(ComputeTarget.CPU, ComputeTarget.GPU)) {
            assertEquals("answer", tracker.during(target) {
                assertFalse(tracker.active)
                "answer"
            })
        }
        val failure = runCatching {
            tracker.during(ComputeTarget.NPU) {
                assertTrue(tracker.active)
                error("request failed")
            }
        }.exceptionOrNull()
        assertEquals("request failed", failure?.message)
        assertFalse(tracker.active)
    }
}
