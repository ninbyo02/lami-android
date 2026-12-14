package io.github.ninbyo02.lami.task

import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.entity.MessageStatus
import io.github.ninbyo02.lami.db.entity.TitleSource
import io.github.ninbyo02.lami.db.repository.ChatRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class TaskRecoveryAndChatTest : TaskRoomFixture() {
    @Test fun `reopened DB preserves read checkpoint and stales pending approved and claimed reviews`() = runBlocking {
        val name = "task-recover-claim"
        val first = tasks(openDatabase(name))
        val id = first.create(TaskPlan.demo)
        first.completeOne(id, "保存済みの状態")
        val firstApproval = first.requestApproval(id)
        assertTrue(first.send(id, CommandKind.APPROVE, firstApproval).accepted)
        val before = requireNotNull(first.claim(id))
        val original = first.steps(id)[1]

        val pendingId = first.create(writeOnly)
        val pending = first.requestApproval(pendingId)
        val approvedId = first.create(writeOnly)
        val approved = first.requestApproval(approvedId)
        assertTrue(first.send(approvedId, CommandKind.APPROVE, approved).accepted)
        val queued = first.create()
        closeDatabase(first.database)

        val second = tasks(openDatabase(name), "session-b")
        second.repository.recoverPreviousProcess()
        listOf(id, pendingId, approvedId, queued).forEach {
            assertEquals(TaskBlock.RECOVERY_REQUIRED, second.task(it).blockedReason)
            assertNull(second.claim(it))
        }
        listOf(firstApproval.id, pending.id, approved.id).forEach {
            assertEquals(ApprovalState.STALE, second.dao.approval(it)?.state)
        }
        assertEquals(AttemptState.ABANDONED, second.dao.attempt(before.attemptId)?.state)
        assertEquals("保存済みの状態", second.steps(id).first().outputText)

        assertTrue(second.send(id, CommandKind.RESUME).accepted)
        val fresh = second.requestApproval(id)
        assertNotEquals(firstApproval.id, fresh.id)
        assertEquals("session-b", fresh.processSession)
        assertTrue(second.send(id, CommandKind.APPROVE, fresh).accepted)
        val after = requireNotNull(second.claim(id))
        val permit = requireNotNull(second.dispatch(after))
        assertEquals(original.operationKey, permit.step.operationKey)
        assertEquals(before.fence + 1, after.fence)
        assertFalse(second.repository.finish(before, StepOutcome.Success("old")))
        assertTrue(second.repository.finish(after, StepOutcome.Success("模擬完了", permit.step.operationKey)))
        assertEquals(TaskState.COMPLETED, second.task(id).state)
        assertEquals(1, second.database.readCount("SELECT COUNT(*) FROM task_attempt WHERE stepId = ?", second.steps(id)[0].id))
    }

    @Test fun `lost writes stay unknown on reopen before entry or after effect while dispatched read can resume`() = runBlocking {
        val name = "task-recover-dispatch"
        val first = tasks(openDatabase(name))
        val appliedOperations = mutableListOf<String>()
        val writes = listOf(false, true).map { effectEntered ->
            val id = first.create(TaskPlan("three steps", listOf(
                TaskCapability.RUNTIME_STATUS, TaskCapability.CONFIRMED_NOOP, TaskCapability.RUNTIME_STATUS,
            )))
            first.completeOne(id, "known read")
            val approval = first.requestApproval(id)
            assertTrue(first.send(id, CommandKind.APPROVE, approval).accepted)
            val claim = requireNotNull(first.claim(id))
            val permit = requireNotNull(first.dispatch(claim))
            if (effectEntered) appliedOperations += permit.step.operationKey
            Triple(id, claim, approval)
        }
        val readId = first.create()
        val readClaim = requireNotNull(first.claim(readId))
        requireNotNull(first.dispatch(readClaim))
        closeDatabase(first.database)

        val second = tasks(openDatabase(name), "session-b")
        second.repository.recoverPreviousProcess()
        val foreground = TaskForeground().also { it.started(Any()) }
        val runner = TaskRunner(second.repository, foreground, Dispatchers.Default, execute = { step ->
            if (step.descriptor.effect == EffectKind.WRITE) appliedOperations += step.operationKey
            StepOutcome.Success("new result")
        })
        for ((id, claim, approval) in writes) {
            assertEquals(TaskBlock.OUTCOME_UNKNOWN, second.task(id).blockedReason)
            assertEquals(AttemptState.UNKNOWN, second.dao.attempt(claim.attemptId)?.state)
            assertEquals(ApprovalState.CONSUMED, second.dao.approval(approval.id)?.state)
            assertEquals(CommandCode.NOT_ALLOWED, second.send(id, CommandKind.RESUME).code)
            assertEquals(CommandCode.NOT_ALLOWED, second.send(id, CommandKind.RETRY).code)
            assertEquals(CommandCode.APPROVAL_NOT_CURRENT, second.send(id, CommandKind.APPROVE, approval).code)
            assertFalse(second.repository.finish(claim, StepOutcome.Success("late receipt")))
            assertTrue(second.send(id, CommandKind.CANCEL).accepted)
            runner.run(id, second.task(id).runVersion, foreground.ticket())
            assertEquals(listOf(StepState.SUCCEEDED, StepState.UNKNOWN, StepState.CANCELLED), second.steps(id).map { it.state })
            assertEquals(TaskState.BLOCKED, second.task(id).state)
        }
        assertEquals(1, appliedOperations.size)

        assertEquals(AttemptState.UNKNOWN, second.dao.attempt(readClaim.attemptId)?.state)
        assertEquals(TaskBlock.RECOVERY_REQUIRED, second.task(readId).blockedReason)
        assertTrue(second.send(readId, CommandKind.RESUME).accepted)
        runner.run(readId, second.task(readId).runVersion, foreground.ticket())
        assertEquals(TaskState.COMPLETED, second.task(readId).state)
        assertEquals("new result", second.steps(readId).single().outputText)
    }

    @Test fun `final message insert and pointer roll back together and publish exactly once on retry`() = runBlocking {
        val name = "task-chat-projection"
        val first = tasks(openDatabase(name))
        val chatId = first.database.chatDao().insertChat(Chat(title = "結果の会話")).toInt()
        val id = first.create(chatId = chatId)
        first.completeOne(id, "端末内で取得した結果")
        val raw = first.database.openHelper.writableDatabase
        raw.execSQL("""
            CREATE TRIGGER fail_pointer BEFORE UPDATE OF finalMessageId ON agent_task WHEN NEW.finalMessageId IS NOT NULL
            BEGIN SELECT RAISE(ABORT, 'injected final pointer failure'); END
        """.trimIndent())
        assertTrue(runCatching { first.repository.publishFinal(id) }.isFailure)
        assertEquals(0, first.database.messageDao().countMessages(chatId))
        assertEquals(TaskState.COMPLETED, first.task(id).state)
        assertNull(first.task(id).finalMessageId)
        assertEquals(listOf(id), first.repository.unpublishedTaskIds())
        raw.execSQL("DROP TRIGGER fail_pointer")
        closeDatabase(first.database)

        val second = tasks(openDatabase(name), "session-b")
        second.repository.recoverPreviousProcess()
        val writers = List(2) { async(Dispatchers.Default) { second.repository.publishFinal(id) } }
        writers.awaitAll()
        val saved = second.database.messageDao().getAllMessages(chatId).first().single()
        assertEquals(saved.messageID, second.task(id).finalMessageId)
        assertEquals(MessageStatus.COMPLETED, saved.status)
        assertTrue(saved.message.contains("端末内で取得した結果"))
        assertNull(second.claim(id))
        assertEquals(1, second.database.readCount("SELECT COUNT(*) FROM task_attempt"))

        second.database.messageDao().deleteMessage(saved)
        second.repository.publishFinal(id)
        assertEquals(0, second.database.messageDao().countMessages(chatId))
        assertEquals(saved.messageID, second.task(id).finalMessageId)
    }

    @Test fun `all chat deletion paths detach only deleted chats and preserve their tasks`() = runBlocking {
        val fixture = tasks()
        val chats = ChatRepository(fixture.database)
        val explicit = Chat(title = "通常の会話")
        val temporary = Chat(title = "New chat", titleSource = TitleSource.TEMP)
        val explicitId = chats.newChat(explicit)
        val conditionalId = chats.newChat(temporary)
        val bulkId = chats.newChat(temporary)
        val retainedId = chats.newChat(temporary)
        chats.insert(Message(chatId = retainedId, message = "keep", isSendbyMe = true))
        val links = listOf(explicitId, conditionalId, bulkId, retainedId).associateWith { fixture.create(chatId = it) }
        fixture.completeOne(links.getValue(explicitId), "keep this checkpoint")

        // REPLACE remains valid for a chat already linked to a task.
        chats.newChat(explicit.copy(chatId = explicitId, title = "rename"))
        assertEquals(explicitId, fixture.task(links.getValue(explicitId)).chatId)

        val raw = fixture.database.openHelper.writableDatabase
        raw.execSQL("""
            CREATE TRIGGER fail_detach BEFORE INSERT ON task_event WHEN NEW.kind = 'task.chat_detached'
            BEGIN SELECT RAISE(ABORT, 'injected detachment failure'); END
        """.trimIndent())
        assertTrue(runCatching { chats.deleteChat(explicit.copy(chatId = explicitId)) }.isFailure)
        assertNotNull(fixture.database.chatDao().getChatById(explicitId))
        assertEquals(explicitId, fixture.task(links.getValue(explicitId)).chatId)
        raw.execSQL("DROP TRIGGER fail_detach")

        chats.deleteChat(explicit.copy(chatId = explicitId))
        assertFalse(chats.deleteChatIfStillEmptyTempPlaceholder(retainedId))
        assertTrue(chats.deleteChatIfStillEmptyTempPlaceholder(conditionalId))
        assertEquals(1, chats.cleanupEmptyTempPlaceholderChats())
        for (chatId in listOf(explicitId, conditionalId, bulkId)) {
            assertNull(fixture.database.chatDao().getChatById(chatId))
            assertNull(fixture.task(links.getValue(chatId)).chatId)
            assertEquals(1, fixture.database.readCount("SELECT COUNT(*) FROM task_event WHERE taskId = ? AND kind = 'task.chat_detached'",
                links.getValue(chatId)))
        }
        fixture.repository.publishFinal(links.getValue(explicitId))
        assertEquals(0, fixture.database.messageDao().countMessages(explicitId))
        assertEquals("keep this checkpoint", fixture.steps(links.getValue(explicitId)).single().outputText)
        assertEquals(retainedId, fixture.task(links.getValue(retainedId)).chatId)
    }
}
