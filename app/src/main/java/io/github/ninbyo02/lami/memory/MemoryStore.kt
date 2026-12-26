package io.github.ninbyo02.lami.memory

/**
 * Bounded, typed Primary Store port. A store belongs to exactly one Memory Manager subtype
 * and an exclusive manager owner. Implementations must return a detached complete snapshot,
 * replace atomically or throw, and never expose a partially committed snapshot.
 *
 * This is not a universal database/query API. Unbounded memory needs a separate record/transaction
 * contract; derived search indexes do not implement this port and cannot authorize or commit.
 * Android adapters must preserve app-private storage, encryption and backup exclusion.
 */
internal interface MemoryStore<Record> {
    fun read(): List<Record>
    fun replace(records: List<Record>)
}

/** Single local profile, maximum 64 encrypted personal-intent records. */
internal interface IntentMemoryStore : MemoryStore<IntentMemoryRecord>

/** Validate the canonical subtype independently of the selected persistence adapter. */
internal fun isValidIntentMemoryRecord(record: IntentMemoryRecord): Boolean =
    record.id.isNotBlank() && record.profileId == INTENT_MEMORY_LOCAL_PROFILE &&
        record.version == 1 && validateIntentCandidate(record.candidate) &&
        record.createdAt > 0 && record.expiresAt > record.createdAt &&
        record.expiresAt - record.createdAt <= INTENT_MEMORY_TTL_MS

internal fun requireValidIntentMemorySnapshot(records: List<IntentMemoryRecord>) {
    require(records.size <= INTENT_MEMORY_MAX)
    require(records.all(::isValidIntentMemoryRecord))
    require(records.map { it.id }.toSet().size == records.size)
    require(records.map { Triple(it.profileId, it.candidate.kind, it.candidate.expression) }.toSet().size == records.size)
}
