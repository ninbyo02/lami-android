package io.github.ninbyo02.lami.task

import io.github.ninbyo02.lami.BuildConfig

/** CM-01: untrusted compiler output cannot supply descriptors, arguments or authorization. */
internal object CodeModePlan {
    const val MAX_SOURCE_LENGTH = 4096
    const val SAMPLE_SOURCE = "export default plan([lami.runtimeStatus()]);"

    fun fromCompilerOutput(capabilityIds: List<String>): TaskPlan {
        check(BuildConfig.DEBUG) { "Code Mode is available only in debug builds." }
        return diagnosticPlan(capabilityIds)
    }

    // CM-04 early expansion: only the pre-existing harmless, approval-bound demo.
    fun fromSandboxOutput(capabilityIds: List<String>, sourceDigest: String): TaskPlan {
        check(BuildConfig.DEBUG)
        require(capabilityIds.size in 1..3)
        val steps = capabilityIds.map { id ->
            when (id) {
                TaskCapability.RUNTIME_STATUS.id -> TaskCapability.RUNTIME_STATUS
                TaskCapability.CONFIRMED_NOOP.id -> TaskCapability.CONFIRMED_NOOP
                else -> error("Code Mode capability is not allowed.")
            }
        }
        return TaskPlan("Code Mode: 隔離プラン", steps, codeModeSourceDigest = sourceDigest)
    }

    internal fun diagnosticPlan(capabilityIds: List<String>): TaskPlan {
        require(capabilityIds.size in 1..3) { "Code Mode supports 1–3 steps." }
        val steps = capabilityIds.map { id ->
            require(id == TaskCapability.RUNTIME_STATUS.id) { "Code Mode capability is not allowed." }
            TaskCapability.RUNTIME_STATUS
        }
        return TaskPlan("Code Mode: 端末診断", steps)
    }
}
