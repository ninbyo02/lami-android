package io.github.ninbyo02.lami.task

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface TaskDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertProject(project: TaskProject)
    @Insert suspend fun insertTask(task: AgentTask)
    @Insert suspend fun insertSteps(steps: List<TaskStep>)
    @Insert suspend fun insertAttempt(attempt: TaskAttempt)
    @Insert suspend fun insertApproval(approval: TaskApproval)
    @Insert suspend fun insertEvent(event: TaskEvent)
    @Update suspend fun updateAttempt(attempt: TaskAttempt)
    @Update suspend fun updateApproval(approval: TaskApproval)

    @Query("""
        UPDATE task_step SET state = :state, activeAttemptId = :activeAttemptId, outputText = :outputText, retryable = :retryable
        WHERE id = :id AND fence = :fence
    """)
    suspend fun updateStepProgress(
        id: String, fence: Long, state: StepState, activeAttemptId: String?, outputText: String?, retryable: Boolean,
    ): Int

    @Query("""
        UPDATE agent_task SET state = :state, blockedReason = :blockedReason, control = :control,
            chatId = :chatId, finalMessageId = :finalMessageId, updatedAtEpochMs = :updatedAt,
            version = version + 1, runVersion = :runVersion
        WHERE id = :id AND version = :expectedVersion
    """)
    suspend fun updateTask(
        id: String,
        expectedVersion: Long,
        state: TaskState,
        blockedReason: TaskBlock?,
        control: TaskControl,
        chatId: Int?,
        finalMessageId: Int?,
        updatedAt: Long,
        runVersion: Long,
    ): Int

    @Query("SELECT * FROM agent_task WHERE id = :id") suspend fun task(id: String): AgentTask?
    @Query("SELECT * FROM agent_task WHERE originKey = :key") suspend fun byOrigin(key: String): AgentTask?
    @Query("DELETE FROM agent_task WHERE id = :id AND version = :expectedVersion")
    suspend fun deleteTask(id: String, expectedVersion: Long): Int

    @Query("SELECT * FROM task_step WHERE id = :id") suspend fun step(id: String): TaskStep?
    @Query("SELECT * FROM task_step WHERE taskId = :taskId ORDER BY ordinal") suspend fun steps(taskId: String): List<TaskStep>
    @Query("SELECT * FROM task_attempt WHERE id = :id") suspend fun attempt(id: String): TaskAttempt?
    @Query("""
        SELECT COUNT(*) FROM task_attempt WHERE stepId = :stepId AND dispatchedAtEpochMs IS NOT NULL
          AND (resultCode IS NULL OR resultCode != 'CALENDAR_PERMISSION_REQUIRED')
    """)
    suspend fun dispatchCount(stepId: String): Int

    @Query("SELECT * FROM task_approval WHERE id = :id") suspend fun approval(id: String): TaskApproval?
    @Query("SELECT * FROM task_approval WHERE stepId = :stepId AND state IN ('PENDING', 'APPROVED') LIMIT 1")
    suspend fun openApproval(stepId: String): TaskApproval?

    @Query("""
        UPDATE task_approval SET state = 'STALE' WHERE state IN ('PENDING', 'APPROVED')
          AND stepId IN (SELECT id FROM task_step WHERE taskId = :taskId)
    """)
    suspend fun staleApprovals(taskId: String)

    @Query("UPDATE task_approval SET state = 'STALE' WHERE processSession != :session AND state IN ('PENDING', 'APPROVED')")
    suspend fun staleApprovalsFromOtherSessions(session: String)

    @Query("SELECT * FROM task_event WHERE commandId = :id") suspend fun commandEvent(id: String): TaskEvent?
    @Query("SELECT EXISTS(SELECT 1 FROM task_event WHERE id = :id AND kind = 'command.delete')")
    suspend fun wasTaskDeleted(id: String): Boolean

    @Query("""
        UPDATE task_event SET taskId = NULL, sequence = NULL, kind = 'command.receipt', summary = ''
        WHERE taskId = :taskId AND commandId IS NOT NULL
    """)
    suspend fun detachCommandReceipts(taskId: String)

    @Query("SELECT COALESCE(MAX(sequence), 0) + 1 FROM task_event WHERE taskId = :taskId")
    suspend fun nextSequence(taskId: String): Long

    @Query("SELECT * FROM agent_task WHERE state IN ('QUEUED', 'RUNNING', 'WAITING_APPROVAL')")
    suspend fun tasksToRecover(): List<AgentTask>

    @Query("SELECT id FROM agent_task WHERE state = 'COMPLETED' AND finalMessageId IS NULL AND chatId IS NOT NULL")
    suspend fun unpublishedTaskIds(): List<String>

    @Query("""
        SELECT * FROM agent_task WHERE chatId IS NOT NULL
          AND NOT EXISTS (SELECT 1 FROM user_table WHERE user_table.chatId = agent_task.chatId)
    """)
    suspend fun tasksWithDeletedChat(): List<AgentTask>

    @Transaction
    @Query("""
        SELECT * FROM agent_task
        WHERE CASE WHEN state = 'COMPLETED' AND (chatId IS NULL OR finalMessageId IS NOT NULL)
            AND (SELECT MAX(a.finishedAtEpochMs) FROM task_step AS s
                JOIN task_attempt AS a ON a.stepId = s.id
                WHERE s.taskId = agent_task.id AND a.state = 'SUCCEEDED') <= :cutoffEpochMs
            THEN 1 ELSE 0 END = :inHistory
        ORDER BY updatedAtEpochMs DESC, id
    """)
    fun observeTasks(inHistory: Boolean, cutoffEpochMs: Long): Flow<List<TaskSnapshot>>

    @Transaction
    @Query("SELECT * FROM agent_task WHERE id = :taskId")
    fun observeTask(taskId: String): Flow<TaskSnapshot?>

    @Query("""
        UPDATE task_step SET state = 'RUNNING', activeAttemptId = :attemptId, fence = fence + 1, retryable = 0
        WHERE id = :stepId AND taskId = :taskId AND state = 'READY'
          AND activeAttemptId IS NULL AND fence = :expectedFence
          AND EXISTS (SELECT 1 FROM agent_task WHERE id = :taskId
              AND version = :expectedTaskVersion AND state = 'QUEUED' AND control = 'RUN')
          AND NOT EXISTS (SELECT 1 FROM task_step AS active
              WHERE active.taskId = :taskId AND active.state IN ('RUNNING', 'UNKNOWN'))
          AND NOT EXISTS (SELECT 1 FROM task_step AS prior
              WHERE prior.taskId = :taskId AND prior.ordinal < task_step.ordinal AND prior.state != 'SUCCEEDED')
    """)
    suspend fun claim(stepId: String, taskId: String, attemptId: String, expectedFence: Long, expectedTaskVersion: Long): Int
}

internal suspend fun TaskDao.updateStep(step: TaskStep) {
    check(updateStepProgress(step.id, step.fence, step.state, step.activeAttemptId, step.outputText, step.retryable) == 1)
}

// The caller owns the transaction for the CAS and the corresponding event/command receipt.
internal suspend fun TaskDao.saveTask(
    task: AgentTask,
    now: Long,
    kind: String,
    summary: String = "",
    command: TaskCommand? = null,
    code: CommandCode? = null,
): AgentTask {
    check(updateTask(task.id, task.version, task.state, task.blockedReason, task.control,
        task.chatId, task.finalMessageId, now, task.runVersion) == 1)
    val saved = task.copy(version = task.version + 1, updatedAtEpochMs = now)
    recordEvent(saved, now, kind, summary, command, code)
    return saved
}

internal suspend fun TaskDao.recordEvent(
    task: AgentTask?,
    now: Long,
    kind: String,
    summary: String,
    command: TaskCommand? = null,
    code: CommandCode? = null,
    eventId: String = newTaskId(),
) = insertEvent(
    TaskEvent(
        id = eventId,
        taskId = task?.id,
        sequence = task?.let { nextSequence(it.id) },
        kind = kind,
        summary = summary,
        occurredAtEpochMs = now,
        commandId = command?.id,
        commandFingerprint = command?.fingerprint(),
        commandResult = code?.name,
        taskVersionAfter = task?.version ?: -1,
    ),
)
