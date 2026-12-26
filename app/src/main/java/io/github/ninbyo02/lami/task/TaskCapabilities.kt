package io.github.ninbyo02.lami.task

import io.github.ninbyo02.lami.skills.calendar.CalendarQuery
import java.util.Collections

internal enum class TaskCapability(
    val id: String,
    val title: String,
    private val providerId: String,
    private val targetRevision: String,
    private val destination: String,
    private val review: String,
    private val effect: EffectKind,
) {
    RUNTIME_STATUS(
        "local.runtime.status", "端末内の状態確認", "local.diagnostics", "runtime-settings/v1",
        "この端末の LAMI 設定", "この端末で選択中の推論先、実行バックエンド、モデル設定の有無を読み取ります。",
        EffectKind.READ_ONLY,
    ),
    CONFIRMED_NOOP(
        "local.demo.confirmed-noop", "承認付き模擬操作", "local.demo", "confirmed-noop/v1",
        "この端末の LAMI デモ", "承認を記録する模擬操作です。家電・予定・ファイルへの変更や外部送信は発生しません。",
        EffectKind.WRITE,
    ),
    CALENDAR_WEEK(
        "local.calendar.week", "今週の予定を確認", "local.calendar", "calendar-week/v1",
        "端末の Google カレンダー", "指定した週に端末へ同期された Google カレンダーの予定を読み取ります。",
        EffectKind.READ_ONLY,
    );

    fun descriptor(policy: TaskPolicy, query: CalendarQuery? = null) = TaskDescriptor(
        capabilityId = id, providerId = providerId, providerRevision = PROVIDER_REVISION, principalRef = PRINCIPAL,
        targetRevision = targetRevision, destinationLabel = destination,
        inputSchemaVersion = INPUT_SCHEMA_VERSION,
        inputJson = if (this == CALENDAR_WEEK) requireNotNull(query).toTaskInput() else EMPTY_INPUT,
        reviewText = review,
        effect = effect, requiresApproval = needsApproval(policy), timeoutMs = TIMEOUT_MS,
    )

    private fun needsApproval(policy: TaskPolicy) = when (this) {
        RUNTIME_STATUS -> policy.requireStatusApproval
        CONFIRMED_NOOP -> true
        CALENDAR_WEEK -> false
    }

    companion object {
        private const val PRINCIPAL = "lami-local-app"
        private const val PROVIDER_REVISION = "1"
        private const val INPUT_SCHEMA_VERSION = 1
        private const val TIMEOUT_MS = 10_000L
        private const val EMPTY_INPUT = "{}"

        fun fromId(id: String) = entries.firstOrNull { it.id == id }
    }
}

internal data class TaskPolicy(
    val profileId: String = "local",
    val revision: Long = 1,
    val requireStatusApproval: Boolean = false,
) {
    fun accepts(task: AgentTask, step: TaskStep): Boolean {
        if (task.profileId != profileId || task.policyRevision != revision ||
            approvalSubject(task, step) != step.subjectHash
        ) return false
        val capability = TaskCapability.fromId(step.descriptor.capabilityId) ?: return false
        val query = if (capability == TaskCapability.CALENDAR_WEEK) {
            calendarTaskQuery(step.descriptor.inputJson) ?: return false
        } else null
        return capability.descriptor(this, query) == step.descriptor
    }
}

internal class TaskPlan(
    val title: String,
    steps: List<TaskCapability>,
    val calendarRequest: CalendarTaskRequest? = null,
    private val codeModeSourceDigest: String? = null,
) {
    val steps: List<TaskCapability> = Collections.unmodifiableList(steps.toList())

    init {
        require(title.isNotBlank() && title.length <= 100)
        require(this.steps.size in 1..3)
        require(codeModeSourceDigest == null || Regex("[0-9a-f]{64}").matches(codeModeSourceDigest))
        require(if (calendarRequest == null) TaskCapability.CALENDAR_WEEK !in this.steps
            else this.steps == listOf(TaskCapability.CALENDAR_WEEK) && calendarRequest.prompt.length in 1..12_000)
    }

    fun descriptors(policy: TaskPolicy) = steps.map { it.descriptor(policy, calendarRequest?.query) }

    fun fingerprint(chatId: Int?, policy: TaskPolicy, descriptors: List<TaskDescriptor>) = hashFields(
        "plan-v1", title, chatId?.toString().orEmpty(), policy.profileId, policy.revision.toString(),
        policy.requireStatusApproval.toString(),
        *(descriptors.map { it.fingerprint() } + listOfNotNull(calendarRequest?.prompt) +
            listOfNotNull(codeModeSourceDigest?.let { "code-mode-source-v1:$it" })).toTypedArray(),
    )

    companion object {
        val status = TaskPlan("端末内の状態確認", listOf(TaskCapability.RUNTIME_STATUS))
        val demo = TaskPlan("状態確認と承認デモ", listOf(TaskCapability.RUNTIME_STATUS, TaskCapability.CONFIRMED_NOOP))
    }
}
