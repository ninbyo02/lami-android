package io.github.ninbyo02.lami.task

import android.content.ContextWrapper
import androidx.room.withTransaction
import io.github.ninbyo02.lami.db.entity.Chat
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowApplication

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class TaskRuntimeTest : TaskRoomFixture() {
    @Test fun `cancelling the UI wait still commits creation and approval and schedules them`() = runBlocking {
        val fixture = tasks()
        val reads = AtomicInteger()
        withRuntime(fixture, execute = { step ->
            reads.incrementAndGet()
            StepOutcome.Success("saved ${step.ordinal}")
        }) { runtime ->
            runtime.onVisible(Any())
            cancelUiWaitWhileDatabaseIsBusy(fixture) { runtime.submit("lost-ui-await", null, TaskPlan.demo) }
            val task = awaitTasks(runtime) { list -> list.any { it.task.state == TaskState.WAITING_APPROVAL } }
                .single()
            assertEquals("lost-ui-await", task.task.originKey)
            assertEquals(1, reads.get())
            val pending = requireNotNull(task.currentStep).approvals.single { it.state == ApprovalState.PENDING }
            val approve = fixture.command(task.task.id, CommandKind.APPROVE, pending)
            cancelUiWaitWhileDatabaseIsBusy(fixture) { runtime.dispatch(approve) }
            fixture.awaitSnapshot(task.task.id) { it.task.state == TaskState.COMPLETED }
            assertEquals(2, reads.get())
            assertEquals("ACCEPTED", fixture.dao.commandEvent(approve.id)?.commandResult)
            assertEquals(ApprovalState.CONSUMED, fixture.dao.approval(pending.id)?.state)
            assertTrue(runtime.dispatch(approve).accepted)
            assertEquals(2, reads.get())
        }
    }

    @Test fun `old approved kick stops on hide show and command replay cannot refresh the ticket`() = runBlocking {
        val fixture = tasks()
        val entries = AtomicInteger()
        val lock = Mutex(locked = true)
        withRuntime(fixture, lock, execute = {
            entries.incrementAndGet()
            StepOutcome.Success("mock result")
        }) { runtime ->
            val firstOwner = Any()
            val secondOwner = Any()
            runtime.onVisible(firstOwner)
            val id = runtime.submit(newTaskId(), null, writeOnly)
            val waiting = fixture.awaitSnapshot(id) { it.task.state == TaskState.WAITING_APPROVAL }
            val approval = waiting.steps.single().approvals.single()
            val command = fixture.command(id, CommandKind.APPROVE, approval)
            try {
                val accepted = runtime.dispatch(command)
                assertTrue(accepted.accepted)
                fixture.awaitSnapshot(id) { it.task.state == TaskState.RUNNING }
                runtime.onHidden(firstOwner)
                runtime.onVisible(secondOwner)
                assertEquals(accepted, runtime.dispatch(command))
            } finally {
                lock.unlock()
            }
            fixture.awaitSnapshot(id) { it.task.blockedReason == TaskBlock.FOREGROUND_REQUIRED }
            assertEquals(0, entries.get())
            assertEquals(ApprovalState.STALE, fixture.dao.approval(approval.id)?.state)
            assertEquals(1, fixture.database.readCount("SELECT COUNT(*) FROM task_attempt WHERE state = 'ABANDONED'"))

            assertTrue(runtime.dispatch(fixture.command(id, CommandKind.RESUME)).accepted)
            val refreshed = fixture.awaitSnapshot(id) { it.task.state == TaskState.WAITING_APPROVAL }
            val fresh = refreshed.steps.single().approvals.single { it.state == ApprovalState.PENDING }
            runtime.onHidden(secondOwner)
            runtime.onVisible(Any())
            // A new explicit approval during a new visible session is a fresh user action.
            assertTrue(runtime.dispatch(fixture.command(id, CommandKind.APPROVE, fresh)).accepted)
            fixture.awaitSnapshot(id) { it.task.state == TaskState.COMPLETED }
            assertEquals(1, entries.get())
        }
    }

    @Test fun `in-flight checkpoint drains across hide show but successor waits for explicit resume`() = runBlocking {
        val fixture = tasks()
        val calls = AtomicInteger()
        val firstEntered = CompletableDeferred<Unit>()
        val finishFirst = CompletableDeferred<Unit>()
        withRuntime(fixture, execute = { step ->
            calls.incrementAndGet()
            if (step.ordinal == 0) {
                firstEntered.complete(Unit)
                finishFirst.await()
            }
            StepOutcome.Success("result ${step.ordinal}")
        }) { runtime ->
            val first = Any()
            val next = Any()
            runtime.onVisible(first)
            val plan = TaskPlan("two reads", List(2) { TaskCapability.RUNTIME_STATUS })
            val id = runtime.submit(newTaskId(), null, plan)
            try {
                withTimeout(15_000) { firstEntered.await() }
                runtime.onHidden(first)
                runtime.onVisible(next)
            } finally {
                finishFirst.complete(Unit)
            }
            fixture.awaitSnapshot(id) { it.task.blockedReason == TaskBlock.FOREGROUND_REQUIRED }
            assertEquals(listOf(StepState.SUCCEEDED, StepState.READY), fixture.steps(id).map { it.state })
            assertEquals(1, calls.get())
            assertTrue(runtime.dispatch(fixture.command(id, CommandKind.RESUME)).accepted)
            fixture.awaitSnapshot(id) { it.task.state == TaskState.COMPLETED }
            assertEquals(2, calls.get())

            runtime.onHidden(next)
            val hidden = runtime.submit(newTaskId(), null, TaskPlan.status)
            fixture.awaitSnapshot(hidden) { it.task.blockedReason == TaskBlock.FOREGROUND_REQUIRED }
            assertEquals(2, calls.get())
            assertNull(fixture.steps(hidden).single().activeAttemptId)
        }
    }

    @Test fun `recovering and reading the task list only projects completed tasks to chat`() = runBlocking {
        val old = tasks()
        val chatId = old.database.chatDao().insertChat(Chat(title = "projection on restart")).toInt()
        val completed = old.create(chatId = chatId)
        old.completeOne(completed, "persisted checkpoint")
        val queued = old.create()
        val current = tasks(old.database, "session-b")
        val calls = AtomicInteger()
        withRuntime(current, execute = {
            calls.incrementAndGet()
            StepOutcome.Success("unexpected call")
        }) { runtime ->
            runtime.onVisible(Any())
            val restored = awaitTasks(runtime) { tasks -> tasks.any { it.task.finalMessageId != null } }
            assertEquals(TaskState.COMPLETED, restored.single { it.task.id == completed }.task.state)
            assertEquals(TaskBlock.RECOVERY_REQUIRED, restored.single { it.task.id == queued }.task.blockedReason)
            assertEquals(1, current.database.messageDao().countMessages(chatId))
            assertEquals(0, calls.get())
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `the default process reuses one runtime while a live attempt is owned`() = runBlocking {
        val fixture = tasks()
        val oldId = fixture.create()
        val linked = fixture.database.chatDao().insertChat(Chat(title = "runtime result")).toInt()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        ShadowApplication.setProcessName(context.packageName)
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            val first = TaskRuntime.get(ContextWrapper(context), fixture.database) {
                entered.complete(Unit)
                release.await()
                TaskRuntimeStatus("host-fixture", "端末内", "自動", "未指定", false)
            }
            val owner = Any()
            first.onVisible(owner)
            val id = first.submit(newTaskId(), linked, TaskPlan.status)
            try {
                withTimeout(15_000) { entered.await() }
                val next = TaskRuntime.get(ContextWrapper(context), fixture.database) { error("duplicate engine") }
                assertSame(first, next)
                assertEquals(TaskBlock.RECOVERY_REQUIRED, fixture.task(oldId).blockedReason)
                val active = requireNotNull(fixture.steps(id).single().activeAttemptId)
                assertEquals(AttemptState.DISPATCHED, fixture.dao.attempt(active)?.state)
                assertEquals(TaskState.RUNNING, fixture.task(id).state)
                ShadowApplication.setProcessName("${context.packageName}:geniex")
                assertTrue(runCatching { TaskRuntime.get(context, fixture.database) { error("wrong process") } }
                    .exceptionOrNull() is IllegalStateException)
            } finally {
                ShadowApplication.setProcessName(context.packageName)
                release.complete(Unit)
            }
            fixture.awaitSnapshot(id) { it.task.finalMessageId != null }
            assertEquals(TaskState.COMPLETED, fixture.task(id).state)
            assertEquals(1, fixture.database.messageDao().countMessages(linked))
            first.onHidden(owner)
        } finally {
            Dispatchers.resetMain()
        }
    }

    private suspend fun awaitTasks(runtime: TaskRuntime, predicate: (List<TaskSnapshot>) -> Boolean) = withTimeout(15_000) {
        runtime.tasks.first(predicate)
    }

    private suspend fun withRuntime(
        fixture: Tasks,
        lock: Mutex = Mutex(),
        execute: suspend (TaskStep) -> StepOutcome,
        block: suspend (TaskRuntime) -> Unit,
    ) = coroutineScope {
        val applicationJob = SupervisorJob()
        val scope = CoroutineScope(applicationJob + Dispatchers.Default)
        val foreground = TaskForeground()
        val runner = TaskRunner(fixture.repository, foreground, Dispatchers.Default, execute, lock)
        try {
            block(TaskRuntime(fixture.repository, runner, foreground, scope))
        } finally {
            withTimeout(15_000) { applicationJob.cancelAndJoin() }
        }
    }

    private suspend fun cancelUiWaitWhileDatabaseIsBusy(fixture: Tasks, command: suspend () -> Unit) = coroutineScope {
        val transactionEntered = CompletableDeferred<Unit>()
        val releaseTransaction = CompletableDeferred<Unit>()
        val held: Job = launch(Dispatchers.Default) {
            fixture.database.withTransaction {
                transactionEntered.complete(Unit)
                releaseTransaction.await()
            }
        }
        try {
            withTimeout(15_000) { transactionEntered.await() }
            val waitingUi = launch(start = CoroutineStart.UNDISPATCHED) { command() }
            withTimeout(15_000) { waitingUi.cancelAndJoin() }
        } finally {
            releaseTransaction.complete(Unit)
        }
        withTimeout(15_000) { held.join() }
    }
}
