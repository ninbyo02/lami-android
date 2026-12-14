package io.github.ninbyo02.lami.task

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
    );

    fun descriptor(policy: TaskPolicy) = TaskDescriptor(
        capabilityId = id, providerId = providerId, providerRevision = PROVIDER_REVISION, principalRef = PRINCIPAL,
        targetRevision = targetRevision, destinationLabel = destination,
        inputSchemaVersion = INPUT_SCHEMA_VERSION, inputJson = EMPTY_INPUT, reviewText = review,
        effect = effect, requiresApproval = needsApproval(policy), timeoutMs = TIMEOUT_MS,
    )

    private fun needsApproval(policy: TaskPolicy) = when (this) {
        RUNTIME_STATUS -> policy.requireStatusApproval
        CONFIRMED_NOOP -> true
    }

    companion object {
        private const val PRINCIPAL = "lami-local-app"
        private const val PROVIDER_REVISION = "1"
        private const val INPUT_SCHEMA_VERSION = 1
        private const val TIMEOUT_MS = 10_000L
        // Both registered capabilities take no arguments. Only this encoding is accepted.
        private const val EMPTY_INPUT = "{}"

        fun fromId(id: String) = entries.firstOrNull { it.id == id }
    }
}

internal data class TaskPolicy(
    val profileId: String = "local",
    val revision: Long = 1,
    val requireStatusApproval: Boolean = false,
) {
    fun accepts(task: AgentTask, step: TaskStep): Boolean =
        task.profileId == profileId && task.policyRevision == revision &&
            approvalSubject(task, step) == step.subjectHash &&
            TaskCapability.fromId(step.descriptor.capabilityId)?.descriptor(this) == step.descriptor
}

internal class TaskPlan(val title: String, steps: List<TaskCapability>) {
    val steps: List<TaskCapability> = Collections.unmodifiableList(steps.toList())

    init {
        require(title.isNotBlank() && title.length <= 100)
        require(this.steps.size in 1..3)
    }

    fun fingerprint(chatId: Int?, policy: TaskPolicy, descriptors: List<TaskDescriptor>) = hashFields(
        "plan-v1", title, chatId?.toString().orEmpty(), policy.profileId, policy.revision.toString(),
        policy.requireStatusApproval.toString(), *descriptors.map { it.fingerprint() }.toTypedArray(),
    )

    companion object {
        val status = TaskPlan("端末内の状態確認", listOf(TaskCapability.RUNTIME_STATUS))
        val demo = TaskPlan("状態確認と承認デモ", listOf(TaskCapability.RUNTIME_STATUS, TaskCapability.CONFIRMED_NOOP))
    }
}
