package io.github.ninbyo02.lami.memory

/** Migration is separate from ordinary CRUD and only imports into a fresh isolated target. */
internal interface GeneralMemoryMigrationTarget : GeneralMemoryStore {
    fun stage(profile: String, records: List<GeneralMemoryRecord>)
}

internal data class GeneralMemoryGenerationState(
    val active: Long = 0,
    val next: Long = 1,
    val pending: Long? = null,
    val retired: Long? = null,
) {
    init {
        require(active >= 0 && next > active && (pending == null || pending in (active + 1) until next) &&
            (retired == null || retired in 0 until active) && (pending == null || retired == null))
    }
}

internal interface GeneralMemoryGenerationRegistry {
    /** MUST be durable/atomic and fail closed if absent/corrupt; no automatic generation-0 reset. */
    fun read(): GeneralMemoryGenerationState
    fun compareAndSet(expected: GeneralMemoryGenerationState, next: GeneralMemoryGenerationState): Boolean
}

internal interface GeneralMemoryGenerationFactory {
    /** Open existing only; missing active data is an error, not an empty new database. */
    fun open(generation: Long): GeneralMemoryMigrationTarget
    fun create(generation: Long): GeneralMemoryMigrationTarget
    /** Idempotent destruction of a never-active staging or permanently retired generation. */
    fun destroy(generation: Long, profile: String)
}

internal data class GeneralMemoryMigrationPreview(
    val state: GeneralMemoryGenerationState,
    val records: List<GeneralMemoryRecord>,
)

internal enum class GeneralMemoryMigrationResult { SWITCHED, STALE, UNAVAILABLE, CLEANUP_REQUIRED }

/** Exclusive single-owner router, not enabled in production. Registry is the only authority for
 * ACTIVE generation; no fallback even if the active DB fails. Recover pending/retired on reopen.
 * A future different backend must satisfy the same staging, encryption, destruction and CAS port.
 */
internal class GeneralMemoryGenerationRouter(
    private val registry: GeneralMemoryGenerationRegistry,
    private val factory: GeneralMemoryGenerationFactory,
) : GeneralMemoryStore {
    private val lock = Any()

    private fun recover(profile: String): GeneralMemoryGenerationState {
        require(profile == INTENT_MEMORY_LOCAL_PROFILE)
        val state = registry.read()
        val cleanup = state.pending ?: state.retired ?: return state
        check(cleanup != state.active)
        factory.destroy(cleanup, profile)
        val clean = state.copy(pending = null, retired = null)
        check(registry.compareAndSet(state, clean))
        return clean
    }

    private fun active(profile: String) = factory.open(recover(profile).active)

    override fun read(profile: String): List<GeneralMemoryRecord> = synchronized(lock) {
        active(profile).read(profile).toList().also { requireGeneralMemoryRecords(profile, it) }
    }
    override fun insert(record: GeneralMemoryRecord): Boolean = synchronized(lock) {
        active(record.profileId).insert(record)
    }
    override fun compareAndSet(expected: GeneralMemoryRecord, replacement: GeneralMemoryRecord?): Boolean =
        synchronized(lock) { active(expected.profileId).compareAndSet(expected, replacement) }
    override fun forgetAll(profile: String) = synchronized(lock) { active(profile).forgetAll(profile) }

    fun preview(profile: String): GeneralMemoryMigrationPreview = synchronized(lock) {
        val state = recover(profile)
        val source = factory.open(state.active).read(profile).toList()
        requireGeneralMemoryRecords(profile, source)
        GeneralMemoryMigrationPreview(state, source)
    }

    /** Requires a fresh separately confirmed preview (UI approval gate still required before
     * production exposure). Serialize mutations from this exclusive owner across stage/cutover.
     * A failed/ambiguous CAS never triggers fallback or a destructive action on an active target.
     */
    fun migrate(profile: String, preview: GeneralMemoryMigrationPreview,
        stillApproved: () -> Boolean): GeneralMemoryMigrationResult = synchronized(lock) {
        if (profile != INTENT_MEMORY_LOCAL_PROFILE || !stillApproved()) return@synchronized GeneralMemoryMigrationResult.STALE
        var target: Long? = null
        var original: Long? = null
        try {
            val state = recover(profile)
            val source = factory.open(state.active)
            val rows = source.read(profile).toList()
            requireGeneralMemoryRecords(profile, rows)
            if (preview.state != state || preview.records.toSet() != rows.toSet() ||
                preview.records.size != rows.size || state.next == Long.MAX_VALUE || !stillApproved())
                return@synchronized GeneralMemoryMigrationResult.STALE
            original = state.active
            target = state.next
            val staged = state.copy(next = state.next + 1, pending = target)
            check(registry.compareAndSet(state, staged))
            val destination = factory.create(target)
            destination.stage(profile, rows)
            val copied = destination.read(profile)
            requireGeneralMemoryRecords(profile, copied)
            check(copied.size == rows.size && copied.toSet() == rows.toSet())
            // Re-read source immediately before cutover; any external writer is a contract violation,
            // but reject detectable drift rather than publishing a stale copy.
            val current = source.read(profile)
            if (!stillApproved() || current.size != rows.size || current.toSet() != rows.toSet()) {
                recover(profile)
                return@synchronized GeneralMemoryMigrationResult.STALE
            }
            val switched = staged.copy(active = target, pending = null, retired = state.active)
            check(registry.compareAndSet(staged, switched))
            // Irrevocable: even if old destruction fails, active remains the new generation.
            recover(profile)
            GeneralMemoryMigrationResult.SWITCHED
        } catch (_: Exception) {
            // Registry may have committed before an exception. Never guess which DB is canonical.
            try {
                val observed = registry.read()
                if (target != null && original != null && observed.active == target) {
                    runCatching { recover(profile) }
                    return@synchronized if (registry.read().retired == null)
                        GeneralMemoryMigrationResult.SWITCHED else GeneralMemoryMigrationResult.CLEANUP_REQUIRED
                }
                if (observed.active == original && observed.pending == target) recover(profile)
            } catch (_: Exception) { /* fail closed; recover at next call or explicit repair */ }
            GeneralMemoryMigrationResult.UNAVAILABLE
        }
    }
}
