package io.github.ninbyo02.lami.task

import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Relation
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID

enum class TaskState { QUEUED, RUNNING, WAITING_APPROVAL, BLOCKED, FAILED, COMPLETED, CANCELLED }
enum class StepState { READY, WAITING_APPROVAL, RUNNING, SUCCEEDED, FAILED, UNKNOWN, CANCELLED }
enum class AttemptState { CLAIMED, DISPATCHED, SUCCEEDED, NOT_APPLIED, UNKNOWN, ABANDONED }
enum class ApprovalState { PENDING, APPROVED, DENIED, EXPIRED, STALE, CONSUMED }
enum class TaskControl { RUN, PAUSE, CANCEL }
enum class TaskBlock { USER_PAUSED, FOREGROUND_REQUIRED, RECOVERY_REQUIRED, POLICY_CHANGED, OUTCOME_UNKNOWN, CALENDAR_PERMISSION_REQUIRED }
enum class EffectKind { READ_ONLY, WRITE }

@Entity(tableName = "task_project")
data class TaskProject(@PrimaryKey val id: String, val title: String)

@Entity(
    tableName = "agent_task",
    foreignKeys = [ForeignKey(TaskProject::class, ["id"], ["projectId"], onDelete = ForeignKey.SET_NULL)],
    indices = [Index(value = ["originKey"], unique = true), Index("chatId"), Index("projectId")],
)
data class AgentTask(
    @PrimaryKey val id: String,
    val originKey: String,
    val planDigest: String,
    // A logical link. The chat DAO deliberately uses REPLACE for chat rows.
    val chatId: Int?,
    val title: String,
    val profileId: String,
    val policyRevision: Long,
    val planRevision: Long,
    val state: TaskState,
    val blockedReason: TaskBlock?,
    val control: TaskControl,
    val version: Long,
    val runVersion: Long,
    val finalMessageId: Int?,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val projectId: String? = null,
)

@Entity(
    tableName = "task_step",
    foreignKeys = [ForeignKey(AgentTask::class, ["id"], ["taskId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["taskId", "ordinal"], unique = true), Index(value = ["operationKey"], unique = true)],
)
data class TaskStep(
    @PrimaryKey val id: String,
    val taskId: String,
    val ordinal: Int,
    @Embedded val descriptor: TaskDescriptor,
    val operationKey: String,
    val subjectHash: String,
    val state: StepState = StepState.READY,
    val fence: Long = 0,
    val activeAttemptId: String? = null,
    val outputText: String? = null,
    val retryable: Boolean = false,
)

data class TaskDescriptor(
    val capabilityId: String,
    val providerId: String,
    val providerRevision: String,
    val principalRef: String,
    val targetRevision: String,
    val destinationLabel: String,
    val inputSchemaVersion: Int,
    val inputJson: String,
    val reviewText: String,
    val effect: EffectKind,
    val requiresApproval: Boolean,
    val timeoutMs: Long,
) {
    internal fun fingerprint() = hashFields(
        "capability-v1", capabilityId, providerId, providerRevision, principalRef, targetRevision,
        destinationLabel, inputSchemaVersion.toString(), inputJson, reviewText, effect.name,
        requiresApproval.toString(), timeoutMs.toString(),
    )
}

@Entity(
    tableName = "task_attempt",
    foreignKeys = [ForeignKey(TaskStep::class, ["id"], ["stepId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["stepId", "fence"], unique = true)],
)
data class TaskAttempt(
    @PrimaryKey val id: String,
    val stepId: String,
    val fence: Long,
    val ownerSession: String,
    val operationKey: String,
    val state: AttemptState,
    val startedAtEpochMs: Long,
    val dispatchedAtEpochMs: Long? = null,
    val finishedAtEpochMs: Long? = null,
    val receiptId: String? = null,
    val resultCode: String? = null,
)

@Entity(
    tableName = "task_approval",
    foreignKeys = [ForeignKey(TaskStep::class, ["id"], ["stepId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("stepId")],
)
data class TaskApproval(
    @PrimaryKey val id: String,
    val stepId: String,
    val subjectHash: String,
    val planRevision: Long,
    val processSession: String,
    val reviewText: String,
    val state: ApprovalState,
    val requestedAtEpochMs: Long,
    val expiresAtEpochMs: Long,
    val expiresAtElapsedMs: Long,
    val decidedAtEpochMs: Long? = null,
    val decisionActor: String? = null,
    val consumedByAttemptId: String? = null,
)

@Entity(
    tableName = "task_event",
    foreignKeys = [ForeignKey(AgentTask::class, ["id"], ["taskId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["taskId", "sequence"], unique = true), Index(value = ["commandId"], unique = true)],
)
data class TaskEvent(
    @PrimaryKey val id: String,
    // Commands for absent or deleted tasks still reserve their IDs and receipts.
    val taskId: String?,
    val sequence: Long?,
    val kind: String,
    val summary: String,
    val occurredAtEpochMs: Long,
    val commandId: String? = null,
    val commandFingerprint: String? = null,
    val commandResult: String? = null,
    val taskVersionAfter: Long,
)

data class TaskSnapshot(
    @Embedded val task: AgentTask,
    @Relation(entity = TaskStep::class, parentColumn = "id", entityColumn = "taskId")
    val steps: List<TaskStepSnapshot>,
    @Relation(parentColumn = "projectId", entityColumn = "id")
    val project: TaskProject? = null,
) {
    internal val currentStep get() = steps.filter { it.step.state != StepState.SUCCEEDED }.minByOrNull { it.step.ordinal }
}

data class TaskStepSnapshot(
    @Embedded val step: TaskStep,
    @Relation(parentColumn = "id", entityColumn = "stepId") val approvals: List<TaskApproval>,
)

internal fun AgentTask.canPause() = control == TaskControl.RUN &&
    state in setOf(TaskState.QUEUED, TaskState.RUNNING, TaskState.WAITING_APPROVAL)

internal fun AgentTask.canCancel() = control != TaskControl.CANCEL &&
    state !in setOf(TaskState.COMPLETED, TaskState.CANCELLED)

internal fun AgentTask.canDelete() = state == TaskState.CANCELLED ||
    (state == TaskState.COMPLETED && (chatId == null || finalMessageId != null))

internal fun AgentTask.canResume() = control != TaskControl.CANCEL &&
    state == TaskState.BLOCKED && blockedReason in setOf(
        TaskBlock.USER_PAUSED, TaskBlock.FOREGROUND_REQUIRED, TaskBlock.RECOVERY_REQUIRED,
        TaskBlock.CALENDAR_PERMISSION_REQUIRED,
    )

internal fun AgentTask.canRetry(step: TaskStep?) = state == TaskState.FAILED &&
    control != TaskControl.CANCEL && step?.state == StepState.FAILED && step.retryable

internal interface TaskClock {
    fun epochMs(): Long
    fun elapsedMs(): Long
}

internal fun TaskApproval.isExpired(clock: TaskClock): Boolean {
    val now = clock.epochMs()
    return now < requestedAtEpochMs || now >= expiresAtEpochMs || clock.elapsedMs() >= expiresAtElapsedMs
}

internal data class Claim(
    val taskId: String,
    val stepId: String,
    val attemptId: String,
    val fence: Long,
    val ownerSession: String,
)

internal data class DispatchPermit(val task: AgentTask, val step: TaskStep, val approval: TaskApproval?)

internal enum class EntryBlock { FOREGROUND_LOST, POLICY_CHANGED, APPROVAL_EXPIRED }

internal enum class CommandKind { PAUSE, RESUME, CANCEL, RETRY, APPROVE, REJECT, DELETE }
internal enum class CommandCode {
    ACCEPTED, NOT_FOUND, ID_CONFLICT, STALE_VERSION, NOT_ALLOWED, APPROVAL_NOT_CURRENT, APPROVAL_EXPIRED, POLICY_CHANGED,
}

internal data class TaskCommand(
    val id: String,
    val taskId: String,
    val expectedVersion: Long,
    val kind: CommandKind,
    val approvalId: String? = null,
    val subjectHash: String? = null,
    val deleteChatResult: Boolean = false,
) {
    fun fingerprint(): String {
        // Preserve fingerprints for commands that already have stored receipts.
        val deleteOptions = if (kind == CommandKind.DELETE) arrayOf(deleteChatResult.toString()) else emptyArray()
        return hashFields(
            "command-v1", taskId, expectedVersion.toString(), kind.name,
            approvalId?.let { "1$it" } ?: "0", subjectHash?.let { "1$it" } ?: "0",
            *deleteOptions,
        )
    }
}

internal data class CommandResult(val code: CommandCode, val version: Long) {
    val accepted get() = code == CommandCode.ACCEPTED
}

internal sealed interface StepOutcome {
    data class Success(val text: String, val receiptId: String? = null) : StepOutcome
    data class NotApplied(val reason: StepError, val retryable: Boolean) : StepOutcome
    data class Uncertain(val reason: StepError) : StepOutcome
}

internal enum class StepError { PROVIDER_ERROR, TIMEOUT, INTERRUPTED, POLICY_CHANGED, CALENDAR_PERMISSION_REQUIRED }

internal const val MAX_TASK_RESULT_BYTES = 4096

// Length-prefix fields before hashing so text and field boundaries stay unambiguous.
internal fun hashFields(vararg fields: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val length = ByteBuffer.allocate(Int.SIZE_BYTES)
    for (field in fields) {
        val bytes = field.toByteArray(Charsets.UTF_8)
        length.putInt(0, bytes.size)
        digest.update(length.array())
        digest.update(bytes)
    }
    return digest.digest().joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
}

internal fun approvalSubject(task: AgentTask, step: TaskStep) = hashFields(
    "task-subject-v1", task.id, task.planDigest, task.planRevision.toString(), task.profileId,
    task.policyRevision.toString(), step.id, step.ordinal.toString(), step.operationKey, step.descriptor.fingerprint(),
)

internal fun newTaskId(): String = UUID.randomUUID().toString()
