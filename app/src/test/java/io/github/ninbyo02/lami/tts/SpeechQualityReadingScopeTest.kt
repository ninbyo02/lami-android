package io.github.ninbyo02.lami.tts

import com.google.gson.JsonParser
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SpeechQualityReadingScopeTest {
    private val fingerprint = "f".repeat(64)
    private fun store() = SpeechQualityStore(Files.createTempDirectory("reading-scope-").toFile()).also {
        it.setCollectionEnabled(true)
        it.adoptFingerprint(fingerprint)
    }

    private fun retain(store: SpeechQualityStore, n: Int, source: String, word: String): SpeechQualityReview {
        val id = speechQualityHash("scope-recording-$n")
        val task = SpeechQualityTask(id, fingerprint, source, source, 5, true, null, "$id.pcm", "$id:0",
            System.currentTimeMillis(), captureId = id, evidenceFingerprint = fingerprint, sampleKind = "live_playback")
        assertTrue(store.enqueue(task, FloatArray(4_800) { .1f }))
        store.finish(store.claim("capture")!!, "uncertain", "", reason = "expected_unknown")
        return SpeechQualityEvidencePolicy.reviewFromEvidence(store.read(), speechQualityHash("reading-review:$word"), id)!!
    }

    @Test fun lexicalEvidenceAllowsStableReadingsAndKeepsAmbiguousOrUnknownWordsLocal() {
        fun global(word: String, reading: String) = SpeechQualityReadingScope.canGeneralize(word, reading, emptyList())
        assertTrue(global("天気", "てんき"))
        assertFalse(global("天気", "あまき"))
        for ((word, reading) in listOf("人気" to "にんき", "生物" to "せいぶつ", "市場" to "しじょう", "佐藤" to "さとう"))
            assertFalse(word, global(word, reading))
        assertTrue(global("サトウ", "さとう"))
        assertFalse(global("サトウ", "さどう"))
        assertTrue(global("ozaki2", "おざきつー"))
        assertFalse(global("ozaki", "おざき"))
        assertFalse(global("12", "じゅうに"))
    }

    @Test fun anExistingCompetingReadingPreventsAutomaticGlobalScope() {
        val store = store()
        store.addUserReading("サトウ", "さどう")
        assertFalse(SpeechQualityReadingScope.canGeneralize("サトウ", "さとう", store.read().rules))
    }

    @Test fun automaticGeneralizationStillWaitsForRepeatedAudioProof() {
        val store = store()
        val review = retain(store, 0, "ozaki2を使います。", "ozaki2")
        val id = store.confirmReview(review.id, review.evidenceId, "おざきつー")
        val state = store.read()
        val rule = state.rules.single { it.id == id }
        assertNull(rule.scopeSources)
        assertTrue(rule.pendingProof)
        assertEquals(listOf(review.scopeSource), state.automaticReadingContexts[id])
        val unseen = "ozaki2です。"
        assertNull(SpeechQualitySnapshot(fingerprint, state.rules).decision(unseen, unseen))
        val plan = SpeechQualityUserReadings.plans(state).single()
        assertTrue(plan.cases.any { it.source == review.scopeSource })
        assertTrue(plan.cases.size >= 5)
    }

    @Test fun aLaterConflictingAnswerNarrowsAutomaticDefaultsAndInvalidatesDerivedCorrections() {
        val store = store()
        val first = retain(store, 0, "サトウさんです。", "サトウ")
        val second = retain(store, 1, "サトウさんが来ます。", "サトウ")
        val old = store.confirmReview(first.id, first.evidenceId, "さとう")
        store.update { state ->
            state.rules[0] = state.rules[0].copy(pendingProof = false, proofSources = listOf(speechQualityHash("proof")))
            state.rules += SpeechQualityRule("derived", fingerprint, second.scopeSource, second.scopeSource,
                SpeechQualityProfile("さとうさんがきます。", 7), "auto", 1, teacherIds = listOf(old))
        }
        val next = store.confirmReview(second.id, second.evidenceId, "さどう")
        val state = store.read()
        val previous = state.rules.single { it.id == old }
        assertEquals(listOf(first.scopeSource), previous.scopeSources)
        assertTrue(previous.pendingProof)
        assertNull(previous.proofSources)
        assertFalse(state.rules.single { it.id == "derived" }.active)
        assertEquals(listOf(second.scopeSource), state.rules.single { it.id == next }.scopeSources)
        val validation = SpeechQualitySnapshot(fingerprint, state.rules, forValidation = true)
        assertEquals("さとうさんです。", validation.decision(first.scopeSource, first.scopeSource)?.nativeText)
        assertEquals("さどうさんが来ます。", validation.decision(second.scopeSource, second.scopeSource)?.nativeText)
        assertNull(validation.decision("サトウさんと話します。", "サトウさんと話します。"))
    }

    @Test fun correctingTheSameContextReplacesTheOldAutomaticTruth() {
        val store = store()
        val review = retain(store, 0, "サトウさんです。", "サトウ")
        val old = store.confirmReview(review.id, review.evidenceId, "さとう")
        val corrected = store.confirmReview(review.id, review.evidenceId, "さどう")
        val state = store.read()
        assertFalse(state.rules.single { it.id == old }.active)
        assertFalse(state.automaticReadingContexts.containsKey(old))
        assertEquals(listOf(review.scopeSource), state.rules.single { it.id == corrected }.scopeSources)
        assertEquals(1, state.rules.count { it.active && it.origin == "user" })
    }

    @Test fun repeatedConfirmationsRememberTheActualContextsAcrossARestart() {
        val store = store()
        val first = retain(store, 0, "サトウさんです。", "サトウ")
        val second = retain(store, 1, "サトウさんが来ます。", "サトウ")
        store.confirmReview(first.id, first.evidenceId, "さとう")
        val next = store.confirmReview(second.id, second.evidenceId, "さとう")
        val reopened = SpeechQualityStore(store.directory).read()
        assertNull(reopened.rules.single { it.id == next }.scopeSources)
        assertEquals(setOf(first.scopeSource, second.scopeSource), reopened.automaticReadingContexts[next]?.toSet())
        assertEquals(setOf(next), reopened.automaticReadingContexts.keys)
    }

    @Test fun anUpdatePreservesPreviouslyExplicitDictionaryChoices() {
        val store = store()
        val review = retain(store, 0, "サトウさんです。", "サトウ")
        val explicit = store.addUserReading("サトウ", "さとう")
        val saved = store.read().rules.single()
        val file = store.directory.resolve("state.json")
        val legacy = JsonParser.parseString(file.readText()).asJsonObject.apply { remove("automaticReadingContexts") }
        file.writeText(legacy.toString())
        val reopened = SpeechQualityStore(store.directory)
        assertEquals(saved, reopened.read().rules.single())
        assertTrue(reopened.read().automaticReadingContexts.isEmpty())
        reopened.confirmReview(review.id, review.evidenceId, "さどう")
        assertEquals(saved, reopened.read().rules.single { it.id == explicit })
    }

    @Test fun everyConfirmedContextMustHaveAudioProofBeforeAScopedReadingCanBeEnabled() {
        val store = store()
        val id = store.addUserReading("佐藤", "さとう")
        val sources = listOf("佐藤さんです。", "佐藤さんが来ます。", "佐藤さんと話します。")
        store.update { it.rules[0] = it.rules[0].copy(scopeSources = sources, reviewConfirmed = true, pendingProof = true) }
        val plan = SpeechQualityUserReadings.plans(store.read()).single()
        assertEquals(sources.toSet(), plan.cases.map { it.source }.toSet())
        // Simulate an older worker that silently omitted one of the confirmed contexts.
        val incomplete = plan.copy(cases = plan.cases.take(2))
        store.syncUserChecks(fingerprint, listOf(incomplete))
        val task = store.claim("old-worker")!!
        val rows = (0..1).flatMap { round -> incomplete.cases.mapIndexed { index, case ->
            val expected = case.phoneReference(incomplete.reading)!!
            SpeechQualityUserEvidence(index, round, "", null, expected,
                SpeechQualityPhones(SpeechQualityPhonemes.preferred(expected), .99f, .99f),
                SpeechQualityWave(48_000, .5f, .2f, 0, 0, 360f), 100, 80, emptyList())
        } }
        assertThrows(IllegalArgumentException::class.java) {
            store.finishUserCheck(task, "verified", "", progress = SpeechQualityUserProgress(baseline = rows, rendered = rows.size))
        }
        assertTrue(store.read().rules.single { it.id == id }.pendingProof)
    }
}
