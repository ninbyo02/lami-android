package io.github.ninbyo02.lami.memory

import io.github.ninbyo02.lami.ui.screens.home.verifiedPhoneLedObservation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class IntentMemoryConversationTest {
    private val profile = INTENT_MEMORY_LOCAL_PROFILE
    private val revision: (IntentMemoryTarget) -> String? = {
        if (it == IntentMemoryTarget.PC_WAKE) "pc-r1" else INTENT_MEMORY_PHONE_REVISION
    }
    private val alias = "「メイン機」をPCの別名として覚えて"
    private class Store : IntentMemoryStore {
        var data = emptyList<IntentMemoryRecord>()
        var writes = 0
        override fun read() = data.toList()
        override fun replace(records: List<IntentMemoryRecord>) { writes++; data = records.toList() }
    }

    @Test fun explicitConversationDraftUsesSameStoreAndNoWriteBeforeApproval() = runTest {
        val store = Store()
        val manager = MemoryManagerLite(store) { 1000L }
        manager.load()
        val draft = manager.draft(alias, profile, revision) as IntentMemoryDraft.Save
        assertEquals("メイン機", draft.candidate.expression)
        assertEquals(0, store.writes)
        assertEquals(MemoryChange.STALE, manager.approve(draft.candidate, profile, stillCurrent = { false }))
        assertEquals(0, store.writes)
        assertEquals(MemoryChange.SAVED, manager.approve(draft.candidate, profile))
        assertEquals(1, store.writes)
        assertEquals(IntentMemoryDraft.Rejected, manager.draft(alias, profile, revision))
        assertEquals(IntentMemoryDraft.Rejected, manager.draft(alias, "other", revision))
        val reloaded = MemoryManagerLite(store) { 1001L }; reloaded.load()
        assertTrue(reloaded.review("メイン機を起動して", false, profile, revision) is IntentMemoryReview.Suggest)
        val forget = reloaded.draft("「メイン機」の個人記憶を忘れて", profile, revision) as IntentMemoryDraft.Forget
        assertEquals(1, store.writes)
        assertEquals(MemoryChange.STALE, reloaded.forget(forget.record, profile) { false })
        assertEquals(1, store.writes)
        assertEquals(MemoryChange.SAVED, reloaded.forget(forget.record, profile))
        assertEquals(2, store.writes)
        assertNull(reloaded.review("メイン機を起動して", false, profile, revision))
        assertEquals(MemoryChange.STALE, reloaded.forget(forget.record, profile))
    }

    @Test fun onlyExplicitBoundedUserRequestsBecomeDrafts() {
        for (raw in listOf("メイン機を起動して", "メイン機って呼んでる", "はい", "「メイン機」をPCの別名として覚えないで",
            "明日「メイン機」をPCの別名として覚えて", "「メイン機」をPCの別名として覚えて、鍵を開けて", "『「メイン機」をPCの別名として覚えて』"))
            assertNull(raw, intentMemoryDraft(raw, emptyList(), profile, revision))
        assertEquals(IntentMemoryDraft.Rejected, intentMemoryDraft(alias, null, profile, revision))
        assertEquals(IntentMemoryDraft.Rejected, intentMemoryDraft(alias, emptyList(), profile) { null })
        assertEquals(IntentMemoryDraft.Rejected, intentMemoryDraft("「パスワード」をPCの別名として覚えて", emptyList(), profile, revision))
        val correction = intentMemoryDraft("音声の「スマホの灯りを点灯して」を「スマホのLEDライトを点灯して」として覚えて",
            emptyList(), profile, revision) as IntentMemoryDraft.Save
        assertEquals(IntentMemoryKind.VOICE_CORRECTION, correction.candidate.kind)
        assertEquals(IntentMemoryTarget.PHONE_LED_ON, correction.candidate.target)
        assertEquals(IntentMemoryDraft.Rejected, intentMemoryDraft(
            "音声の「ライトを消して」を「スマホのLEDライトを点灯して」として覚えて", emptyList(), profile, revision))
        assertEquals(IntentMemoryDraft.Rejected, intentMemoryDraft(
            "音声の「鍵を開けて」を「玄関を解錠して」として覚えて", emptyList(), profile, revision))
    }

    @Test fun onlyAdjacentObservedPhoneStateMaySuggestTargetAndNeverExecute() {
        var now = 1000L
        val working = IntentWorkingContext { now }
        val scope = IntentWorkingScope(1)
        val first = working.begin(scope)!!
        assertTrue(working.contextualReview(first, "それを消して", revision)!!.contains("特定できません"))
        working.observed(first, PhoneLedObservation(true))
        val second = working.begin(scope)!!
        val reply = working.contextualReview(second, "さっきのを消して", revision)!!
        assertTrue(reply.contains("スマホのLEDライトを消灯して"))
        assertTrue(reply.contains("機器操作はしていません"))
        assertNull(working.contextualReview(second, "それを消さないで", revision))
        assertNull(working.contextualReview(second, "「それを消して」", revision))
        assertTrue(working.contextualReview(second, "それを消して") { "other" }!!.contains("特定できません"))
        val third = working.begin(scope)!!
        assertTrue(working.contextualReview(third, "それを消して", revision)!!.contains("特定できません"))
        working.observed(first, PhoneLedObservation(true)) // stale async callback
        assertTrue(working.contextualReview(working.begin(scope), "それを消して", revision)!!.contains("特定できません"))
        val fourth = working.begin(scope)!!
        working.observed(fourth, PhoneLedObservation(true))
        now += 30_001
        assertTrue(working.contextualReview(working.begin(scope), "それを消して", revision)!!.contains("特定できません"))
        val fifth = working.begin(scope)!!
        working.observed(fifth, PhoneLedObservation(true))
        assertTrue(working.contextualReview(working.begin(IntentWorkingScope(2)), "それを消して", revision)!!.contains("特定できません"))
        val sixth = working.begin(scope)!!
        working.observed(sixth, PhoneLedObservation(false))
        working.clear()
        assertTrue(working.contextualReview(working.begin(scope), "それをつけて", revision)!!.contains("特定できません"))
        assertNull(working.begin(IntentWorkingScope(1, "other")))
        val delayed = working.begin(scope)!!
        val observedAt = now
        now += 30_001
        working.observed(delayed, PhoneLedObservation(true), observedAt) // delayed history commit must not extend TTL
        assertTrue(working.contextualReview(working.begin(scope), "それを消して", revision)!!.contains("特定できません"))
        val reversed = working.begin(scope)!!
        working.observed(reversed, PhoneLedObservation(true))
        now--
        assertTrue(working.contextualReview(working.begin(scope), "それを消して", revision)!!.contains("特定できません"))
        assertTrue(unsupportedIntentContext("それを消して")!!.contains("特定できません"))
    }

    @Test fun mismatchedUnavailableAndStaleObservationsNeverBecomeEvidence() {
        assertNull(verifiedPhoneLedObservation(null, true, true))
        assertNull(verifiedPhoneLedObservation(false, true, true))
        assertNull(verifiedPhoneLedObservation(true, true, false))
        assertEquals(PhoneLedObservation(true), verifiedPhoneLedObservation(true, true, true))
        assertEquals(PhoneLedObservation(false), verifiedPhoneLedObservation(false, false, true))
    }
}
