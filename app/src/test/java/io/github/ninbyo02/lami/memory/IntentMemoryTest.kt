package io.github.ninbyo02.lami.memory

import io.github.ninbyo02.lami.db.entity.INTENT_MEMORY_HISTORY_SOURCE
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.ui.screens.home.modelChatHistory
import io.github.ninbyo02.lami.viewmodels.resolveRemoteChatTokenBudget
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class IntentMemoryTest {
    private val profile = INTENT_MEMORY_LOCAL_PROFILE
    private val now = 1000L
    private val alias = intentCandidate(IntentMemoryKind.PC_ALIAS, "メイン機", IntentMemoryTarget.PC_WAKE, "r1")!!
    private val correction = intentCandidate(IntentMemoryKind.VOICE_CORRECTION, "メイン機を起動して",
        IntentMemoryTarget.PC_WAKE, "r1")!!
    private fun record(candidate: IntentMemoryCandidate = alias) = newApprovedIntentMemory(candidate, profile, now)!!
    private fun review(records: List<IntentMemoryRecord>, text: String, voice: Boolean = false,
        scope: String = profile, time: Long = now, revision: String? = "r1") =
        reviewIntentMemory(records, text, voice, scope, time) { revision }

    @Test fun exactAliasIsOnlyAReviewAndNotAnAction() {
        val approved = record()
        for (text in listOf("メイン機を起動して", "メイン機を起こして！", "メイン機を立ち上げてください")) {
            val result = review(listOf(approved), text) as IntentMemoryReview.Suggest
            assertEquals(approved, result.record)
            assertTrue(result.reply().contains("操作はしていません"))
            assertFalse(result.reply().contains("メイン機"))
        }
        for (text in listOf("メイン機を起動しないで", "メイン機を起動して？", "メイン機を起動してからライトを消して",
            "「メイン機を起動して」", "明日メイン機を起動して", "他のメイン機を起動して", "はい", "それを起動して")) {
            assertNull(text, review(listOf(approved), text))
        }
        assertNull(intentCandidate(IntentMemoryKind.PC_ALIAS, "123456", IntentMemoryTarget.PC_WAKE, "r1"))
        assertNull(intentCandidate(IntentMemoryKind.PC_ALIAS, "スマホ", IntentMemoryTarget.PC_WAKE, "r1"))
        assertNull(intentCandidate(IntentMemoryKind.PC_ALIAS, "メイン機", IntentMemoryTarget.PHONE_LED_ON, "r1"))
    }

    @Test fun correctionRequiresConfirmedVoiceAndDirectionDoesNotChange() {
        val observed = record(correction)
        assertNull(review(listOf(observed), "メイン機を起動して"))
        assertTrue(review(listOf(observed), "メイン機を起動して", voice = true) is IntentMemoryReview.Suggest)
        assertNull(intentCandidate(IntentMemoryKind.VOICE_CORRECTION, "携帯の明かりを消して",
            IntentMemoryTarget.PHONE_LED_ON, "r1"))
        assertNull(intentCandidate(IntentMemoryKind.VOICE_CORRECTION, "スマホの灯りを点灯しないで",
            IntentMemoryTarget.PHONE_LED_ON, "r1"))
        assertNull(intentCandidate(IntentMemoryKind.VOICE_CORRECTION, "明日PCを起動して",
            IntentMemoryTarget.PC_WAKE, "r1"))
    }

    @Test fun expiryProfileRevisionAndCollisionsAreNotResolved() {
        val a = record()
        assertNull(review(listOf(a), "メイン機を起動して", scope = "work"))
        assertEquals(IntentMemoryReview.AmbiguousOrStale, review(listOf(a), "メイン機を起動して", time = a.expiresAt))
        assertEquals(IntentMemoryReview.AmbiguousOrStale, review(listOf(a), "メイン機を起動して", time = now - 1))
        assertEquals(IntentMemoryReview.AmbiguousOrStale, review(listOf(a), "メイン機を起動して", revision = "r2"))
        assertEquals(IntentMemoryReview.AmbiguousOrStale, review(listOf(a), "メイン機を起動して", revision = null))
        assertEquals(IntentMemoryReview.AmbiguousOrStale, review(listOf(a, record(correction)), "メイン機を起動して", voice = true))
        assertNull(newApprovedIntentMemory(alias, "work", now))
    }

    @Test fun approvalPersistenceReplacementAndForgetAreManagerOwned() = runTest {
        val store = FakeStore()
        val manager = MemoryManagerLite(store) { now }
        manager.load()
        assertEquals(0, store.writes)
        assertNull(manager.review("メイン機を起動して", false, profile) { "r1" })
        assertEquals(MemoryChange.STALE, manager.approve(alias, profile, stillCurrent = { false }))
        assertEquals(0, store.writes)
        assertEquals(MemoryChange.SAVED, manager.approve(alias, profile))
        val old = store.records.single()
        assertEquals("GROWING", old.layer)
        assertEquals("APPROVED", old.approvalState)
        assertEquals("USER_CONFIRMATION", old.evidence)
        assertEquals(MemoryChange.CONFLICT, manager.approve(alias, profile))
        val reopened = MemoryManagerLite(store) { now }
        reopened.load()
        assertTrue(reopened.review("メイン機を起動して", false, profile) { "r1" } is IntentMemoryReview.Suggest)
        val changed = alias.copy(expression = "作業機")
        assertEquals(MemoryChange.SAVED, reopened.approve(changed, profile, expected = old))
        assertEquals(MemoryChange.STALE, reopened.forget(old, profile))
        assertNull(reopened.review("メイン機を起動して", false, profile) { "r1" })
        assertEquals(MemoryChange.SAVED, reopened.forget(store.records.single(), profile))
        assertNull(reopened.review("作業機を起動して", false, profile) { "r1" })
        assertTrue(store.records.isEmpty())
    }

    @Test fun failedStoreCannotExposeOldMemoryOrAcceptWrite() = runTest {
        val store = FakeStore()
        val manager = MemoryManagerLite(store) { now }
        manager.load()
        assertEquals(MemoryChange.SAVED, manager.approve(alias, profile))
        store.broken = true
        assertEquals(MemoryChange.UNAVAILABLE, manager.approve(correction, profile))
        assertEquals(IntentMemoryState.Unavailable, manager.state.value)
        assertNull(manager.review("メイン機を起動して", false, profile) { "r1" })
    }

    @Test fun explicitForgetAllCanRemoveRecordsWithoutReadingThem() = runTest {
        val store = object : IntentMemoryStore {
            var removed = false
            override fun read(): List<IntentMemoryRecord> = error("key unavailable")
            override fun replace(records: List<IntentMemoryRecord>) {
                check(records.isEmpty())
                removed = true
            }
        }
        val manager = MemoryManagerLite(store) { now }
        manager.load()
        assertEquals(IntentMemoryState.Unavailable, manager.state.value)
        assertEquals(MemoryChange.INVALID, manager.forgetAll("work"))
        assertFalse(store.removed)
        assertEquals(MemoryChange.SAVED, manager.forgetAll(profile))
        assertTrue(store.removed)
        assertEquals(IntentMemoryState.Ready(emptyList()), manager.state.value)
    }

    @Test fun bothSidesOfLocalReviewAreExcludedFromModelContext() {
        val ordinary = Message(chatId = 1, message = "通常の質問", isSendbyMe = true)
        val hiddenPrompt = Message(chatId = 1, message = "個人記憶の意図確認（端末内）", isSendbyMe = true,
            localSourceSummary = INTENT_MEMORY_HISTORY_SOURCE)
        val hiddenReply = Message(chatId = 1, message = "端末内で確認", isSendbyMe = false,
            localSourceSummary = INTENT_MEMORY_HISTORY_SOURCE)
        val rows = listOf(ordinary, hiddenPrompt, hiddenReply)
        assertEquals(listOf(ordinary), rows.modelChatHistory())
        assertEquals(resolveRemoteChatTokenBudget(4096, "test", history = listOf(ordinary)),
            resolveRemoteChatTokenBudget(4096, "test", history = rows))
    }

    @Test fun invalidAdapterSnapshotFailsClosedAndCannotReplaceRecords() = runTest {
        val valid = record()
        val store = FakeStore()
        store.records = listOf(valid, valid.copy(id = "other-id"))
        val manager = MemoryManagerLite(store) { now }
        manager.load()
        assertEquals(IntentMemoryState.Unavailable, manager.state.value)
        assertNull(manager.review("メイン機を起動して", false, profile) { "r1" })
        assertEquals(MemoryChange.UNAVAILABLE, manager.approve(correction, profile))
        assertEquals(0, store.writes)
        assertEquals(MemoryChange.SAVED, manager.forgetAll(profile))
        assertTrue(store.records.isEmpty())
    }

    @Test fun invalidProfileAndExpiryAreRejectedBeforeAdapterWrite() {
        val valid = record()
        assertThrows(IllegalArgumentException::class.java) {
            requireValidIntentMemorySnapshot(listOf(valid.copy(profileId = "work")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            requireValidIntentMemorySnapshot(listOf(valid.copy(expiresAt = valid.createdAt)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            requireValidIntentMemorySnapshot(listOf(valid, valid))
        }
        requireValidIntentMemorySnapshot(listOf(valid))
    }

    private class FakeStore : IntentMemoryStore {
        var records = emptyList<IntentMemoryRecord>()
        var writes = 0
        var broken = false
        override fun read(): List<IntentMemoryRecord> { check(!broken); return records.toList() }
        override fun replace(records: List<IntentMemoryRecord>) { check(!broken); this.records = records.toList(); writes++ }
    }
}
