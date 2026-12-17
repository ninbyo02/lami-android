package io.github.ninbyo02.lami.task

import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.entity.isCalendarReadHistory
import io.github.ninbyo02.lami.skills.calendar.calendarReadIntent
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class TaskHistoryTest : TaskRoomFixture() {
    @Test fun `history starts seven days after the last step succeeds`() = runBlocking {
        val fixture = tasks()
        val chatId = fixture.database.chatDao().insertChat(Chat(title = "完了時刻")).toInt()
        val plan = TaskPlan("状態確認", listOf(TaskCapability.RUNTIME_STATUS, TaskCapability.RUNTIME_STATUS))
        val id = fixture.create(plan, chatId)
        fixture.completeOne(id, "最初の手順")
        clock.wall += DAY_MS
        fixture.completeOne(id, "最後の手順")

        clock.wall += 7 * DAY_MS - 1
        fixture.repository.publishFinal(id)
        assertEquals(listOf(id), fixture.repository.observe().first().map { it.task.id })
        assertTrue(fixture.repository.observe(inHistory = true).first().isEmpty())

        clock.wall++
        assertTrue(fixture.repository.observe().first().isEmpty())
        val archived = fixture.repository.observe(inHistory = true).first().single()
        assertEquals(id, archived.task.id)
        assertEquals(archived, fixture.repository.observeTask(id).first())
        assertTrue(archived.steps.any { it.step.outputText == "最後の手順" })
        assertNotNull(fixture.database.messageDao().getMessageById(requireNotNull(archived.task.finalMessageId)))
    }

    @Test fun `pending results and uncertain outcomes stay visible and cannot be deleted`() = runBlocking {
        val fixture = tasks()
        val chatId = fixture.database.chatDao().insertChat(Chat(title = "結果保存待ち")).toInt()
        val unpublished = fixture.create(chatId = chatId)
        fixture.completeOne(unpublished, "保存待ちの結果")
        val unknown = fixture.create(writeOnly)
        val approval = fixture.requestApproval(unknown)
        assertTrue(fixture.send(unknown, CommandKind.APPROVE, approval).accepted)
        val claim = requireNotNull(fixture.claim(unknown))
        requireNotNull(fixture.dispatch(claim))
        assertTrue(fixture.repository.finish(claim, StepOutcome.Uncertain(StepError.TIMEOUT)))
        assertTrue(fixture.send(unknown, CommandKind.CANCEL).accepted)

        val cancelled = fixture.create()
        assertTrue(fixture.send(cancelled, CommandKind.CANCEL).accepted)
        clock.wall += 8 * DAY_MS
        assertEquals(setOf(unpublished, unknown, cancelled), fixture.repository.observe().first().map { it.task.id }.toSet())
        assertTrue(fixture.repository.observe(inHistory = true).first().isEmpty())
        assertEquals(CommandCode.NOT_ALLOWED, fixture.send(unpublished, CommandKind.DELETE).code)
        assertEquals(CommandCode.NOT_ALLOWED, fixture.send(unknown, CommandKind.DELETE).code)
        assertEquals(TaskBlock.OUTCOME_UNKNOWN, fixture.task(unknown).blockedReason)
        assertTrue(fixture.send(cancelled, CommandKind.DELETE).accepted)
        fixture.repository.publishFinal(unpublished)
        assertEquals(unpublished, fixture.repository.observe(inHistory = true).first().single().task.id)
    }

    @Test fun `default deletion keeps the chat result and reserves prior operation IDs`() = runBlocking {
        val fixture = tasks()
        val chatId = fixture.database.chatDao().insertChat(Chat(title = "保持する会話")).toInt()
        val id = fixture.create(writeOnly, chatId, origin = "completed-origin")
        val approval = fixture.requestApproval(id)
        val approve = fixture.command(id, CommandKind.APPROVE, approval)
        val approvalReceipt = fixture.repository.command(approve)
        val claim = fixture.completeOne(id, "保存済みの結果")
        fixture.repository.publishFinal(id)
        val messageId = requireNotNull(fixture.task(id).finalMessageId)
        val delete = fixture.command(id, CommandKind.DELETE)

        val receipt = fixture.repository.command(delete)
        assertTrue(receipt.result.accepted)
        assertFalse(receipt.shouldRun)
        assertNull(fixture.repository.observeTask(id).first())
        assertNull(fixture.dao.step(claim.stepId))
        assertNull(fixture.dao.attempt(claim.attemptId))
        assertNull(fixture.dao.approval(approval.id))
        assertEquals(0, fixture.database.readCount("SELECT COUNT(*) FROM task_event WHERE taskId = ?", id))
        assertNotNull(fixture.database.messageDao().getMessageById(messageId))
        assertEquals(receipt, fixture.repository.command(delete))
        assertEquals(approvalReceipt.result, fixture.repository.command(approve).result)
        assertEquals(CommandCode.ID_CONFLICT, fixture.repository.command(delete.copy(deleteChatResult = true)).result.code)
        val replay = runCatching { fixture.create(writeOnly, chatId, origin = "completed-origin") }
        assertEquals("TASK_DELETED", replay.exceptionOrNull()?.message)
    }

    @Test fun `confirmed result deletion removes only the linked calendar response`() = runBlocking {
        val fixture = tasks()
        val chatId = fixture.database.chatDao().insertChat(Chat(title = "結果を削除する会話")).toInt()
        val prompt = "今週の予定を確認"
        val plan = requireNotNull(currentWeekCalendarTask(prompt, requireNotNull(calendarReadIntent(prompt))))
        val id = fixture.create(plan, chatId)
        val messages = fixture.database.messageDao()
        messages.insertMessageAndReturnId(Message(chatId = chatId, message = "別の応答", isSendbyMe = false))
        fixture.completeOne(id, "カレンダーの結果")
        val stale = fixture.command(id, CommandKind.DELETE).copy(deleteChatResult = true)
        fixture.repository.publishFinal(id)
        assertTrue(messages.getAllMessages(chatId).first().any { it.isCalendarReadHistory() })
        assertEquals(CommandCode.STALE_VERSION, fixture.repository.command(stale).result.code)

        val delete = fixture.command(id, CommandKind.DELETE).copy(deleteChatResult = true)
        assertTrue(fixture.repository.command(delete).result.accepted)
        fixture.repository.publishFinal(id)
        assertNull(fixture.dao.task(id))
        assertNotNull(fixture.database.chatDao().getChatById(chatId))
        assertEquals(listOf(prompt, "別の応答"), messages.getAllMessages(chatId).first().map { it.message })
    }

    private companion object {
        const val DAY_MS = 24 * 60 * 60 * 1_000L
    }
}
