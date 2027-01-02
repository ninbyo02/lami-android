package io.github.ninbyo02.lami.memory

import kotlinx.coroutines.CancellationException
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
    private val generalStore: GeneralMemoryStore? = null,
    private val generalIndex: GeneralMemorySearchIndex = ExactGeneralMemoryIndex,
    private val semanticLookup: GeneralMemorySemanticLookup? = null,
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

    // The same Memory Manager owns the general subtype; no automatic write or action routing.
    suspend fun listGeneral(profile: String): GeneralMemoryState = withContext(Dispatchers.IO) {
        synchronized(lock) {
            try { GeneralMemoryState.Ready(readGeneral(profile)) }
            catch (_: Exception) { GeneralMemoryState.Unavailable }
        }
    }

    private fun readGeneral(profile: String): List<GeneralMemoryRecord> {
        require(profile == INTENT_MEMORY_LOCAL_PROFILE)
        return checkNotNull(generalStore).read(profile).toList()
            .also { requireGeneralMemoryRecords(profile, it) }
            .sortedWith(compareByDescending<GeneralMemoryRecord> { it.confirmedAt }.thenBy { it.id })
    }

    suspend fun approveGeneral(draft: GeneralMemoryDraft, profile: String,
        expected: GeneralMemoryRecord? = null): MemoryChange = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val record = newGeneralMemory(draft, profile, clock(), expected) ?: return@synchronized MemoryChange.INVALID
            try {
                val current = readGeneral(profile)
                if (expected != null && expected !in current) return@synchronized MemoryChange.STALE
                if (expected == null && current.size >= GENERAL_MEMORY_MAX) return@synchronized MemoryChange.INVALID
                val saved = checkNotNull(generalStore).let {
                    if (expected == null) it.insert(record) else it.compareAndSet(expected, record)
                }
                if (saved) MemoryChange.SAVED else MemoryChange.STALE
            } catch (_: Exception) { MemoryChange.UNAVAILABLE }
        }
    }

    suspend fun archiveGeneral(expected: GeneralMemoryRecord, profile: String): MemoryChange =
        changeGeneral(expected, profile, archive = true)

    suspend fun forgetGeneral(expected: GeneralMemoryRecord, profile: String): MemoryChange =
        changeGeneral(expected, profile, archive = false)

    private suspend fun changeGeneral(expected: GeneralMemoryRecord, profile: String, archive: Boolean): MemoryChange =
        withContext(Dispatchers.IO) {
            synchronized(lock) {
                if (profile != INTENT_MEMORY_LOCAL_PROFILE || profile != expected.profileId ||
                    !validGeneralMemory(expected) || (archive && (expected.revision == Long.MAX_VALUE ||
                    expected.lifecycle == GeneralMemoryLifecycle.ARCHIVED))) return@synchronized MemoryChange.INVALID
                try {
                    if (expected !in readGeneral(profile)) return@synchronized MemoryChange.STALE
                    val next = if (archive) expected.copy(revision = expected.revision + 1,
                        lifecycle = GeneralMemoryLifecycle.ARCHIVED) else null
                    if (checkNotNull(generalStore).compareAndSet(expected, next)) MemoryChange.SAVED else MemoryChange.STALE
                } catch (_: Exception) { MemoryChange.UNAVAILABLE }
            }
        }

    suspend fun forgetAllGeneral(profile: String): MemoryChange = withContext(Dispatchers.IO) {
        synchronized(lock) {
            if (profile != INTENT_MEMORY_LOCAL_PROFILE) return@synchronized MemoryChange.INVALID
            try { checkNotNull(generalStore).forgetAll(profile); MemoryChange.SAVED }
            catch (_: Exception) { MemoryChange.UNAVAILABLE }
        }
    }

    /** Explicit local settings lookup only; never a context assembly or execution authority.
     * Re-read the canonical record after index lookup, reject stale/foreign/expired/archived results.
     */
    suspend fun searchGeneral(profile: String, query: String): GeneralMemoryState = withContext(Dispatchers.IO) {
        synchronized(lock) {
            try {
                val normalized = normalizeMemoryText(query.trim())
                require(normalized.length in 1..160 && normalized.none { it.isISOControl() })
                val snapshot = readGeneral(profile).filter { it.usable(clock()) }
                val refs = try { generalIndex.search(snapshot, normalized) }
                    catch (_: Exception) { ExactGeneralMemoryIndex.search(snapshot, normalized) }
                val allowed = snapshot.map { GeneralMemoryRef(it.id, it.revision) }.toSet()
                val hits = refs.toSet().intersect(allowed)
                val now = clock()
                GeneralMemoryState.Ready(readGeneral(profile).filter { record ->
                    GeneralMemoryRef(record.id, record.revision) in hits && record.usable(now) &&
                        matchesGeneralMemory(record, normalized)
                })
            } catch (_: Exception) { GeneralMemoryState.Unavailable }
        }
    }

    /** Explicit, local semantic evaluation only. No context injection or tool permission.
     * Never hold the manager lock across inference, and never reuse a stale candidate revision.
     * Production composition currently leaves semanticLookup null.
     */
    suspend fun searchGeneralSemantic(profile: String, query: String, limit: Int,
        stillCurrent: () -> Boolean): GeneralMemoryState = withContext(Dispatchers.IO) {
        try {
            val lookup = checkNotNull(semanticLookup)
            val text = query.trim()
            require(text.length in 1..160 && text.none { it.isISOControl() } &&
                generalMemoryDraft("query", text)?.content == text)
            require(profile == INTENT_MEMORY_LOCAL_PROFILE && limit in 1..30)
            val snapshot = synchronized(lock) {
                check(stillCurrent())
                readGeneral(profile).filter { it.usable(clock()) }
            }
            // Recheck scope/time/revision before each embedding through the guard, not just at output.
            val refs = lookup.candidates(profile, snapshot, text, limit) {
                synchronized(lock) {
                    stillCurrent() && runCatching {
                        val current = readGeneral(profile).filter { it.usable(clock()) }
                        current == snapshot
                    }.getOrDefault(false)
                }
            }
            synchronized(lock) {
                check(stillCurrent())
                val current = readGeneral(profile).filter { it.usable(clock()) }
                    .associateBy { it.id }
                GeneralMemoryState.Ready(refs.mapNotNull { ref ->
                    current[ref.id]?.takeIf { it.revision.toString() == ref.revision &&
                        ref.scope == MemoryIndexScope(profile, "PERSONAL") }
                })
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { GeneralMemoryState.Unavailable }
    }

    suspend fun previewGeneralMigration(profile: String): GeneralMemoryMigrationPreview? =
        withContext(Dispatchers.IO) {
            synchronized(lock) {
                try { (generalStore as? GeneralMemoryGenerationRouter)?.preview(profile) }
                catch (_: Exception) { null }
            }
        }

    suspend fun migrateGeneral(profile: String, preview: GeneralMemoryMigrationPreview,
        stillApproved: () -> Boolean): GeneralMemoryMigrationResult = withContext(Dispatchers.IO) {
        synchronized(lock) {
            (generalStore as? GeneralMemoryGenerationRouter)?.migrate(profile, preview, stillApproved)
                ?: GeneralMemoryMigrationResult.UNAVAILABLE
        }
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
