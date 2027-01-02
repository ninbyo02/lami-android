package io.github.ninbyo02.lami.memory.core

data class GeneralMemoryDraft(val title: String, val content: String)
enum class GeneralMemoryLifecycle { ACTIVE, ARCHIVED }
data class GeneralMemoryRecord(
    val id: String,
    val profileId: String,
    val revision: Long,
    val title: String,
    val content: String,
    val createdAt: Long,
    val confirmedAt: Long,
    val expiresAt: Long,
    val lifecycle: GeneralMemoryLifecycle = GeneralMemoryLifecycle.ACTIVE,
) {
    // Fixed axes in this first slice, not inferred from free text or retrieval scores.
    val domain get() = "PERSONAL"
    val layer get() = "GROWING"
    val approval get() = "APPROVED"
    val quality get() = "OBSERVED"
    val source get() = "USER_DIRECT"
    val evidence get() = "USER_CONFIRMATION"
    val sensitivity get() = "PERSONAL"
    val schemaVersion get() = 1
    fun usable(now: Long) = lifecycle == GeneralMemoryLifecycle.ACTIVE && now in confirmedAt until expiresAt
}
