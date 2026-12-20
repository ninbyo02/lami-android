package io.github.ninbyo02.lami.task

import androidx.room.withTransaction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class TaskRepositoryTest : TaskRoomFixture() {
    @Test fun `tasks reuse a named project and retain unassigned tasks`() = runBlocking {
        val fixture = tasks()
        val repository = fixture.repository
        val first = repository.create("first", null, TaskPlan.status, " 会話 ")
        val second = repository.create("second", null, TaskPlan.demo, "会話")
        val inbox = repository.create("inbox", null, TaskPlan.status, " ")

        val tasks = repository.observe().first().associateBy { it.task.id }
        val project = requireNotNull(tasks.getValue(first.taskId).project)
        assertEquals("会話", project.title)
        assertEquals(project, tasks.getValue(second.taskId).project)
        assertNull(tasks.getValue(inbox.taskId).project)
        assertFalse(repository.create("first", null, TaskPlan.status, "会話").created)
        assertOriginConflict { repository.create("first", null, TaskPlan.status, "別のプロジェクト").taskId }
        assertEquals(1, fixture.database.readCount("SELECT COUNT(*) FROM task_project"))
    }

    @Test fun `concurrent creation deduplicates origin and changes to frozen policy or provider conflict`() = runBlocking {
        val first = tasks()
        val second = tasks(first.database)
        val start = CompletableDeferred<Unit>()
        val creations = listOf(first, second).map { fixture ->
            async(Dispatchers.Default) {
                start.await()
                fixture.repository.create("same-origin", null, TaskPlan.demo)
            }
        }
        start.complete(Unit)
        val results = creations.awaitAll()
        val id = results.first().taskId
        assertEquals(1, results.count { it.created })
        assertTrue(results.all { it.taskId == id })
        assertEquals(2, first.steps(id).size)
        assertEquals(1, first.database.readCount("SELECT COUNT(*) FROM agent_task"))

        assertOriginConflict { first.create(TaskPlan.status, origin = "same-origin") }
        first.rules = first.rules.copy(requireStatusApproval = true)
        assertOriginConflict { first.create(TaskPlan.demo, origin = "same-origin") }
        first.rules = TaskPolicy(profileId = "other")
        assertOriginConflict { first.create(TaskPlan.demo, origin = "same-origin") }
        first.rules = TaskPolicy(revision = 2)
        assertOriginConflict { first.create(TaskPlan.demo, origin = "same-origin") }

        // Simulate a row persisted by an older registration with the same capability IDs.
        first.rules = TaskPolicy()
        val descriptors = first.steps(id).map { it.descriptor }
        val oldDescriptors = listOf(descriptors[0].copy(providerRevision = "0"), descriptors[1])
        val oldDigest = TaskPlan.demo.fingerprint(null, first.rules, oldDescriptors)
        first.database.openHelper.writableDatabase.execSQL(
            "UPDATE agent_task SET planDigest = ? WHERE id = ?", arrayOf(oldDigest, id),
        )
        assertOriginConflict { first.create(TaskPlan.demo, origin = "same-origin") }
        assertEquals(1, first.database.readCount("SELECT COUNT(*) FROM agent_task"))
    }

    @Test fun `invalid plan sizes are rejected and an input list cannot edit a frozen plan`() = runBlocking {
        assertTrue(runCatching { TaskPlan("empty", emptyList()) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching {
            TaskPlan("too long", List(4) { TaskCapability.RUNTIME_STATUS })
        }.exceptionOrNull() is IllegalArgumentException)
        val source = mutableListOf(TaskCapability.RUNTIME_STATUS)
        val plan = TaskPlan("diagnostics", source)
        source[0] = TaskCapability.CONFIRMED_NOOP
        val fixture = tasks()
        assertEquals(TaskCapability.RUNTIME_STATUS.id, fixture.steps(fixture.create(plan)).single().descriptor.capabilityId)
    }

    @Test fun `command replay precedes version CAS and the same ID cannot change content`() = runBlocking {
        val first = tasks()
        val second = tasks(first.database)
        val id = first.create()
        val initialPause = first.command(id, CommandKind.PAUSE)
        val barrier = CompletableDeferred<Unit>()
        val attempts = listOf(first, second).map { fixture ->
            async(Dispatchers.Default) { barrier.await(); fixture.repository.command(initialPause).result }
        }
        barrier.complete(Unit)
        val answers = attempts.awaitAll()
        assertEquals(listOf(CommandResult(CommandCode.ACCEPTED, 2), CommandResult(CommandCode.ACCEPTED, 2)), answers)
        assertEquals(2, first.task(id).version.toInt())
        assertTrue(first.send(id, CommandKind.RESUME).accepted)
        assertEquals(answers.first(), first.repository.command(initialPause).result)
        assertEquals(CommandCode.ID_CONFLICT, second.repository.command(initialPause.copy(kind = CommandKind.CANCEL)).result.code)
        assertEquals(CommandCode.ID_CONFLICT, second.repository.command(initialPause.copy(approvalId = "")).result.code)
        val stale = initialPause.copy(id = newTaskId(), kind = CommandKind.CANCEL)
        assertEquals(CommandCode.STALE_VERSION, first.repository.command(stale).result.code)
        assertEquals(TaskState.QUEUED, first.task(id).state)

        val missing = first.command(id, CommandKind.PAUSE).copy(taskId = "missing")
        assertEquals(CommandCode.NOT_FOUND, first.repository.command(missing).result.code)
        assertEquals(CommandCode.ID_CONFLICT, first.repository.command(missing.copy(taskId = id)).result.code)
    }

    @Test fun `command rolls back both CAS and receipt if event storage aborts`() = runBlocking {
        val fixture = tasks()
        val id = fixture.create()
        val pause = fixture.command(id, CommandKind.PAUSE)
        val sql = fixture.database.openHelper.writableDatabase
        sql.execSQL("""
            CREATE TRIGGER fail_task_receipt BEFORE INSERT ON task_event WHEN NEW.commandId IS NOT NULL
            BEGIN SELECT RAISE(ABORT, 'injected receipt failure'); END
        """.trimIndent())
        assertTrue(runCatching { fixture.repository.command(pause) }.isFailure)
        assertNull(fixture.dao.commandEvent(pause.id))
        assertEquals(TaskState.QUEUED, fixture.task(id).state)
        assertEquals(pause.expectedVersion, fixture.task(id).version)
        sql.execSQL("DROP TRIGGER fail_task_receipt")
        assertTrue(fixture.repository.command(pause).result.accepted)
    }

    @Test fun `two claimants cannot cross the same step fence or skip an earlier step`() = runBlocking {
        val first = tasks()
        val second = tasks(first.database)
        val id = first.create(TaskPlan.demo)
        val (read, write) = first.steps(id)
        assertEquals(0, first.database.withTransaction {
            first.dao.claim(write.id, id, newTaskId(), write.fence, first.task(id).version)
        })
        val start = CompletableDeferred<Unit>()
        val claims = listOf(first, second).map { fixture ->
            async(Dispatchers.Default) { start.await(); fixture.claim(id) }
        }
        start.complete(Unit)
        val claim = claims.awaitAll().filterNotNull().single()
        assertEquals(read.id, claim.stepId)
        assertEquals(1, first.database.readCount("SELECT COUNT(*) FROM task_attempt"))
        clock.elapsed += 24 * 60 * 60 * 1000L
        assertNull(second.claim(id))
        val permit = requireNotNull(first.dispatch(claim))
        assertEquals(read.operationKey, permit.step.operationKey)
        assertNull(second.dispatch(claim))
        assertFalse(second.repository.finish(claim.copy(fence = claim.fence + 1), StepOutcome.Success("stale")))
        assertTrue(first.repository.finish(claim, StepOutcome.Success("saved")))
        assertFalse(second.repository.finish(claim, StepOutcome.Success("duplicate")))
        assertEquals(write.id, first.requestApproval(id).stepId)
        assertEquals("saved", first.steps(id)[0].outputText)
        assertEquals(1, first.database.readCount("SELECT COUNT(*) FROM task_attempt"))
    }

    @Test fun `both approval deadlines expire and refreshed approval has a new ID`() = runBlocking {
        val fixture = tasks()
        val id = fixture.create(writeOnly)
        val first = fixture.requestApproval(id)
        assertEquals(CommandCode.NOT_ALLOWED, fixture.send(id, CommandKind.RESUME).code)
        val wrongHash = fixture.command(id, CommandKind.APPROVE, first).copy(subjectHash = "different subject")
        assertEquals(CommandCode.APPROVAL_NOT_CURRENT, fixture.repository.command(wrongHash).result.code)
        clock.wall = first.expiresAtEpochMs
        val expiredCommand = fixture.command(id, CommandKind.APPROVE, first)
        val result = fixture.repository.command(expiredCommand).result
        assertEquals(CommandCode.APPROVAL_EXPIRED, result.code)
        assertEquals(ApprovalState.EXPIRED, fixture.dao.approval(first.id)?.state)
        assertEquals(result, fixture.repository.command(expiredCommand).result)
        assertTrue(fixture.send(id, CommandKind.RESUME).accepted)
        val second = fixture.requestApproval(id)
        assertNotEquals(first.id, second.id)
        assertEquals(first.subjectHash, second.subjectHash)
        clock.wall = second.requestedAtEpochMs
        clock.elapsed = second.expiresAtElapsedMs
        assertEquals(CommandCode.APPROVAL_EXPIRED, fixture.send(id, CommandKind.APPROVE, second).code)
        assertEquals(0, fixture.database.readCount("SELECT COUNT(*) FROM task_attempt"))
    }

    @Test fun `edited input principal review or current policy prevents dispatch after approval`() = runBlocking {
        val fixture = tasks()
        val edits = listOf(
            "inputJson" to """{"changed":true}""",
            "principalRef" to "other-account",
            "reviewText" to "other review",
            "targetRevision" to "other target",
        )
        for ((column, value) in edits) {
            val id = fixture.create(writeOnly)
            val approval = fixture.requestApproval(id)
            assertTrue(fixture.send(id, CommandKind.APPROVE, approval).accepted)
            val claim = requireNotNull(fixture.claim(id))
            // Simulate a persisted subject mismatch without adding any plan editing API.
            fixture.database.openHelper.writableDatabase.execSQL(
                "UPDATE task_step SET $column = ? WHERE id = ?", arrayOf(value, claim.stepId),
            )
            assertNull(fixture.dispatch(claim))
            assertEquals(AttemptState.ABANDONED, fixture.dao.attempt(claim.attemptId)?.state)
            assertEquals(ApprovalState.STALE, fixture.dao.approval(approval.id)?.state)
            assertEquals(TaskBlock.POLICY_CHANGED, fixture.task(id).blockedReason)
        }

        val id = fixture.create()
        fixture.rules = TaskPolicy(revision = 2)
        assertNull(fixture.claim(id))
        assertEquals(TaskBlock.POLICY_CHANGED, fixture.task(id).blockedReason)
        assertEquals(0, fixture.database.readCount("SELECT COUNT(*) FROM task_attempt WHERE dispatchedAtEpochMs IS NOT NULL"))
    }

    @Test fun `denial preserves successful checkpoint and cancels remaining steps`() = runBlocking {
        val fixture = tasks()
        val id = fixture.create(TaskPlan("three steps", listOf(
            TaskCapability.RUNTIME_STATUS, TaskCapability.CONFIRMED_NOOP, TaskCapability.RUNTIME_STATUS,
        )))
        fixture.completeOne(id, "already saved")
        val approval = fixture.requestApproval(id)
        assertTrue(fixture.send(id, CommandKind.REJECT, approval).accepted)
        assertEquals(TaskState.CANCELLED, fixture.task(id).state)
        assertEquals(listOf(StepState.SUCCEEDED, StepState.CANCELLED, StepState.CANCELLED), fixture.steps(id).map { it.state })
        assertEquals("already saved", fixture.steps(id).first().outputText)
        assertEquals(ApprovalState.DENIED, fixture.dao.approval(approval.id)?.state)
        assertNull(fixture.claim(id))
        assertEquals(CommandCode.NOT_ALLOWED, fixture.send(id, CommandKind.RESUME).code)
    }

    private suspend fun assertOriginConflict(create: suspend () -> String) {
        assertEquals("ORIGIN_CONTENT_CONFLICT", runCatching { create() }.exceptionOrNull()?.message)
    }
}
