package io.github.ninbyo02.lami.memory

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

internal sealed interface IntentMemoryState {
    data object Loading : IntentMemoryState
    data object Unavailable : IntentMemoryState
    data class Ready(val records: List<IntentMemoryRecord>) : IntentMemoryState
}
internal enum class MemoryChange { SAVED, CONFLICT, STALE, UNAVAILABLE, INVALID }

/** Memory Manager Lite's first durable subtype. No capture, write or promotion from a model/ASR. */
internal class MemoryManagerLite(
    private val store: IntentMemoryStore,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val mutableState = MutableStateFlow<IntentMemoryState>(IntentMemoryState.Loading)
    val state = mutableState.asStateFlow()

    suspend fun load() = withContext(Dispatchers.IO) {
        synchronized(lock) {
            if (mutableState.value == IntentMemoryState.Loading) readLocked()
        }
    }
    private fun readLocked(): List<IntentMemoryRecord>? = try {
        store.read().toList().also {
            requireValidIntentMemorySnapshot(it)
            mutableState.value = IntentMemoryState.Ready(it)
        }
    } catch (_: Exception) {
        mutableState.value = IntentMemoryState.Unavailable
        null
    }

    /** Re-read and commit under the same lock, compare exact expected record for edit/forget. */
    suspend fun approve(candidate: IntentMemoryCandidate, profile: String,
        expected: IntentMemoryRecord? = null, stillCurrent: () -> Boolean = { true }): MemoryChange = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val record = newApprovedIntentMemory(candidate, profile, clock()) ?: return@synchronized MemoryChange.INVALID
            val records = readLocked() ?: return@synchronized MemoryChange.UNAVAILABLE
            if (expected != null && (expected.profileId != profile || expected !in records)) return@synchronized MemoryChange.STALE
            if (records.any { it != expected && it.profileId == profile &&
                    it.candidate.kind == candidate.kind && it.candidate.expression == candidate.expression }) return@synchronized MemoryChange.CONFLICT
            val next = records.filterNot { it == expected } + record
            if (next.size > INTENT_MEMORY_MAX) return@synchronized MemoryChange.INVALID
            if (!stillCurrent()) return@synchronized MemoryChange.STALE
            persistLocked(next)
        }
    }

    suspend fun forget(expected: IntentMemoryRecord, profile: String, stillCurrent: () -> Boolean = { true }): MemoryChange = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val records = readLocked() ?: return@synchronized MemoryChange.UNAVAILABLE
            if (expected.profileId != profile || expected !in records || !stillCurrent()) return@synchronized MemoryChange.STALE
            persistLocked(records.filterNot { it == expected })
        }
    }

    /** Explicit whole-subtype forget works even when the encryption key cannot decrypt records.
     * This store contains only the single local profile; never wipe a future multi-profile store.
     */
    suspend fun forgetAll(profile: String): MemoryChange = withContext(Dispatchers.IO) {
        synchronized(lock) {
            if (profile != INTENT_MEMORY_LOCAL_PROFILE) return@synchronized MemoryChange.INVALID
            persistLocked(emptyList())
        }
    }

    private fun persistLocked(records: List<IntentMemoryRecord>): MemoryChange = try {
        requireValidIntentMemorySnapshot(records)
        store.replace(records)
        mutableState.value = IntentMemoryState.Ready(records.toList())
        MemoryChange.SAVED
    } catch (_: Exception) {
        mutableState.value = IntentMemoryState.Unavailable
        MemoryChange.UNAVAILABLE
    }

    /** Working preview only; no store write or model input. */
    fun draft(raw: String, profile: String, revision: (IntentMemoryTarget) -> String?): IntentMemoryDraft? =
        intentMemoryDraft(raw, (state.value as? IntentMemoryState.Ready)?.records, profile, revision)

    fun review(raw: String, voice: Boolean, profile: String,
        currentRevision: (IntentMemoryTarget) -> String?): IntentMemoryReview? {
        val records = (state.value as? IntentMemoryState.Ready)?.records ?: return null
        return reviewIntentMemory(records, raw, voice, profile, clock(), currentRevision)
    }
}
