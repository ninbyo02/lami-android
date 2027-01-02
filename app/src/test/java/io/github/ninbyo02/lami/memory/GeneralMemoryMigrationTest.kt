package io.github.ninbyo02.lami.memory

import org.junit.Assert.*
import org.junit.Test

class GeneralMemoryMigrationTest {
    private val profile = INTENT_MEMORY_LOCAL_PROFILE
    private fun note() = newGeneralMemory(generalMemoryDraft("合成","移行テスト")!!,profile,1000)!!

    private class Registry : GeneralMemoryGenerationRegistry {
        var state = GeneralMemoryGenerationState()
        var afterCommitFailure = false
        override fun read() = state
        override fun compareAndSet(expected: GeneralMemoryGenerationState,next: GeneralMemoryGenerationState): Boolean {
            if (state != expected) return false
            state = next
            if (afterCommitFailure && next.retired != null) { afterCommitFailure = false; error("process died after switch") }
            return true
        }
    }
    private class Store : GeneralMemoryMigrationTarget {
        var rows = mutableListOf<GeneralMemoryRecord>()
        var stageFailure = false
        var corruptCopy = false
        override fun read(profile: String) = rows.toList()
        override fun insert(record: GeneralMemoryRecord) = rows.add(record)
        override fun compareAndSet(expected: GeneralMemoryRecord,replacement: GeneralMemoryRecord?): Boolean {
            if (!rows.remove(expected)) return false
            if (replacement != null) rows.add(replacement)
            return true
        }
        override fun forgetAll(profile: String) = rows.clear()
        override fun stage(profile: String,records: List<GeneralMemoryRecord>) {
            check(rows.isEmpty())
            rows.addAll(records)
            if (stageFailure) error("staging failure")
            if (corruptCopy && rows.isNotEmpty()) rows[0] = rows[0].copy(content="changed")
        }
    }
    private class Factory : GeneralMemoryGenerationFactory {
        val stores = mutableMapOf(0L to Store())
        var destructionFailure: Long? = null
        var stageFailure = false
        var corruptCopy = false
        override fun open(generation: Long) = checkNotNull(stores[generation])
        override fun create(generation: Long): Store {
            check(generation !in stores)
            return Store().apply { stageFailure=this@Factory.stageFailure; corruptCopy=this@Factory.corruptCopy }
                .also { stores[generation]=it }
        }
        override fun destroy(generation: Long,profile: String) {
            if (destructionFailure == generation) error("destroy failure")
            stores.remove(generation)
        }
    }
    @Test fun exactRevisionArchiveAndForgetSurviveCutoverWithoutRollback() {
        val registry=Registry(); val factory=Factory()
        val original=note().copy(revision=4,lifecycle=GeneralMemoryLifecycle.ARCHIVED)
        factory.stores.getValue(0).rows.add(original)
        val router=GeneralMemoryGenerationRouter(registry,factory)
        val preview=router.preview(profile)
        assertEquals(GeneralMemoryMigrationResult.STALE,router.migrate(profile,preview) { false })
        assertEquals(GeneralMemoryMigrationResult.SWITCHED,router.migrate(profile,preview) { true })
        assertEquals(1L,registry.state.active)
        assertFalse(factory.stores.containsKey(0))
        assertEquals(listOf(original),router.read(profile))
        assertTrue(router.compareAndSet(original,null))
        assertEquals(GeneralMemoryMigrationResult.STALE,router.migrate(profile,preview) { true })
        assertTrue(GeneralMemoryGenerationRouter(registry,factory).read(profile).isEmpty())
        factory.stores.remove(1L)
        assertThrows(IllegalStateException::class.java) { router.read(profile) }
    }

    @Test fun failedOrCorruptStageDoesNotSwitchAndAbandonedGenerationIsNeverReused() {
        for (corrupt in listOf(false,true)) {
            val registry=Registry(); val factory=Factory()
            val original=note()
            factory.stores.getValue(0).rows.add(original)
            factory.stageFailure=!corrupt; factory.corruptCopy=corrupt
            val router=GeneralMemoryGenerationRouter(registry,factory)
            assertEquals(GeneralMemoryMigrationResult.UNAVAILABLE,router.migrate(profile,router.preview(profile)) { true })
            assertEquals(0L,registry.state.active)
            assertEquals(2L,registry.state.next)
            assertNull(registry.state.pending)
            assertFalse(factory.stores.containsKey(1))
            assertEquals(listOf(original),router.read(profile))
        }
    }

    @Test fun pendingCrashAndPostSwitchCleanupNeverResurrectOldRecords() {
        val registry=Registry(); val factory=Factory()
        val original=note()
        factory.stores.getValue(0).rows.add(original)
        registry.state=GeneralMemoryGenerationState(0,2,pending=1)
        factory.create(1).rows.add(original.copy(content="abandoned"))
        val router=GeneralMemoryGenerationRouter(registry,factory)
        assertEquals(listOf(original),router.read(profile))
        assertFalse(factory.stores.containsKey(1))
        registry.afterCommitFailure=true
        factory.destructionFailure=0
        assertEquals(GeneralMemoryMigrationResult.CLEANUP_REQUIRED,router.migrate(profile,router.preview(profile)) { true })
        assertEquals(2L,registry.state.active)
        assertEquals(0L,registry.state.retired)
        assertThrows(IllegalStateException::class.java) { router.read(profile) }
        factory.destructionFailure=null
        val reopened=GeneralMemoryGenerationRouter(registry,factory)
        assertEquals(listOf(original),reopened.read(profile))
        assertFalse(factory.stores.containsKey(0))
        reopened.forgetAll(profile)
        assertTrue(router.read(profile).isEmpty())
    }

    @Test fun stalePreviewAfterEditOrForgetCannotPublish() {
        val registry=Registry(); val factory=Factory(); val router=GeneralMemoryGenerationRouter(registry,factory)
        val original=note()
        assertTrue(router.insert(original))
        val preview=router.preview(profile)
        assertTrue(router.compareAndSet(original,null))
        assertEquals(GeneralMemoryMigrationResult.STALE,router.migrate(profile,preview){true})
        assertEquals(0L,registry.state.active)
        assertTrue(router.read(profile).isEmpty())
    }
}
