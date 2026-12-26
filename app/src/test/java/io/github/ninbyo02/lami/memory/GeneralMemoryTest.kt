package io.github.ninbyo02.lami.memory

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class GeneralMemoryTest {
    private class IntentStore : IntentMemoryStore {
        var records = emptyList<IntentMemoryRecord>()
        override fun read() = records
        override fun replace(records: List<IntentMemoryRecord>) { this.records = records }
    }
    private class Store : GeneralMemoryStore {
        val records = mutableListOf<GeneralMemoryRecord>()
        override fun read(profile: String) = records.toList()
        override fun insert(record: GeneralMemoryRecord) = records.add(record)
        override fun compareAndSet(expected: GeneralMemoryRecord, replacement: GeneralMemoryRecord?): Boolean {
            if (!records.remove(expected)) return false
            if (replacement != null) records.add(replacement)
            return true
        }
        override fun forgetAll(profile: String) { records.clear() }
    }
    private val profile = INTENT_MEMORY_LOCAL_PROFILE
    private val draft = generalMemoryDraft("開発環境", "日本語の検索とＡＢＣ")!!
    private fun GeneralMemoryState.records() = (this as GeneralMemoryState.Ready).records

    @Test fun approvalEditArchiveReconfirmForgetAndExpiryAreIndependentOfIntent() = runBlocking {
        val store = Store()
        val intent = IntentStore()
        var now = 1000L
        val manager = MemoryManagerLite(intent, store) { now }
        assertTrue(manager.listGeneral(profile).records().isEmpty())
        assertEquals(MemoryChange.INVALID, manager.approveGeneral(draft, "server-profile"))
        assertEquals(MemoryChange.SAVED, manager.approveGeneral(draft, profile))
        val first = manager.listGeneral(profile).records().single()
        assertEquals("USER_CONFIRMATION", first.evidence)
        assertEquals("GROWING", first.layer)
        assertEquals("PERSONAL", first.sensitivity)
        assertEquals(listOf(first), manager.searchGeneral(profile, "abc").records())
        assertEquals(listOf(first), manager.searchGeneral(profile, "日本語").records())
        assertEquals(MemoryChange.SAVED, manager.archiveGeneral(first, profile))
        assertTrue(manager.searchGeneral(profile, "日本語").records().isEmpty())
        assertEquals(MemoryChange.STALE, manager.forgetGeneral(first, profile))
        val archived = manager.listGeneral(profile).records().single()
        now++
        assertEquals(MemoryChange.SAVED, manager.approveGeneral(draft, profile, archived))
        val updated = manager.listGeneral(profile).records().single()
        assertEquals(first.id, updated.id)
        assertEquals(3L, updated.revision)
        assertEquals(listOf(updated), manager.searchGeneral(profile, "日本").records())
        now = updated.expiresAt
        assertTrue(manager.searchGeneral(profile, "日本語").records().isEmpty())
        assertEquals(listOf(updated), manager.listGeneral(profile).records())
        now = updated.confirmedAt - 1
        assertTrue(manager.searchGeneral(profile, "日本語").records().isEmpty())
        assertEquals(MemoryChange.INVALID, manager.approveGeneral(draft, profile, updated))
        assertEquals(MemoryChange.SAVED, manager.forgetGeneral(updated, profile))
        assertTrue(manager.listGeneral(profile).records().isEmpty())
        assertTrue(intent.records.isEmpty())
    }

    @Test fun untrustedIndexCannotReturnStaleOrForeignOrNonMatchingRecord() = runBlocking {
        val store = Store()
        val a = newGeneralMemory(draft, profile, 1000)!!
        val b = newGeneralMemory(generalMemoryDraft("別メモ", "内容")!!, profile, 1000)!!
        store.records.addAll(listOf(a,b))
        val index = GeneralMemorySearchIndex { _, _ ->
            listOf(GeneralMemoryRef(a.id, a.revision), GeneralMemoryRef(b.id, b.revision),
                GeneralMemoryRef("foreign", 1))
                .also { store.records[0] = a.copy(revision = a.revision + 1) }
        }
        val manager = MemoryManagerLite(IntentStore(), store, index) { 1001L }
        assertTrue(manager.searchGeneral(profile, "日本語").records().isEmpty())
        assertEquals(GeneralMemoryState.Unavailable, manager.listGeneral("other"))
        assertEquals(MemoryChange.INVALID, manager.forgetAllGeneral("other"))
        assertEquals(2, store.records.size)
    }

    @Test fun obviousCredentialAssignmentsAreRejectedWhileBenignNotesAreAllowed() {
        assertNull(generalMemoryDraft("設定", "password: synthetic-value"))
        assertNull(generalMemoryDraft("ＡＰＩ key：sample", "内容"))
        assertNull(generalMemoryDraft("設定", "パスワード＝sample"))
        assertNotNull(generalMemoryDraft("セキュリティ", "パスワード管理を学ぶ"))
    }

    @Test fun corruptPrimaryFailsClosedButExplicitLocalWipeIsAvailable() = runBlocking {
        val store = Store()
        store.records.add(newGeneralMemory(draft, profile, 1000)!!.copy(profileId = "wrong"))
        val manager = MemoryManagerLite(IntentStore(), store) { 1001L }
        assertEquals(GeneralMemoryState.Unavailable, manager.searchGeneral(profile, "日本語"))
        assertEquals(MemoryChange.UNAVAILABLE, manager.approveGeneral(draft, profile))
        assertEquals(MemoryChange.SAVED, manager.forgetAllGeneral(profile))
        assertTrue(manager.listGeneral(profile).records().isEmpty())
    }
}
