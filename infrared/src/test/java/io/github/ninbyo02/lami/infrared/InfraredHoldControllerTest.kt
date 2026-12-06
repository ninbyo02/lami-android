package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal
import java.util.concurrent.RejectedExecutionException
import org.junit.Assert.*
import org.junit.Test

class InfraredHoldControllerTest {
    private val signal = RemoSignal("us", 38, listOf(3450, 1700, 450, 450, 450))

    @Test
    fun nextFrameWaitsOneHundredMillisecondsAfterBlockingTransmissionCompletes() {
        val queue = ManualScheduler()
        val starts = mutableListOf<Long>()
        val controller = controller(queue, transmit = {
            starts += queue.now
            queue.elapseInsideTransmission(45)
        })
        assertTrue(controller.start(signal))
        assertEquals(emptyList<Long>(), starts)
        queue.runReady()
        assertEquals(listOf(0L), starts)
        assertEquals(45L, queue.now)
        queue.advanceBy(99)
        assertEquals(listOf(0L), starts)
        queue.advanceBy(1)
        assertEquals(listOf(0L, 145L), starts)
        controller.stop()
        queue.advanceBy(1000)
        assertEquals(listOf(0L, 145L), starts)
        controller.close()
    }

    @Test
    fun releaseBeforeFirstQueuedFrameCancelsWithoutAnyTransmission() {
        val queue = ManualScheduler()
        var sends = 0
        var stopped = 0
        val controller = controller(queue, transmit = { sends++ }, onStopped = { stopped++ })
        assertTrue(controller.start(signal))
        assertTrue(controller.isActive)
        assertTrue(controller.isBusy)
        controller.stop()
        controller.stop()
        queue.advanceBy(1000)
        assertEquals(0, sends)
        assertEquals(1, stopped)
        assertFalse(controller.isActive)
        assertFalse(controller.isBusy)
        controller.close()
    }

    @Test
    fun releaseCancelsWaitingRepeatAndReleasesBusyStateOnlyOnce() {
        val queue = ManualScheduler()
        var sends = 0
        var stopped = 0
        val controller = controller(queue, transmit = { sends++ }, onStopped = { stopped++ })
        assertTrue(controller.start(signal))
        assertFalse("A second button started another transmission while a hold was active.", controller.start(signal))
        queue.runReady()
        assertEquals(1, sends)
        controller.stop()
        assertFalse(controller.isBusy)
        queue.advanceBy(10_000)
        assertEquals(1, sends)
        assertEquals(1, stopped)
        controller.close()
    }

    @Test
    fun releaseDuringTransmissionRetainsBusyUntilItsOneInFlightFrameFinishes() {
        val queue = ManualScheduler()
        var sends = 0
        var stopped = 0
        lateinit var controller: InfraredHoldController
        controller = controller(queue, transmit = {
            sends++
            controller.stop()
            assertFalse(controller.isActive)
            assertTrue("The normal send path must remain blocked until this frame returns.", controller.isBusy)
            assertFalse(controller.start(signal))
            assertEquals(0, stopped)
        }, onStopped = { stopped++ })
        assertTrue(controller.start(signal))
        queue.runReady()
        assertFalse(controller.isBusy)
        assertEquals(1, stopped)
        queue.advanceBy(1000)
        assertEquals(1, sends)
        controller.close()
    }

    @Test
    fun aCanceledOldGenerationCannotTransmitAfterAnotherHoldStarts() {
        val queue = ManualScheduler(runCanceledTasks = true)
        val sent = mutableListOf<Int>()
        var stopped = 0
        val controller = controller(queue, transmit = { sent += it.freq }, onStopped = { stopped++ })
        assertTrue(controller.start(signal))
        controller.stop()
        assertTrue(controller.start(signal.copy(freq = 36)))
        queue.runReady()
        assertEquals(listOf(36), sent)
        assertEquals(1, stopped)
        controller.stop()
        queue.advanceBy(1000)
        assertEquals(listOf(36), sent)
        assertEquals(2, stopped)
        controller.close()
    }

    @Test
    fun transmissionFailureEndsHoldAndNeverAutomaticallyRetries() {
        val queue = ManualScheduler()
        val failure = IllegalStateException("fake emitter failure")
        val errors = mutableListOf<Throwable>()
        var attempts = 0
        var stopped = 0
        val controller = controller(queue, transmit = { attempts++; throw failure },
            onFailure = { errors += it }, onStopped = { stopped++ })
        assertTrue(controller.start(signal))
        queue.runReady()
        assertEquals(listOf(failure), errors)
        assertFalse(controller.isActive)
        assertFalse(controller.isBusy)
        queue.advanceBy(1000)
        assertEquals(1, attempts)
        assertEquals(1, stopped)
        controller.close()
    }

    @Test
    fun schedulerFailureStopsBothInitialAndRepeatedSchedulingWithoutRetry() {
        val initialQueue = ManualScheduler().apply { failNextSchedule = true }
        var initialErrors = 0
        var initialStopped = 0
        val initial = controller(initialQueue, transmit = { fail("A rejected job transmitted.") },
            onFailure = { initialErrors++ }, onStopped = { initialStopped++ })
        assertTrue(initial.start(signal))
        assertFalse(initial.isBusy)
        assertEquals(1, initialErrors)
        assertEquals(1, initialStopped)
        initial.close()

        val repeatedQueue = ManualScheduler()
        var sends = 0
        var repeatedErrors = 0
        var repeatedStopped = 0
        val repeated = controller(repeatedQueue, transmit = {
            sends++
            repeatedQueue.failNextSchedule = true
        }, onFailure = { repeatedErrors++ }, onStopped = { repeatedStopped++ })
        assertTrue(repeated.start(signal))
        repeatedQueue.runReady()
        repeatedQueue.advanceBy(1000)
        assertEquals(1, sends)
        assertEquals(1, repeatedErrors)
        assertEquals(1, repeatedStopped)
        assertFalse(repeated.isBusy)
        repeated.close()
    }

    @Test
    fun closeCancelsPendingWorkAndRefusesFurtherStarts() {
        val queue = ManualScheduler(runCanceledTasks = true)
        var sends = 0
        var stopped = 0
        val controller = controller(queue, transmit = { sends++ }, onStopped = { stopped++ })
        assertTrue(controller.start(signal))
        controller.close()
        controller.close()
        assertTrue(queue.closed)
        assertFalse(controller.start(signal))
        queue.advanceBy(1000)
        assertEquals(0, sends)
        assertEquals(1, stopped)
    }

    @Test
    fun closeDuringTransmissionAllowsOnlyThatFrameToDrain() {
        val queue = ManualScheduler()
        var sends = 0
        var stopped = 0
        lateinit var controller: InfraredHoldController
        controller = controller(queue, transmit = {
            sends++
            controller.close()
            assertFalse(controller.isActive)
            assertTrue(controller.isBusy)
            assertFalse(controller.start(signal))
        }, onStopped = { stopped++ })
        assertTrue(controller.start(signal))
        queue.runReady()
        queue.advanceBy(1000)
        assertEquals(1, sends)
        assertEquals(1, stopped)
        assertFalse(controller.isBusy)
    }

    @Test
    fun heldSignalIsADefensiveImmutableSnapshot() {
        val queue = ManualScheduler()
        val raw = mutableListOf(3450, 1700, 450, 450, 450)
        var transmitted: RemoSignal? = null
        val controller = controller(queue, transmit = { transmitted = it })
        assertTrue(controller.start(signal.copy(data = raw)))
        raw[0] = 100
        queue.runReady()
        assertEquals(listOf(3450, 1700, 450, 450, 450), transmitted!!.data)
        assertThrows(UnsupportedOperationException::class.java) {
            (transmitted!!.data as MutableList<Int>)[0] = 200
        }
        controller.stop()
        controller.close()
    }

    @Test
    fun sonyInitialPressTransitionsToSinglePeriodsWithoutAnAddedPause() {
        val queue = ManualScheduler()
        val initial = sonyTvSignal(SonyTvOperation.VOLUME_UP)
        val repeated = sonyTvRepeatSignal(SonyTvOperation.VOLUME_UP)
        val starts = mutableListOf<Long>()
        val durations = mutableListOf<Long>()
        val controller = controller(queue, transmit = {
            starts += queue.now
            val durationMillis = it.data.sumOf(Int::toLong) / 1_000
            durations += durationMillis
            queue.elapseInsideTransmission(durationMillis)
        })
        assertTrue(controller.start(initial, repeated, 0L))
        queue.runReady()
        assertEquals(listOf(0L), starts)
        queue.runReady()
        queue.runReady()
        assertEquals(listOf(0L, 135L, 180L), starts)
        assertEquals(listOf(135L, 45L, 45L), durations)
        controller.stop()
        queue.advanceBy(1_000)
        assertEquals(3, starts.size)
        controller.close()
    }

    @Test
    fun releaseDuringASonyRepeatDrainsOnlyThatSinglePeriod() {
        val queue = ManualScheduler()
        val initial = sonyTvSignal(SonyTvOperation.UP)
        val repeated = sonyTvRepeatSignal(SonyTvOperation.UP)
        val sent = mutableListOf<RemoSignal>()
        var stopped = 0
        lateinit var controller: InfraredHoldController
        controller = controller(queue, transmit = {
            sent += it
            queue.elapseInsideTransmission(it.data.sumOf(Int::toLong) / 1_000)
            if (it == repeated) {
                controller.stop()
                assertFalse(controller.isActive)
                assertTrue(controller.isBusy)
                assertFalse(controller.start(signal))
                assertEquals(0, stopped)
            }
        }, onStopped = { stopped++ })
        assertTrue(controller.start(initial, repeated, 0L))
        queue.runReady()
        queue.runReady()
        assertEquals(listOf(initial, repeated), sent)
        assertEquals(1, stopped)
        assertFalse(controller.isBusy)
        queue.advanceBy(1_000)
        assertEquals(2, sent.size)
        controller.close()
    }

    @Test
    fun initialAndRepeatPatternsHaveIndependentImmutableSnapshots() {
        val queue = ManualScheduler()
        val initialRaw = mutableListOf(2400, 600, 600, 41400)
        val repeatedRaw = mutableListOf(2400, 600, 1200, 40800)
        val initial = RemoSignal("us", 40, initialRaw)
        val repeated = RemoSignal("us", 40, repeatedRaw)
        val sent = mutableListOf<RemoSignal>()
        val controller = controller(queue, transmit = {
            sent += it
            queue.elapseInsideTransmission(45)
        })
        assertTrue(controller.start(initial, repeated, 0L))
        initialRaw[0] = 1
        repeatedRaw[0] = 2
        queue.runReady()
        queue.runReady()
        assertEquals(listOf(2400, 600, 600, 41400), sent[0].data)
        assertEquals(listOf(2400, 600, 1200, 40800), sent[1].data)
        sent.forEach { snapshot ->
            assertThrows(UnsupportedOperationException::class.java) {
                (snapshot.data as MutableList<Int>)[0] = 100
            }
        }
        controller.stop()
        controller.close()
    }

    @Test
    fun aSonyRepeatFailureStopsWithoutRetryAndDoesNotChangeTheNextSessionsPause() {
        val queue = ManualScheduler()
        val initial = sonyTvSignal(SonyTvOperation.CHANNEL_UP)
        val repeated = sonyTvRepeatSignal(SonyTvOperation.CHANNEL_UP)
        val failure = IllegalStateException("repeat failed")
        val errors = mutableListOf<Throwable>()
        val starts = mutableListOf<Long>()
        var stopped = 0
        val controller = controller(queue, transmit = {
            starts += queue.now
            if (it == repeated) throw failure
            queue.elapseInsideTransmission(it.data.sumOf(Int::toLong) / 1_000)
        }, onFailure = { errors += it }, onStopped = { stopped++ })
        assertTrue(controller.start(initial, repeated, 0L))
        queue.runReady()
        queue.runReady()
        assertEquals(listOf(failure), errors)
        assertEquals(1, stopped)
        assertFalse(controller.isBusy)
        queue.advanceBy(1_000)
        assertEquals(2, starts.size)

        // A per-start zero pause must not replace the controller's default lighting pause.
        assertTrue(controller.start(signal))
        queue.runReady()
        val nextExpected = queue.now + 100
        queue.advanceBy(99)
        assertEquals(3, starts.size)
        queue.advanceBy(1)
        assertEquals(nextExpected, starts.last())
        controller.stop()
        controller.close()
    }

    @Test
    fun negativeSessionPauseIsRejectedWithoutStartingAnyWork() {
        val queue = ManualScheduler()
        var sends = 0
        val controller = controller(queue, transmit = { sends++ })
        assertThrows(IllegalArgumentException::class.java) {
            controller.start(signal, signal, -1L)
        }
        assertFalse(controller.isBusy)
        queue.advanceBy(1_000)
        assertEquals(0, sends)
        controller.close()
    }

    private fun controller(
        scheduler: ManualScheduler,
        transmit: (RemoSignal) -> Unit,
        onFailure: (Throwable) -> Unit = { throw AssertionError(it) },
        onStopped: () -> Unit = {},
    ) = InfraredHoldController(transmit, onFailure, onStopped, scheduler, 100L)

    private class ManualScheduler(private val runCanceledTasks: Boolean = false) : InfraredHoldScheduler {
        var now = 0L
            private set
        var closed = false
            private set
        var failNextSchedule = false
        private val queued = mutableListOf<Job>()
        private var sequence = 0L

        override fun schedule(delayMillis: Long, task: () -> Unit): InfraredHoldTask {
            if (closed || failNextSchedule) {
                failNextSchedule = false
                throw RejectedExecutionException("fake queue rejected the task")
            }
            val job = Job(now + delayMillis, sequence++, task)
            queued += job
            return InfraredHoldTask { job.canceled = true }
        }

        fun runReady() = advanceBy(0)
        fun elapseInsideTransmission(millis: Long) { now += millis }
        fun advanceBy(millis: Long) {
            val target = now + millis
            while (true) {
                val next = queued.filter { it.due <= target }.minWithOrNull(compareBy<Job> { it.due }.thenBy { it.sequence }) ?: break
                queued.remove(next)
                now = maxOf(now, next.due)
                if (!next.canceled || runCanceledTasks) next.task()
            }
            now = maxOf(now, target)
        }

        override fun close() { closed = true }
        private data class Job(val due: Long, val sequence: Long, val task: () -> Unit, var canceled: Boolean = false)
    }
}
