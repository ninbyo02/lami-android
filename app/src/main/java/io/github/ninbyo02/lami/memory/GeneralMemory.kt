package io.github.ninbyo02.lami.memory

import java.text.Normalizer
import java.util.Locale
import java.util.UUID

// DB-05a: deliberately bounded, manually approved Personal notes only.
// No Laya intent, device state, instructions/permissions or model-derived records are consumed here.
internal const val GENERAL_MEMORY_MAX = 128
internal const val GENERAL_MEMORY_TTL_MS = 90L * 24 * 60 * 60 * 1000
internal data class GeneralMemoryDraft(val title: String, val content: String)
internal enum class GeneralMemoryLifecycle { ACTIVE, ARCHIVED }
internal data class GeneralMemoryRecord(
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

internal fun generalMemoryDraft(title: String, content: String): GeneralMemoryDraft? {
    val draft = GeneralMemoryDraft(title.trim(), content.trim())
    return draft.takeIf { it.title.length in 1..80 && it.content.length in 1..900 &&
        it.title.none { c -> c.isISOControl() } &&
        it.content.none { c -> c.isISOControl() && c != '\n' && c != '\t' } &&
        !obviousSecret(it.title) && !obviousSecret(it.content) }
}

// Conservative rejection of explicit credential assignments and common credential shapes.
// This is defense in depth, not a general secret classifier; no external disclosure is permitted.
private val credentialAssignment = Regex("""(?i)(?:password|passphrase|api[ _-]?key|access[ _-]?token|refresh[ _-]?token|secret[ _-]?key|パスワード|秘密鍵|認証トークン)\s*[:=：]\s*\S""")
private val credentialShape = Regex("""(?i)(?:-----BEGIN [A-Z ]*PRIVATE KEY-----|\bbearer\s+[A-Z0-9._~+/=-]{12,}|\bsk-[A-Z0-9_-]{20,}|\bghp_[A-Z0-9]{20,}|\bgithub_pat_[A-Z0-9_]{20,}|\bAKIA[A-Z0-9]{16}\b)""")
private fun obviousSecret(text: String): Boolean =
    normalizeMemoryText(text).let { credentialAssignment.containsMatchIn(it) || credentialShape.containsMatchIn(it) }

internal fun validGeneralMemory(record: GeneralMemoryRecord): Boolean =
    runCatching { UUID.fromString(record.id).toString() == record.id }.getOrDefault(false) &&
        record.profileId == INTENT_MEMORY_LOCAL_PROFILE && record.revision > 0 &&
        record.createdAt > 0 && record.confirmedAt >= record.createdAt &&
        record.confirmedAt <= Long.MAX_VALUE - GENERAL_MEMORY_TTL_MS &&
        record.expiresAt == record.confirmedAt + GENERAL_MEMORY_TTL_MS &&
        generalMemoryDraft(record.title, record.content) == GeneralMemoryDraft(record.title, record.content)

internal fun newGeneralMemory(draft: GeneralMemoryDraft, profile: String, now: Long,
    expected: GeneralMemoryRecord? = null): GeneralMemoryRecord? {
    if (profile != INTENT_MEMORY_LOCAL_PROFILE || generalMemoryDraft(draft.title, draft.content) != draft ||
        now <= 0 || now > Long.MAX_VALUE - GENERAL_MEMORY_TTL_MS ||
        (expected != null && (!validGeneralMemory(expected) || expected.profileId != profile ||
            now < expected.confirmedAt || expected.revision == Long.MAX_VALUE))) return null
    return GeneralMemoryRecord(expected?.id ?: UUID.randomUUID().toString(), profile,
        (expected?.revision ?: 0) + 1, draft.title, draft.content, expected?.createdAt ?: now,
        now, now + GENERAL_MEMORY_TTL_MS)
}

/** CRUD/CAS contract, not the bounded intent snapshot port; atomic on comparison AND mutation.
 * One Android local profile today; a future multi-profile adapter must scope every operation.
 * All methods return detached data, throw on corruption and never create a fallback primary.
 */
internal interface GeneralMemoryStore {
    fun read(profile: String): List<GeneralMemoryRecord>
    fun insert(record: GeneralMemoryRecord): Boolean
    fun compareAndSet(expected: GeneralMemoryRecord, replacement: GeneralMemoryRecord?): Boolean
    fun forgetAll(profile: String)
}

internal fun requireGeneralMemoryRecords(profile: String, records: List<GeneralMemoryRecord>) {
    require(profile == INTENT_MEMORY_LOCAL_PROFILE && records.size <= GENERAL_MEMORY_MAX)
    require(records.all { it.profileId == profile && validGeneralMemory(it) })
    require(records.map { it.id }.toSet().size == records.size)
}

internal fun normalizeMemoryText(value: String) =
    Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT)

internal fun matchesGeneralMemory(record: GeneralMemoryRecord, normalizedQuery: String): Boolean =
    normalizeMemoryText(record.title).contains(normalizedQuery) ||
        normalizeMemoryText(record.content).contains(normalizedQuery)

internal data class GeneralMemoryRef(val id: String, val revision: Long)

/** Derived index: receives approved usable records only, emits references, never writes the primary. */
internal fun interface GeneralMemorySearchIndex {
    fun search(records: List<GeneralMemoryRecord>, normalizedQuery: String): List<GeneralMemoryRef>
}

internal object ExactGeneralMemoryIndex : GeneralMemorySearchIndex {
    override fun search(records: List<GeneralMemoryRecord>, normalizedQuery: String) =
        records.filter { matchesGeneralMemory(it, normalizedQuery) }.map { GeneralMemoryRef(it.id, it.revision) }
}

internal sealed interface GeneralMemoryState {
    data object Unavailable : GeneralMemoryState
    data class Ready(val records: List<GeneralMemoryRecord>) : GeneralMemoryState
}
