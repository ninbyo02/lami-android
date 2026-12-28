package io.github.ninbyo02.lami.tts

import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

internal object SpeechQualityTransferFixtures {
    val fingerprint = "f".repeat(64)
    fun phones(text: String) = SpeechQualityPhones(SpeechQualityPhonemes.expected(
        checkNotNull(SpeechQualityReading.reading(text, strict = false)), SpeechQualityReading.kana(text))!!, .99f, .98f)
    fun proposal() = checkNotNull(SpeechQualityTransfers.propose("天気", SpeechQualityProfile("てんき", 7), phones("科学")))
    fun store() = SpeechQualityStore(Files.createTempDirectory("speech-transfer-").toFile()).also {
        it.setCollectionEnabled(true)
        it.adoptFingerprint(fingerprint)
        it.update { state -> state.rules += SpeechQualityRule("parent", fingerprint, "天気",
            LamiSupertonicJapaneseText.nativeInput("天気"), SpeechQualityProfile("てんき", 7), "auto", 1, transfer = proposal()) }
    }
    fun auditor(store: SpeechQualityStore, wrongNewContext: Boolean = false): SpeechQualityAuditor {
        val profiles = mutableListOf<SpeechQualityProfile>()
        return SpeechQualityAuditor(RuntimeEnvironment.getApplication(), store, { true }, renderOverride = { _, profile, _ ->
            profiles += profile
            SpeechQualityAuditor.Render(floatArrayOf(profiles.lastIndex.toFloat()),
                SpeechQualityWave(48_000, .5f, .2f, 0, 0, 360f, 0), 100, 80)
        }, recognizeOverride = { pcm ->
            val text = profiles[pcm.single().toInt()].nativeText
            text to SpeechQualityReading.reading(text, strict = false)
        }, phonemeOverride = { pcm ->
            val profile = profiles[pcm.single().toInt()]
            val text = if (wrongNewContext && profile.steps == 7 && "について" in profile.nativeText)
                profile.nativeText.replace("てんき", "かがく").replace("天気", "科学") else profile.nativeText
            phones(text)
        })
    }
    suspend fun verifiedStore() = store().also { auditor(it).run(maxTasks = 20, seed = false) }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SpeechQualityTransferTest {
    private val f get() = SpeechQualityTransferFixtures

    @Test fun pendingWordCannotEscapeItsOriginalPhraseBeforeEveryContextPasses() = runBlocking<Unit> {
        val store = f.store()
        val other = "天気を調べます。"
        assertEquals(other, LamiSupertonicJapaneseText.split(SpeechTextBuilder.build(other)).single())
        val baseline = LamiSupertonicJapaneseText.nativeInput(other)
        assertNull(SpeechQualitySnapshot(f.fingerprint, store.read().rules).decision(other, baseline))
        f.auditor(store).run(maxTasks = 4, seed = false)
        assertEquals(2, store.read().rules.single().transfer!!.checked.size)
        assertNull(SpeechQualitySnapshot(f.fingerprint, store.read().rules).decision(other, baseline))
        val reopened = SpeechQualityStore(store.directory)
        f.auditor(reopened).run(maxTasks = 20, seed = false)
        val rule = reopened.read().rules.single()
        assertEquals("verified", rule.transfer!!.status)
        assertEquals(6, rule.transfer.checked.size)
        assertTrue(SpeechQualityTransfers.complete(rule.transfer))
        val decision = SpeechQualitySnapshot(f.fingerprint, reopened.read().rules).decision(other, baseline)!!
        assertTrue(decision.generalized)
        assertEquals(listOf(rule.id), decision.ids)
        assertTrue(decision.nativeText.contains("てんき"))
        assertEquals(7, decision.steps)
        assertEquals(0L, reopened.read().study.originals)
    }

    @Test fun aWrongPhoneInANewSentenceKeepsTheTransferOffAndPreservesTheOriginalCorrection() = runBlocking<Unit> {
        val store = f.store()
        f.auditor(store, wrongNewContext = true).run(maxTasks = 20, seed = false)
        val rule = store.read().rules.single()
        assertTrue(rule.active)
        assertEquals("deferred", rule.transfer!!.status)
        val snapshot = SpeechQualitySnapshot(f.fingerprint, listOf(rule))
        assertNotNull(snapshot.decision(rule.source, rule.baselineNative))
        assertNull(snapshot.decision("天気の本です。", LamiSupertonicJapaneseText.nativeInput("天気の本です。")))
    }

    @Test fun compoundNamesRepeatedWordsAndCodeDoNotReceiveASubstringReplacement() = runBlocking<Unit> {
        val store = f.verifiedStore()
        val snapshot = SpeechQualitySnapshot(f.fingerprint, store.read().rules)
        for (source in listOf("天気予報です。", "天気と天気です。", "https://example.com/天気", "`天気`"))
            assertNull(source, snapshot.decision(source, source))
        assertNull(snapshot.decision("科学を学びます。", "科学を学びます。"))
    }

    @Test fun manualReadingsRemainAuthoritativeAndUnverifiedProofIsNotTrusted() = runBlocking<Unit> {
        val store = f.verifiedStore()
        store.addUserReading("天気", "かがく")
        val source = "天気を調べます。"
        val choice = SpeechQualitySnapshot(f.fingerprint, store.read().rules).decision(source, LamiSupertonicJapaneseText.nativeInput(source))!!
        assertFalse(choice.generalized)
        assertTrue(choice.nativeText.contains("かがく"))
        val rules = store.read().rules.map { if (it.origin == "user") it.copy(nativeAliases = listOf("対応しない表記")) else it }
        assertNull(SpeechQualitySnapshot(f.fingerprint, rules).decision("天気", "天気"))
        val separate = f.store()
        separate.update { it.rules[0] = it.rules[0].copy(transfer = it.rules[0].transfer!!.copy(status = "verified")) }
        assertNull(separate.read().rules.single().transfer)
        assertTrue(separate.read().rules.single().active)
    }

    @Test fun ambiguousReadingsAndUncertainPhonesDoNotProduceWordTransfers() {
        assertNull(SpeechQualityTransfers.propose("科学", SpeechQualityProfile("かがく", 7), f.phones("天気")))
        assertNull(SpeechQualityTransfers.propose("生物", SpeechQualityProfile("せいぶつ", 7), f.phones("天気")))
        assertNull(SpeechQualityTransfers.propose("佐藤", SpeechQualityProfile("さとう", 7), f.phones("天気")))
        assertNull(SpeechQualityTransfers.propose("天気", SpeechQualityProfile("てんき", 7), f.phones("科学").copy(confidence = .1f)))
    }

    @Test fun punctuationAndKanaDoNotTurnAValidationSentenceIntoANewMeasurementContext() {
        assertEquals(SpeechQualityTransfers.contextKey("天気を確認します。"), SpeechQualityTransfers.contextKey("「てんきを確認します！」"))
        assertNotEquals(SpeechQualityTransfers.contextKey("天気を確認します。"), SpeechQualityTransfers.contextKey("天気を調べます。"))
    }

    @Test fun aStaleOwnerCannotApproveAnIncompleteTransfer() {
        val store = f.store(); store.syncTransfers()
        val first = store.claim("old", now = 1_000)!!
        val newer = store.claim("new", now = 122_000)!!
        store.finishTransfer(first, f.proposal().copy(status = "verified"))
        assertEquals("pending", store.read().rules.single().transfer!!.status)
        assertThrows(IllegalArgumentException::class.java) { store.finishTransfer(newer, f.proposal().copy(status = "verified")) }
    }

    @Test fun replaysOfOldUncorrectedTextAlsoRollbackOnlyTheNewGeneralization() = runBlocking<Unit> {
        val store = f.verifiedStore()
        val source = "天気について調べます。"
        repeat(2) { index ->
            store.enqueue(SpeechQualityTask(speechQualityHash("replay-$index"), f.fingerprint, source,
                LamiSupertonicJapaneseText.nativeInput(source), 5, true, null, null, "old-text", System.currentTimeMillis(),
                captureId = "old-reply", audioUnavailable = "expired"))
            f.auditor(store, wrongNewContext = true).run(maxTasks = 1, seed = false)
        }
        val rule = store.read().rules.single()
        assertTrue(rule.active); assertEquals(0, rule.failures)
        assertEquals("deferred", rule.transfer!!.status)
        assertEquals(0L, store.read().study.originals)
    }
}
