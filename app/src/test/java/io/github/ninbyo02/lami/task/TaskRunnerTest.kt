package io.github.ninbyo02.lami.task

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class TaskRunnerTest : TaskRoomFixture() {
    @Test fun `runner executes three steps in order and an approval policy can require review of a read`() = runBlocking {
        val fixture = tasks()
        fixture.rules = TaskPolicy(requireStatusApproval = true)
        val id = fixture.create(TaskPlan("three steps", listOf(
            TaskCapability.RUNTIME_STATUS, TaskCapability.CONFIRMED_NOOP, TaskCapability.RUNTIME_STATUS,
        )))
        val calls = mutableListOf<Int>()
        val foreground = visibleForeground()
        val runner = TaskRunner(fixture.repository, foreground, Dispatchers.Default, execute = { step ->
            calls += step.ordinal
            StepOutcome.Success("result ${step.ordinal}", step.operationKey)
        })
        runner.run(id, fixture.task(id).runVersion, foreground.ticket())
        assertTrue(calls.isEmpty())
        for (ordinal in 0..2) {
            val snapshot = fixture.awaitSnapshot(id) { it.task.state == TaskState.WAITING_APPROVAL }
            val current = requireNotNull(snapshot.currentStep)
            assertEquals(ordinal, current.step.ordinal)
            val approval = current.approvals.single { it.state == ApprovalState.PENDING }
            assertTrue(fixture.send(id, CommandKind.APPROVE, approval).accepted)
            runner.run(id, fixture.task(id).runVersion, foreground.ticket())
            assertEquals((0..ordinal).toList(), calls)
            assertEquals(ApprovalState.CONSUMED, fixture.dao.approval(approval.id)?.state)
        }
        assertEquals(TaskState.COMPLETED, fixture.task(id).state)
    }

    @Test fun `approval expires while claimed attempt waits on provider lock`() = runBlocking {
        val fixture = tasks()
        val id = fixture.create(writeOnly)
        val approval = fixture.requestApproval(id)
        assertTrue(fixture.send(id, CommandKind.APPROVE, approval).accepted)
        val foreground = visibleForeground()
        val lock = Mutex(locked = true)
        val calls = AtomicInteger()
        val runner = TaskRunner(fixture.repository, foreground, Dispatchers.Default, execute = {
            calls.incrementAndGet()
            StepOutcome.Success("should never enter")
        }, providerLock = lock)
        val job = launch(Dispatchers.Default) { runner.run(id, fixture.task(id).runVersion, foreground.ticket()) }
        val attemptId = try {
            val claimed = fixture.awaitSnapshot(id) { it.task.state == TaskState.RUNNING }
            clock.elapsed = approval.expiresAtElapsedMs
            requireNotNull(claimed.steps.single().step.activeAttemptId)
        } finally {
            lock.unlock()
        }
        withTimeout(15_000) { job.join() }
        assertEquals(0, calls.get())
        assertEquals(AttemptState.ABANDONED, fixture.dao.attempt(attemptId)?.state)
        assertNull(fixture.dao.attempt(attemptId)?.dispatchedAtEpochMs)
        assertEquals(ApprovalState.EXPIRED, fixture.dao.approval(approval.id)?.state)
        assertEquals(TaskState.WAITING_APPROVAL, fixture.task(id).state)
        assertNotEquals(approval.id, fixture.dao.openApproval(approval.stepId)?.id)
    }

    @Test fun `expiry at provider entry requires fresh approval even after approval consumption`() = runBlocking {
        val fixture = tasks()
        val id = fixture.create(writeOnly)
        val approval = fixture.requestApproval(id)
        assertTrue(fixture.send(id, CommandKind.APPROVE, approval).accepted)
        val attempt = delayProviderEntry(fixture, id) { clock.elapsed = approval.expiresAtElapsedMs }
        assertEquals(AttemptState.NOT_APPLIED, attempt.state)
        assertEquals("APPROVAL_EXPIRED", attempt.resultCode)
        assertEquals(ApprovalState.CONSUMED, fixture.dao.approval(approval.id)?.state)
        val fresh = requireNotNull(fixture.dao.openApproval(approval.stepId))
        assertEquals(TaskState.WAITING_APPROVAL, fixture.task(id).state)
        assertEquals(ApprovalState.PENDING, fresh.state)
        assertNotEquals(approval.id, fresh.id)
        assertEquals(approval.subjectHash, fresh.subjectHash)
    }

    @Test fun `expiry at delayed provider entry preserves pause without requesting approval`() = runBlocking {
        assertExpiryPreservesStop(
            CommandKind.PAUSE, TaskControl.PAUSE, TaskState.BLOCKED, StepState.READY, TaskBlock.USER_PAUSED,
        )
    }

    @Test fun `expiry at delayed provider entry preserves cancellation without requesting approval`() = runBlocking {
        assertExpiryPreservesStop(
            CommandKind.CANCEL, TaskControl.CANCEL, TaskState.CANCELLED, StepState.CANCELLED, null,
        )
    }

    @Test fun `policy changing after dispatch commit stops before entering provider`() = runBlocking {
        val fixture = tasks()
        val id = fixture.create(writeOnly)
        val approval = fixture.requestApproval(id)
        assertTrue(fixture.send(id, CommandKind.APPROVE, approval).accepted)
        val attempt = delayProviderEntry(fixture, id) { fixture.rules = TaskPolicy(revision = 2) }
        assertEquals(AttemptState.NOT_APPLIED, attempt.state)
        assertEquals("POLICY_CHANGED", attempt.resultCode)
        assertEquals(TaskBlock.POLICY_CHANGED, fixture.task(id).blockedReason)
        assertEquals(ApprovalState.CONSUMED, fixture.dao.approval(approval.id)?.state)
        assertNull(fixture.dao.openApproval(approval.stepId))
    }

    @Test fun `a new visible owner cannot start a provider call committed under an old visibility ticket`() = runBlocking {
        val fixture = tasks()
        val id = fixture.create(writeOnly)
        val approval = fixture.requestApproval(id)
        assertTrue(fixture.send(id, CommandKind.APPROVE, approval).accepted)
        val oldOwner = Any()
        val foreground = TaskForeground().also { it.started(oldOwner) }
        val attempt = delayProviderEntry(fixture, id, foreground) {
            foreground.stopped(oldOwner)
            foreground.started(Any())
        }
        assertEquals(AttemptState.NOT_APPLIED, attempt.state)
        assertEquals("FOREGROUND_LOST", attempt.resultCode)
        assertEquals(TaskBlock.FOREGROUND_REQUIRED, fixture.task(id).blockedReason)
        assertNull(fixture.dao.openApproval(approval.stepId))
    }

    @Test fun `queued approval cannot claim after hide show and an old kick cannot stop a newer resume`() = runBlocking {
        val fixture = tasks()
        val id = fixture.create(writeOnly)
        val approval = fixture.requestApproval(id)
        val owner = Any()
        val foreground = TaskForeground().also { it.started(owner) }
        val oldTicket = foreground.ticket()
        val command = fixture.command(id, CommandKind.APPROVE, approval)
        val accepted = fixture.repository.command(command)
        assertTrue(accepted.shouldRun)
        assertEquals(TaskState.QUEUED, fixture.task(id).state)
        foreground.stopped(owner)
        foreground.started(Any())
        val runner = TaskRunner(fixture.repository, foreground, Dispatchers.Default, execute = { error("unexpected entry") })
        runner.run(id, accepted.result.version, oldTicket)
        assertEquals(TaskBlock.FOREGROUND_REQUIRED, fixture.task(id).blockedReason)
        assertEquals(ApprovalState.STALE, fixture.dao.approval(approval.id)?.state)
        assertEquals(0, fixture.database.readCount("SELECT COUNT(*) FROM task_attempt"))
        assertEquals(TaskRepository.Receipt(accepted.result), fixture.repository.command(command))

        val resume = fixture.send(id, CommandKind.RESUME)
        assertTrue(resume.accepted)
        runner.run(id, accepted.result.version, oldTicket)
        assertEquals(TaskState.QUEUED, fixture.task(id).state)
        runner.run(id, resume.version, foreground.ticket())
        assertEquals(TaskState.WAITING_APPROVAL, fixture.task(id).state)
        assertEquals(0, fixture.database.readCount("SELECT COUNT(*) FROM task_attempt"))
    }

    @Test fun `cancellation inside claim commit captures ownership and abandons undispatched attempt`() = runBlocking {
        val fixture = tasks()
        val id = fixture.create()
        val foreground = visibleForeground()
        val calls = AtomicInteger()
        val runner = TaskRunner(fixture.repository, foreground, Dispatchers.Default, execute = {
            calls.incrementAndGet()
            StepOutcome.Success("should never enter")
        })
        val job = launch(Dispatchers.Default, start = CoroutineStart.LAZY) { runner.run(id, 1, foreground.ticket()) }
        clock.onNextEpochRead.set { job.cancel() }
        job.start()
        withTimeout(15_000) { job.join() }
        assertTrue(job.isCancelled)
        assertEquals(0, calls.get())
        assertEquals(1, fixture.database.readCount("SELECT COUNT(*) FROM task_attempt WHERE state = 'ABANDONED'"))
        assertEquals(StepState.READY, fixture.steps(id).single().state)
        assertEquals(TaskBlock.RECOVERY_REQUIRED, fixture.task(id).blockedReason)
        assertNull(fixture.steps(id).single().activeAttemptId)
    }

    @Test fun `cancellation during receipt commit preserves success`() = runBlocking {
        val fixture = tasks()
        val id = fixture.create()
        val foreground = visibleForeground()
        lateinit var cancelRunner: () -> Unit
        val runner = TaskRunner(fixture.repository, foreground, Dispatchers.Default, execute = {
            clock.onNextEpochRead.set(cancelRunner)
            StepOutcome.Success("result survived cancellation", "receipt")
        })
        val job = launch(Dispatchers.Default, start = CoroutineStart.LAZY) { runner.run(id, 1, foreground.ticket()) }
        cancelRunner = { job.cancel() }
        job.start()
        withTimeout(15_000) { job.join() }
        assertTrue(job.isCancelled)
        assertEquals(TaskState.COMPLETED, fixture.task(id).state)
        assertEquals("result survived cancellation", fixture.steps(id).single().outputText)
        assertEquals(1, fixture.database.readCount("SELECT COUNT(*) FROM task_attempt WHERE receiptId = 'receipt' AND state = 'SUCCEEDED'"))
    }

    @Test fun `cancel while claim is waiting on lock never dispatches any step`() = runBlocking {
        val fixture = tasks()
        val id = fixture.create(TaskPlan.demo)
        val foreground = visibleForeground()
        val lock = Mutex(locked = true)
        val calls = AtomicInteger()
        val runner = TaskRunner(fixture.repository, foreground, Dispatchers.Default, execute = {
            calls.incrementAndGet()
            StepOutcome.Success("unexpected")
        }, providerLock = lock)
        val job = launch(Dispatchers.Default) { runner.run(id, 1, foreground.ticket()) }
        try {
            fixture.awaitSnapshot(id) { it.task.state == TaskState.RUNNING }
            assertTrue(fixture.send(id, CommandKind.CANCEL).accepted)
        } finally {
            lock.unlock()
        }
        withTimeout(15_000) { job.join() }
        assertEquals(0, calls.get())
        assertEquals(TaskState.CANCELLED, fixture.task(id).state)
        assertEquals(listOf(StepState.CANCELLED, StepState.CANCELLED), fixture.steps(id).map { it.state })
        assertEquals(1, fixture.database.readCount("SELECT COUNT(*) FROM task_attempt WHERE state = 'ABANDONED'"))
    }

    @Test fun `stopping a dispatched step preserves known result and stops successors`() = runBlocking {
        for (kind in listOf(CommandKind.PAUSE, CommandKind.CANCEL)) {
            val fixture = tasks()
            val id = fixture.create(TaskPlan.demo)
            val foreground = visibleForeground()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val runner = TaskRunner(fixture.repository, foreground, Dispatchers.Default, execute = {
                entered.complete(Unit)
                release.await()
                StepOutcome.Success("checkpoint")
            })
            val job = launch(Dispatchers.Default) { runner.run(id, 1, foreground.ticket()) }
            try {
                withTimeout(15_000) { entered.await() }
                assertTrue(fixture.send(id, kind).accepted)
                assertEquals(TaskState.RUNNING, fixture.task(id).state)
            } finally {
                release.complete(Unit)
            }
            withTimeout(15_000) { job.join() }
            val cancelled = kind == CommandKind.CANCEL
            val steps = fixture.steps(id)
            assertEquals("checkpoint", steps.first().outputText)
            assertEquals(if (cancelled) StepState.CANCELLED else StepState.READY, steps[1].state)
            assertEquals(if (cancelled) TaskState.CANCELLED else TaskState.BLOCKED, fixture.task(id).state)
            assertEquals(1, fixture.database.readCount("SELECT COUNT(*) FROM task_attempt"))
        }
    }

    @Test fun `cancelling a provider coroutine after write entry keeps the result unknown`() = runBlocking {
        val fixture = tasks()
        val id = fixture.create(TaskPlan("write then read", listOf(TaskCapability.CONFIRMED_NOOP, TaskCapability.RUNTIME_STATUS)))
        val approval = fixture.requestApproval(id)
        assertTrue(fixture.send(id, CommandKind.APPROVE, approval).accepted)
        val foreground = visibleForeground()
        val entered = CompletableDeferred<Unit>()
        val runner = TaskRunner(fixture.repository, foreground, Dispatchers.Default, execute = {
            entered.complete(Unit)
            awaitCancellation()
        })
        val job = launch(Dispatchers.Default) { runner.run(id, fixture.task(id).runVersion, foreground.ticket()) }
        try {
            withTimeout(15_000) { entered.await() }
            assertTrue(fixture.send(id, CommandKind.CANCEL).accepted)
        } finally {
            withTimeout(15_000) { job.cancelAndJoin() }
        }
        assertEquals(TaskBlock.OUTCOME_UNKNOWN, fixture.task(id).blockedReason)
        assertEquals(listOf(StepState.UNKNOWN, StepState.CANCELLED), fixture.steps(id).map { it.state })
        assertEquals(CommandCode.NOT_ALLOWED, fixture.send(id, CommandKind.RETRY).code)
    }

    @Test fun `retry of proven non-application preserves operation key and uses another approval`() = runBlocking {
        val fixture = tasks()
        val id = fixture.create(writeOnly)
        val old = fixture.requestApproval(id)
        assertTrue(fixture.send(id, CommandKind.APPROVE, old).accepted)
        val operations = mutableListOf<String>()
        val foreground = visibleForeground()
        val runner = TaskRunner(fixture.repository, foreground, Dispatchers.Default, execute = { step ->
            operations += step.operationKey
            if (operations.size == 1) StepOutcome.NotApplied(StepError.PROVIDER_ERROR, retryable = true)
            else StepOutcome.Success("complete", step.operationKey)
        })
        runner.run(id, fixture.task(id).runVersion, foreground.ticket())
        assertEquals(TaskState.FAILED, fixture.task(id).state)
        assertTrue(fixture.send(id, CommandKind.RETRY).accepted)
        runner.run(id, fixture.task(id).runVersion, foreground.ticket())
        assertEquals(1, operations.size)
        val fresh = requireNotNull(fixture.dao.openApproval(old.stepId))
        assertNotEquals(old.id, fresh.id)
        assertTrue(fixture.send(id, CommandKind.APPROVE, fresh).accepted)
        runner.run(id, fixture.task(id).runVersion, foreground.ticket())
        assertEquals(2, operations.size)
        assertEquals(1, operations.distinct().size)
        assertEquals(TaskState.COMPLETED, fixture.task(id).state)
        assertEquals(2, fixture.dao.dispatchCount(old.stepId))
    }

    private suspend fun assertExpiryPreservesStop(
        command: CommandKind,
        expectedControl: TaskControl,
        expectedTaskState: TaskState,
        expectedStepState: StepState,
        expectedBlock: TaskBlock?,
    ) {
        val fixture = tasks()
        val id = fixture.create(writeOnly)
        val approval = fixture.requestApproval(id)
        assertTrue(fixture.send(id, CommandKind.APPROVE, approval).accepted)

        val attempt = delayProviderEntry(fixture, id) {
            assertTrue(fixture.send(id, command).accepted)
            val stopped = fixture.task(id)
            assertEquals(TaskState.RUNNING, stopped.state)
            assertEquals(expectedControl, stopped.control)
            clock.elapsed = approval.expiresAtElapsedMs
        }

        assertEquals(AttemptState.NOT_APPLIED, attempt.state)
        assertEquals("APPROVAL_EXPIRED", attempt.resultCode)
        val task = fixture.task(id)
        assertEquals(expectedControl, task.control)
        assertEquals(expectedTaskState, task.state)
        assertEquals(expectedBlock, task.blockedReason)
        assertEquals(expectedStepState, fixture.steps(id).single().state)
        assertEquals(ApprovalState.CONSUMED, fixture.dao.approval(approval.id)?.state)
        assertNull(fixture.dao.openApproval(approval.stepId))
        assertEquals(1, fixture.database.readCount("SELECT COUNT(*) FROM task_approval WHERE stepId = ?", approval.stepId))
    }

    private suspend fun delayProviderEntry(
        fixture: Tasks, id: String, foreground: TaskForeground = visibleForeground(), change: suspend () -> Unit,
    ): TaskAttempt = kotlinx.coroutines.coroutineScope {
        val dispatcher = FirstDispatchBarrier()
        val calls = AtomicInteger()
        val runner = TaskRunner(fixture.repository, foreground, dispatcher, execute = {
            calls.incrementAndGet()
            StepOutcome.Success("unexpected")
        })
        val job = launch(Dispatchers.Default) { runner.run(id, fixture.task(id).runVersion, foreground.ticket()) }
        val attemptId = try {
            withTimeout(15_000) { dispatcher.parked.await() }
            val activeId = requireNotNull(fixture.steps(id).single().activeAttemptId)
            assertEquals(AttemptState.DISPATCHED, fixture.dao.attempt(activeId)?.state)
            val consumed = fixture.awaitSnapshot(id) { it.task.state == TaskState.RUNNING }.steps.single().approvals.single()
            assertEquals(ApprovalState.CONSUMED, consumed.state)
            assertEquals(activeId, consumed.consumedByAttemptId)
            change()
            activeId
        } finally {
            dispatcher.release()
        }
        withTimeout(15_000) { job.join() }
        assertEquals(0, calls.get())
        requireNotNull(fixture.dao.attempt(attemptId))
    }

    private fun visibleForeground() = TaskForeground().also { it.started(Any()) }

    private class FirstDispatchBarrier : CoroutineDispatcher() {
        val parked = CompletableDeferred<Unit>()
        private val released = CompletableDeferred<Unit>()
        private val first = AtomicBoolean(true)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (first.getAndSet(false)) {
                // Completion also dispatches a block that arrives after release.
                released.invokeOnCompletion { Dispatchers.Default.dispatch(context, block) }
                parked.complete(Unit)
            } else {
                Dispatchers.Default.dispatch(context, block)
            }
        }

        fun release() {
            released.complete(Unit)
        }
    }
}
