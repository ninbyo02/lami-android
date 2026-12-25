package io.github.ninbyo02.lami.task

import androidx.room.withTransaction
import io.github.ninbyo02.lami.db.ChatDatabase
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.repository.ChatRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow

internal class TaskRepository(
    private val database: ChatDatabase,
    private val clock: TaskClock,
    private val session: String,
    private val policy: () -> TaskPolicy = { TaskPolicy() },
) {
    private val dao = database.taskDao()

    data class Creation(val taskId: String, val created: Boolean)
    data class Receipt(val result: CommandResult, val shouldRun: Boolean = false)

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observe(inHistory: Boolean = false) = flow {
        while (true) {
            emit(clock.epochMs() - HISTORY_AGE_MS)
            delay(HISTORY_REFRESH_MS)
        }
    }.flatMapLatest { cutoff -> dao.observeTasks(inHistory, cutoff) }

    fun observeTask(taskId: String) = dao.observeTask(taskId)

    suspend fun create(
        originKey: String,
        chatId: Int?,
        plan: TaskPlan,
        projectTitle: String? = null,
    ): Creation = database.withTransaction {
        require(originKey.isNotBlank() && originKey.length <= 128)
        require(!dao.wasTaskDeleted(deletedOriginId(originKey))) { "TASK_DELETED" }
        val rules = policy()
        val project = projectTitle?.trim()?.takeIf { it.isNotEmpty() }?.let { title ->
            TaskProject(hashFields("task-project-v1", title), title)
        }
        val descriptors = plan.descriptors(rules)
        val fingerprint = plan.fingerprint(chatId, rules, descriptors)
        dao.byOrigin(originKey)?.let {
            require(it.planDigest == fingerprint && it.projectId == project?.id) { "ORIGIN_CONTENT_CONFLICT" }
            require(it.profileId == rules.profileId) { "PROFILE_CHANGED" }
            return@withTransaction Creation(it.id, created = false)
        }
        val now = clock.epochMs()
        val task = AgentTask(
            id = newTaskId(), originKey = originKey, planDigest = fingerprint,
            chatId = chatId?.takeIf { database.chatDao().getChatById(it) != null }, title = plan.title,
            profileId = rules.profileId, policyRevision = rules.revision, planRevision = 1,
            state = TaskState.QUEUED, blockedReason = null, control = TaskControl.RUN, version = 1, runVersion = 1,
            finalMessageId = null, createdAtEpochMs = now, updatedAtEpochMs = now, projectId = project?.id,
        )
        val steps = descriptors.mapIndexed { ordinal, descriptor ->
            val step = TaskStep(newTaskId(), task.id, ordinal, descriptor, newTaskId(), subjectHash = "")
            step.copy(subjectHash = approvalSubject(task, step))
        }
        val currentRules = policy()
        require(steps.all { currentRules.accepts(task, it) }) { "PLAN_POLICY_CHANGED" }
        project?.let { dao.insertProject(it) }
        dao.insertTask(task)
        dao.insertSteps(steps)
        plan.calendarRequest?.let { request ->
            val sourceChat = requireNotNull(task.chatId) { "CHAT_MISSING" }
            database.messageDao().insertMessageAndReturnId(Message(
                chatId = sourceChat, message = request.prompt, isSendbyMe = true,
                createdAtEpochMs = now, updatedAtEpochMs = now,
            ))
        }
        dao.recordEvent(task, now, "task.created", "steps=${steps.size}")
        Creation(task.id, created = true)
    }

    suspend fun command(command: TaskCommand): Receipt = database.withTransaction {
        require(command.id.isNotBlank() && command.id.length <= 128)
        dao.commandEvent(command.id)?.let { event ->
            val code = if (event.commandFingerprint == command.fingerprint()) {
                CommandCode.valueOf(requireNotNull(event.commandResult))
            } else CommandCode.ID_CONFLICT
            return@withTransaction Receipt(CommandResult(code, event.taskVersionAfter))
        }
        val task = dao.task(command.taskId) ?: return@withTransaction reject(null, command, CommandCode.NOT_FOUND)
        if (task.profileId != policy().profileId) return@withTransaction reject(task, command, CommandCode.NOT_ALLOWED)
        if (task.version != command.expectedVersion) return@withTransaction reject(task, command, CommandCode.STALE_VERSION)
        val step = nextStep(task.id)
        when (command.kind) {
            CommandKind.DELETE -> delete(task, command)
            CommandKind.APPROVE, CommandKind.REJECT -> decide(task, step, command)
            CommandKind.PAUSE, CommandKind.CANCEL -> stop(task, step, command)
            CommandKind.RESUME -> resume(task, step, command)
            CommandKind.RETRY -> {
                if (!task.canRetry(step)) return@withTransaction reject(task, command, CommandCode.NOT_ALLOWED)
                queue(task, requireNotNull(step), command)
            }
        }
    }

    private suspend fun delete(task: AgentTask, command: TaskCommand): Receipt {
        if (!task.canDelete()) return reject(task, command, CommandCode.NOT_ALLOWED)
        if (command.deleteChatResult && task.chatId != null && task.finalMessageId != null) {
            val messages = database.messageDao()
            val result = messages.getMessageById(task.finalMessageId)
            if (result != null && result.chatId == task.chatId && !result.isSendbyMe) messages.deleteMessage(result)
        }
        dao.detachCommandReceipts(task.id)
        check(dao.deleteTask(task.id, task.version) == 1)
        // Reserve the deleted origin so a late retry cannot execute the task again.
        dao.recordEvent(null, clock.epochMs(), "command.delete", "", command, CommandCode.ACCEPTED,
            eventId = deletedOriginId(task.originKey))
        return Receipt(CommandResult(CommandCode.ACCEPTED, -1))
    }

    private fun deletedOriginId(originKey: String) = hashFields("deleted-task-origin-v1", originKey)

    private suspend fun decide(task: AgentTask, step: TaskStep?, command: TaskCommand): Receipt {
        val approval = command.approvalId?.let { dao.approval(it) }
        if (task.state != TaskState.WAITING_APPROVAL || task.control != TaskControl.RUN ||
            step?.state != StepState.WAITING_APPROVAL || approval?.state != ApprovalState.PENDING ||
            approval.stepId != step.id || approval.subjectHash != command.subjectHash || approval.processSession != session
        ) return reject(task, command, CommandCode.APPROVAL_NOT_CURRENT)

        if (!policy().accepts(task, step) || !matchesApproval(task, step, approval)) {
            dao.staleApprovals(task.id)
            dao.updateStep(step.copy(state = StepState.READY))
            val blocked = task.copy(state = TaskState.BLOCKED, control = TaskControl.PAUSE, blockedReason = TaskBlock.POLICY_CHANGED)
            return resolve(blocked, command, CommandCode.POLICY_CHANGED)
        }
        if (approval.isExpired(clock)) {
            dao.updateApproval(approval.copy(state = ApprovalState.EXPIRED))
            return resolve(task, command, CommandCode.APPROVAL_EXPIRED)
        }
        val allow = command.kind == CommandKind.APPROVE
        dao.updateApproval(approval.copy(
            state = if (allow) ApprovalState.APPROVED else ApprovalState.DENIED,
            decidedAtEpochMs = clock.epochMs(), decisionActor = LOCAL_ACTOR,
        ))
        if (allow) {
            dao.updateStep(step.copy(state = StepState.READY))
            return resolve(task.copy(state = TaskState.QUEUED), command, shouldRun = true)
        }
        dao.staleApprovals(task.id)
        return resolve(settle(task.copy(control = TaskControl.CANCEL)), command)
    }

    private suspend fun stop(task: AgentTask, step: TaskStep?, command: TaskCommand): Receipt {
        val cancel = command.kind == CommandKind.CANCEL
        if (if (cancel) !task.canCancel() else !task.canPause()) return reject(task, command, CommandCode.NOT_ALLOWED)
        dao.staleApprovals(task.id)
        if (step != null) {
            val attempt = step.activeAttemptId?.let { dao.attempt(it) }
            when {
                attempt?.state == AttemptState.CLAIMED -> release(step, attempt, AttemptState.ABANDONED)
                step.state == StepState.WAITING_APPROVAL -> dao.updateStep(step.copy(state = StepState.READY))
            }
        }
        val requested = task.copy(
            control = if (cancel) TaskControl.CANCEL else TaskControl.PAUSE,
            blockedReason = if (cancel) null else TaskBlock.USER_PAUSED,
        )
        return resolve(settle(requested), command)
    }

    private suspend fun resume(task: AgentTask, step: TaskStep?, command: TaskCommand): Receipt {
        if (step == null || task.control == TaskControl.CANCEL) return reject(task, command, CommandCode.NOT_ALLOWED)
        if (task.state == TaskState.WAITING_APPROVAL && step.state == StepState.WAITING_APPROVAL) {
            val approval = dao.openApproval(step.id)
            if (approval != null && !approval.isExpired(clock)) return reject(task, command, CommandCode.NOT_ALLOWED)
            approval?.let { dao.updateApproval(it.copy(state = ApprovalState.EXPIRED)) }
        } else if (!task.canResume() || step.state !in setOf(StepState.READY, StepState.WAITING_APPROVAL)) {
            return reject(task, command, CommandCode.NOT_ALLOWED)
        }
        return queue(task, step, command)
    }

    private suspend fun queue(task: AgentTask, step: TaskStep, command: TaskCommand): Receipt {
        dao.staleApprovals(task.id)
        dao.updateStep(step.copy(state = StepState.READY, retryable = false))
        return resolve(task.copy(state = TaskState.QUEUED, control = TaskControl.RUN, blockedReason = null), command,
            shouldRun = true)
    }

    suspend fun claimNext(taskId: String, runVersion: Long, foreground: () -> Boolean): Claim? = database.withTransaction {
        val task = dao.task(taskId) ?: return@withTransaction null
        if (task.state != TaskState.QUEUED || task.control != TaskControl.RUN || task.runVersion != runVersion) {
            return@withTransaction null
        }
        val step = nextStep(task.id)?.takeIf { it.state == StepState.READY } ?: return@withTransaction null
        if (!foreground()) {
            pause(task, TaskBlock.FOREGROUND_REQUIRED)
            return@withTransaction null
        }
        if (!policy().accepts(task, step)) {
            pause(task, TaskBlock.POLICY_CHANGED)
            return@withTransaction null
        }
        if (step.descriptor.requiresApproval && currentApproval(task, step) == null) {
            requestApproval(task, step)
            return@withTransaction null
        }
        val claim = Claim(task.id, step.id, newTaskId(), step.fence + 1, session)
        if (dao.claim(step.id, task.id, claim.attemptId, step.fence, task.version) != 1) return@withTransaction null
        dao.insertAttempt(TaskAttempt(
            claim.attemptId, step.id, claim.fence, session, step.operationKey, AttemptState.CLAIMED, clock.epochMs(),
        ))
        dao.saveTask(task.copy(state = TaskState.RUNNING), clock.epochMs(), "step.claimed", claim.attemptId)
        claim
    }

    // The runner holds the provider lock before entering this final, short transaction.
    suspend fun markDispatched(claim: Claim, foreground: () -> Boolean): DispatchPermit? = database.withTransaction {
        val (task, step, attempt) = owned(claim, AttemptState.CLAIMED) ?: return@withTransaction null
        val block = when {
            !foreground() -> TaskBlock.FOREGROUND_REQUIRED
            !policy().accepts(task, step) -> TaskBlock.POLICY_CHANGED
            else -> null
        }
        if (task.control != TaskControl.RUN || block != null) {
            release(step, attempt, AttemptState.ABANDONED)
            if (task.control == TaskControl.RUN && block != null) pause(task, block)
            else dao.saveTask(settle(task), clock.epochMs(), "step.abandoned", attempt.id)
            return@withTransaction null
        }
        val consumed = if (step.descriptor.requiresApproval) {
            val approval = currentApproval(task, step)
            if (approval == null) {
                release(step, attempt, AttemptState.ABANDONED)
                requestApproval(task, step)
                return@withTransaction null
            }
            approval.copy(state = ApprovalState.CONSUMED, consumedByAttemptId = attempt.id).also { dao.updateApproval(it) }
        } else null
        val now = clock.epochMs()
        dao.updateAttempt(attempt.copy(state = AttemptState.DISPATCHED, dispatchedAtEpochMs = now))
        val saved = dao.saveTask(task, now, "step.dispatched", attempt.id)
        DispatchPermit(saved, step, consumed)
    }

    // Synchronous and bounded. This also covers a delay switching to the provider dispatcher.
    fun entryBlock(permit: DispatchPermit): EntryBlock? = when {
        !policy().accepts(permit.task, permit.step) -> EntryBlock.POLICY_CHANGED
        permit.approval?.isExpired(clock) == true -> EntryBlock.APPROVAL_EXPIRED
        else -> null
    }

    suspend fun finish(claim: Claim, outcome: StepOutcome): Boolean = database.withTransaction {
        val (task, step, attempt) = owned(claim, AttemptState.DISPATCHED) ?: return@withTransaction false
        val now = clock.epochMs()
        if (outcome is StepOutcome.NotApplied && outcome.reason == StepError.CALENDAR_PERMISSION_REQUIRED) {
            release(step, attempt, AttemptState.NOT_APPLIED, outcome.reason.name)
            pause(task, TaskBlock.CALENDAR_PERMISSION_REQUIRED)
            return@withTransaction true
        }
        val result = when (outcome) {
            is StepOutcome.Success -> {
                require(outcome.text.toByteArray(Charsets.UTF_8).size <= MAX_TASK_RESULT_BYTES)
                dao.updateStep(step.copy(state = StepState.SUCCEEDED, activeAttemptId = null, outputText = outcome.text))
                attempt.copy(state = AttemptState.SUCCEEDED, receiptId = outcome.receiptId)
            }
            is StepOutcome.NotApplied -> {
                dao.updateStep(step.copy(state = StepState.FAILED, activeAttemptId = null,
                    retryable = outcome.retryable && dao.dispatchCount(step.id) < MAX_DISPATCHES))
                attempt.copy(state = AttemptState.NOT_APPLIED, resultCode = outcome.reason.name)
            }
            is StepOutcome.Uncertain -> {
                val readOnly = step.descriptor.effect == EffectKind.READ_ONLY
                dao.updateStep(step.copy(state = if (readOnly) StepState.FAILED else StepState.UNKNOWN,
                    activeAttemptId = null, retryable = readOnly && dao.dispatchCount(step.id) < MAX_DISPATCHES))
                attempt.copy(state = AttemptState.UNKNOWN, resultCode = outcome.reason.name)
            }
        }
        dao.updateAttempt(result.copy(finishedAtEpochMs = now))
        dao.saveTask(settle(task), now, "step.finished", "${attempt.id} ${result.state}")
        true
    }

    // The live runner declined to enter the provider after a committed dispatch marker.
    suspend fun declineBeforeProvider(claim: Claim, reason: EntryBlock): Unit = database.withTransaction {
        val (task, step, attempt) = owned(claim, AttemptState.DISPATCHED) ?: return@withTransaction
        release(step, attempt, AttemptState.NOT_APPLIED, reason.name)
        dao.recordEvent(task, clock.epochMs(), "step.not_entered", "${attempt.id} ${reason.name}")
        when (reason) {
            EntryBlock.FOREGROUND_LOST -> pause(task, TaskBlock.FOREGROUND_REQUIRED)
            EntryBlock.POLICY_CHANGED -> pause(task, TaskBlock.POLICY_CHANGED)
            EntryBlock.APPROVAL_EXPIRED -> {
                if (task.control == TaskControl.RUN) requestApproval(task, step)
                else dao.saveTask(settle(task), clock.epochMs(), "task.stopped", reason.name)
            }
        }
    }

    suspend fun interrupt(claim: Claim) = database.withTransaction {
        val (task, step, attempt) = owned(claim) ?: return@withTransaction
        recoverAttempt(step, attempt)
        pause(task, TaskBlock.RECOVERY_REQUIRED)
    }

    suspend fun recoverPreviousProcess() = database.withTransaction {
        dao.staleApprovalsFromOtherSessions(session)
        for (task in dao.tasksToRecover()) {
            val step = nextStep(task.id)
            val attempt = step?.activeAttemptId?.let { dao.attempt(it) }
            if (attempt?.ownerSession == session) continue
            if (step != null && attempt != null) recoverAttempt(step, attempt)
            else if (step?.state == StepState.WAITING_APPROVAL) dao.updateStep(step.copy(state = StepState.READY))
            pause(task, TaskBlock.RECOVERY_REQUIRED)
        }
    }

    suspend fun unpublishedTaskIds() = dao.unpublishedTaskIds()

    suspend fun publishFinal(taskId: String): Unit = database.withTransaction {
        val task = dao.task(taskId) ?: return@withTransaction
        val chatId = task.chatId ?: return@withTransaction
        if (task.state != TaskState.COMPLETED || task.finalMessageId != null) return@withTransaction
        val now = clock.epochMs()
        if (database.chatDao().getChatById(chatId) == null) {
            dao.saveTask(task.copy(chatId = null), now, "task.chat_detached", "CHAT_MISSING")
            return@withTransaction
        }
        val steps = dao.steps(task.id)
        val result = steps.mapNotNull { it.outputText }.joinToString("\n\n")
        // Any result containing local calendar data must stay out of model history,
        // even when the calendar is only one step of a compound read-only task.
        val id = if (steps.any { it.descriptor.capabilityId == TaskCapability.CALENDAR_WEEK.id }) {
            val local = calendarTaskResultMessage(chatId, result, now)
            ChatRepository(database).insertAssistantMessageAndAutoTitleAndReturnId(
                if (steps.size == 1) local else local.copy(message = "Googleカレンダーの予定と端末内の推論状態を確認しました。"),
            )
        } else database.messageDao().insertMessageAndReturnId(Message(
            chatId = chatId, message = "${task.title}：${steps.size} 手順が完了しました。\n\n$result",
            isSendbyMe = false, localSourceSummary = "lami_task_result_v1:${task.id}",
            createdAtEpochMs = now, updatedAtEpochMs = now,
        ))
        check(id in 1..Int.MAX_VALUE.toLong())
        dao.saveTask(task.copy(finalMessageId = id.toInt()), now, "task.result_published")
    }

    private suspend fun currentApproval(task: AgentTask, step: TaskStep) = dao.openApproval(step.id)?.takeIf {
        it.state == ApprovalState.APPROVED && matchesApproval(task, step, it) && !it.isExpired(clock)
    }

    private fun matchesApproval(task: AgentTask, step: TaskStep, approval: TaskApproval) =
        approval.stepId == step.id && approval.subjectHash == step.subjectHash && approval.reviewText == step.descriptor.reviewText &&
            approval.planRevision == task.planRevision && approval.processSession == session

    private suspend fun requestApproval(task: AgentTask, step: TaskStep) {
        dao.openApproval(step.id)?.takeIf { it.processSession == session && it.isExpired(clock) }?.let {
            dao.updateApproval(it.copy(state = ApprovalState.EXPIRED))
        }
        dao.staleApprovals(task.id)
        val now = clock.epochMs()
        dao.insertApproval(TaskApproval(
            newTaskId(), step.id, step.subjectHash, task.planRevision, session, step.descriptor.reviewText, ApprovalState.PENDING,
            now, now + APPROVAL_TTL_MS, clock.elapsedMs() + APPROVAL_TTL_MS,
        ))
        dao.updateStep(step.copy(state = StepState.WAITING_APPROVAL, activeAttemptId = null))
        dao.saveTask(task.copy(state = TaskState.WAITING_APPROVAL, blockedReason = null), now, "approval.requested", step.id)
    }

    private suspend fun pause(task: AgentTask, reason: TaskBlock) {
        dao.staleApprovals(task.id)
        val stopped = if (task.control == TaskControl.RUN) task.copy(control = TaskControl.PAUSE, blockedReason = reason) else task
        dao.saveTask(settle(stopped), clock.epochMs(), "task.stopped", reason.name)
    }

    private suspend fun settle(task: AgentTask): AgentTask {
        val steps = dao.steps(task.id)
        if (steps.any { it.state == StepState.RUNNING }) return task.copy(state = TaskState.RUNNING)
        if (steps.all { it.state == StepState.SUCCEEDED }) {
            return task.copy(state = TaskState.COMPLETED, control = TaskControl.RUN, blockedReason = null)
        }
        val unknown = steps.any { it.state == StepState.UNKNOWN }
        if (task.control == TaskControl.CANCEL) {
            for (step in steps.filter { it.state !in setOf(StepState.SUCCEEDED, StepState.UNKNOWN, StepState.CANCELLED) }) {
                dao.updateStep(step.copy(state = StepState.CANCELLED, retryable = false))
            }
        }
        return when {
            unknown -> task.copy(state = TaskState.BLOCKED, blockedReason = TaskBlock.OUTCOME_UNKNOWN)
            task.control == TaskControl.CANCEL -> task.copy(state = TaskState.CANCELLED, blockedReason = null)
            steps.any { it.state == StepState.FAILED } -> task.copy(state = TaskState.FAILED, blockedReason = null)
            task.control == TaskControl.PAUSE -> task.copy(state = TaskState.BLOCKED)
            else -> task.copy(state = TaskState.QUEUED, blockedReason = null)
        }
    }

    private suspend fun release(step: TaskStep, attempt: TaskAttempt, state: AttemptState, resultCode: String? = null) {
        dao.updateAttempt(attempt.copy(state = state, finishedAtEpochMs = clock.epochMs(), resultCode = resultCode))
        val uncertainWrite = state == AttemptState.UNKNOWN && step.descriptor.effect == EffectKind.WRITE
        dao.updateStep(step.copy(state = if (uncertainWrite) StepState.UNKNOWN else StepState.READY, activeAttemptId = null))
    }

    private suspend fun recoverAttempt(step: TaskStep, attempt: TaskAttempt) {
        val state = if (attempt.state == AttemptState.CLAIMED) AttemptState.ABANDONED else AttemptState.UNKNOWN
        release(step, attempt, state, StepError.INTERRUPTED.name)
    }

    private suspend fun nextStep(taskId: String) = dao.steps(taskId).firstOrNull { it.state != StepState.SUCCEEDED }

    private data class Active(val task: AgentTask, val step: TaskStep, val attempt: TaskAttempt)

    private suspend fun owned(claim: Claim, phase: AttemptState? = null): Active? {
        if (claim.ownerSession != session) return null
        val task = dao.task(claim.taskId)?.takeIf { it.state == TaskState.RUNNING } ?: return null
        val step = dao.step(claim.stepId)?.takeIf {
            it.taskId == task.id && it.state == StepState.RUNNING && it.activeAttemptId == claim.attemptId && it.fence == claim.fence
        } ?: return null
        val attempt = dao.attempt(claim.attemptId)?.takeIf {
            it.stepId == step.id && it.fence == claim.fence && it.ownerSession == session && it.operationKey == step.operationKey &&
                it.state in setOf(AttemptState.CLAIMED, AttemptState.DISPATCHED) && (phase == null || it.state == phase)
        } ?: return null
        return Active(task, step, attempt)
    }

    private suspend fun reject(task: AgentTask?, command: TaskCommand, code: CommandCode): Receipt {
        dao.recordEvent(task, clock.epochMs(), "command.rejected", code.name, command, code)
        return Receipt(CommandResult(code, task?.version ?: -1))
    }

    private suspend fun resolve(
        task: AgentTask, command: TaskCommand, code: CommandCode = CommandCode.ACCEPTED, shouldRun: Boolean = false,
    ): Receipt {
        val next = if (shouldRun) task.copy(runVersion = task.version + 1) else task
        val saved = dao.saveTask(next, clock.epochMs(), "command.${command.kind.name.lowercase()}", code.name, command, code)
        return Receipt(CommandResult(code, saved.version), shouldRun)
    }

    companion object {
        private const val LOCAL_ACTOR = "local-user-ui"
        private const val APPROVAL_TTL_MS = 60_000L
        private const val MAX_DISPATCHES = 3
        private const val HISTORY_AGE_MS = 7 * 24 * 60 * 60 * 1_000L
        private const val HISTORY_REFRESH_MS = 60_000L
    }
}
