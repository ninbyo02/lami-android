package io.github.ninbyo02.lami.tts

import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SpeechQualityEvidenceTest {
    private val fingerprint = "f".repeat(64)
    private fun store() = SpeechQualityStore(Files.createTempDirectory("speech-evidence-").toFile()).also {
        it.setCollectionEnabled(true)
        it.adoptFingerprint(fingerprint)
    }
    private fun recording(n: Int = 0, source: String = "佐藤さんです。", created: Long = System.currentTimeMillis()): SpeechQualityTask {
        val capture = speechQualityHash("capture-$n")
        val context = "$capture:0"
        val id = speechQualityHash(fingerprint + context)
        return SpeechQualityTask(id, fingerprint, source, source, 5, true, null, "$id.pcm", context, created,
            captureId = capture, evidenceFingerprint = fingerprint, sampleKind = "live_playback")
    }
    private fun unresolved(store: SpeechQualityStore, task: SpeechQualityTask = recording()) {
        assertTrue(store.enqueue(task, FloatArray(4_800) { .1f }))
        store.finish(store.claim("first")!!, "uncertain", "", observation = SpeechQualityObservation("uncertain"), reason = "expected_unknown")
    }
    private fun review(store: SpeechQualityStore, word: String = "佐藤") = SpeechQualityEvidencePolicy.reviews(store.read()).first { it.word == word }

    @Test fun aRelatedReadingWakesRetainedAudioOnceAndNeverCountsASecondPlayback() {
        val store = store(); unresolved(store)
        val original = store.read().evidence.single().task
        assertTrue(store.audioDirectory.resolve(original.pcm!!).isFile)
        store.syncEvidence(); assertTrue(store.read().tasks.isEmpty())
        store.addUserReading("天気", "てんき")
        store.syncEvidence(); assertTrue("Unrelated dictionary changes do not rerun this PCM", store.read().tasks.isEmpty())
        val review = review(store)
        store.confirmReview(review.id, review.evidenceId, "さとう")
        store.syncEvidence(); store.syncEvidence()
        val task = store.claim("recheck")!!
        assertEquals(original.id, task.id)
        assertEquals(original.captureId, task.captureId)
        assertEquals(original.evidenceFingerprint, task.evidenceFingerprint)
        assertEquals("evidence_recheck", task.sampleKind)
        assertFalse(SpeechQualityMeasurement.isLive(task, fingerprint))
        store.finish(task, "verified", "", observation = SpeechQualityObservation("correct"))
        val state = store.read()
        assertEquals(1L, state.study.originals)
        assertEquals(1L, state.study.uncertain)
        assertEquals(0L, state.study.correct)
        assertEquals(0, state.checked)
        assertEquals(0, state.originalChecked)
        assertEquals(1, state.recorded)
        assertEquals(1, state.evidence.single().rechecks)
        assertEquals("verified", state.evidence.single().outcome)
        assertFalse(store.audioDirectory.resolve(original.pcm).exists())
        store.syncEvidence(); assertTrue(store.read().tasks.isEmpty())
    }

    @Test fun aConfirmationIsNotServedBeforeProofAndContextScopeCannotLeak() {
        val store = store(); unresolved(store)
        val review = review(store)
        store.confirmReview(review.id, review.evidenceId, "さとう")
        val state = store.read(); val rule = state.rules.single()
        assertTrue(rule.pendingProof)
        assertEquals(listOf(review.scopeSource), rule.scopeSources)
        assertNull(SpeechQualitySnapshot(fingerprint, state.rules).decision(review.scopeSource, review.scopeSource))
        assertNotNull(SpeechQualityEvidencePolicy.reference(state, recording()))
        assertNull(SpeechQualityEvidencePolicy.reference(state, recording(source = "佐藤さんが来ます。")))
        val proven = rule.copy(pendingProof = false, proofSources = listOf(SpeechQualityTransfers.contextKey(review.scopeSource)))
        val snapshot = SpeechQualitySnapshot(fingerprint, listOf(proven))
        assertEquals("さとうさんです。", snapshot.decision(review.scopeSource, review.scopeSource)?.nativeText)
        assertNull(snapshot.decision("佐藤さんが来ます。", "佐藤さんが来ます。"))
        val plans = SpeechQualityUserReadings.plans(state)
        assertEquals(1, plans.size)
        assertTrue("Scoped readings need a valid real-sentence proof plan", plans.single().cases.isNotEmpty())
        assertTrue(plans.single().cases.all { it.source == review.scopeSource })
    }

    @Test fun recheckingTheSameBadRecordingCannotCountAsTwoRollbackFailures() {
        val store = store()
        store.update { it.rules += SpeechQualityRule("auto", fingerprint, "佐藤さんです。", "佐藤さんです。",
            SpeechQualityProfile("さとうさんです。", 7), "auto", 1) }
        unresolved(store, recording().copy(appliedRule = "auto"))
        store.update { it.evidence[0] = it.evidence[0].copy(evaluationKey = "older-evaluator") }
        store.syncEvidence()
        val task = store.claim("again")!!
        store.finish(task, "mismatch", "")
        assertEquals(0, store.read().rules.single().failures)
        assertTrue(store.read().rules.single().active)
    }

    @Test fun anAnswerChangedDuringInspectionCannotCommitAnOldCandidate() {
        val store = store(); unresolved(store)
        val review = review(store)
        store.confirmReview(review.id, review.evidenceId, "さとう")
        store.syncEvidence()
        val task = store.claim("worker")!!
        val assessed = task.copy(assessmentKey = SpeechQualityEvidencePolicy.key(store.read(), task))
        store.addUserReading("佐藤", "さどう")
        val candidate = SpeechQualityRule("stale", fingerprint, task.source, task.nativeText, SpeechQualityProfile("さとうさんです。", 7), "auto", 1)
        store.finish(assessed, "improved", "", candidate)
        assertTrue(store.read().rules.none { it.id == "stale" })
        assertEquals(0, store.read().evidence.single().rechecks)
        assertEquals("", store.read().tasks.single().owner)
    }

    @Test fun groupingPrioritizesRepeatedWordsAndPostponingDoesNotTeachAReading() {
        val store = store()
        repeat(3) { unresolved(store, recording(it)) }
        unresolved(store, recording(10, "鈴木さんです。"))
        val reviews = SpeechQualityEvidencePolicy.reviews(store.read())
        assertEquals("佐藤", reviews.first().word)
        assertEquals(3, reviews.first().occurrences)
        assertTrue(reviews.size <= 3)
        store.postponeReview(reviews.first().id)
        assertTrue(store.read().rules.isEmpty())
        assertTrue(SpeechQualityEvidencePolicy.reviews(store.read()).none { it.word == "佐藤" })
        assertEquals(4, store.read().evidence.size)
    }

    @Test fun audioExpiryAndExplicitDeletionPreserveOnlyThePromisedData() {
        val store = store(); unresolved(store)
        store.update { store.prune(it, System.currentTimeMillis() + SpeechQualityPolicy.RETENTION_MS + 1_000) }
        assertNull(store.read().evidence.single().task.pcm)
        assertTrue(SpeechQualityEvidencePolicy.reviews(store.read()).isNotEmpty())
        store.addUserReading("天気", "てんき")
        store.clearPending()
        assertTrue(store.read().evidence.isEmpty())
        assertEquals(1, store.read().rules.size)
        assertTrue(store.audioDirectory.listFiles().orEmpty().isEmpty())
    }

    @Test fun evidenceKeepsAtMostThreeCopiesOfTheSameSentence() {
        val store = store(); repeat(5) { unresolved(store, recording(it)) }
        assertEquals(3, store.read().evidence.size)
        assertEquals(3, store.audioDirectory.listFiles().orEmpty().size)
        assertEquals(5L, store.read().study.originals)
    }

    @Test fun theLedgerIsBoundedAndOldPrivateTextExpires() {
        val store = store()
        val now = System.currentTimeMillis()
        store.update { state ->
            repeat(300) { n ->
                val task = recording(n, "佐藤さんの項目$n", now - n)
                state.evidence += SpeechQualityEvidence(task.id, task.copy(pcm = null), "expected_unknown", now, "old")
            }
            store.prune(state, now)
        }
        assertEquals(256, store.read().evidence.size)
        store.update { store.prune(it, now + SpeechQualityPolicy.TEXT_RETENTION_MS + 1_000) }
        assertTrue(store.read().evidence.isEmpty())
    }

    @Test fun aLeaseCannotKeepAnExpiredEvidenceRecordOrItsRecheck() {
        val store = store()
        val item = recording()
        unresolved(store, item)
        val deadline = item.createdAt + SpeechQualityPolicy.TEXT_RETENTION_MS
        store.update {
            it.tasks += item.copy(evidenceId = item.id, owner = "active", leaseUntil = deadline + 120_000)
        }
        val expired = store.readWithRetention(deadline)
        assertTrue(expired.tasks.isEmpty())
        assertTrue(expired.evidence.isEmpty())
        assertTrue(store.audioDirectory.listFiles().orEmpty().isEmpty())
        store.finish(item.copy(owner = "active", evidenceId = item.id), "uncertain", "")
        assertTrue(store.read().evidence.isEmpty())
    }

    @Test fun modelIdentifiersAreOneQuestionAndExplicitGlobalSingleCharacterWordsRespectBoundaries() {
        val store = store(); unresolved(store, recording(source = "ozaki2を使います。"))
        val questions = SpeechQualityEvidencePolicy.reviews(store.read())
        assertTrue(questions.any { it.word == "ozaki2" })
        assertFalse(questions.any { it.word == "2" || it.word == "ozaki" })
        val rule = SpeechQualityRule("name", fingerprint, "林", "林", SpeechQualityProfile("はやし", 7), "user", 1,
            reviewConfirmed = true, proofSources = listOf(speechQualityHash("proof")))
        val snapshot = SpeechQualitySnapshot(fingerprint, listOf(rule))
        assertNotNull(snapshot.decision("林さんです。", "林さんです。"))
        assertNull(snapshot.decision("森林です。", "森林です。"))
    }

    @Test fun unchangedLowConfidenceEvidenceCannotRunForever() {
        val store = store(); unresolved(store)
        store.update { it.evidence[0] = it.evidence[0].copy(evaluationKey = "older-evaluator") }
        store.syncEvidence()
        val task = store.claim("once")!!
        store.finish(task.copy(assessmentKey = SpeechQualityEvidencePolicy.key(store.read(), task)), "uncertain", "",
            reason = "phone_uncertain")
        repeat(4) { store.syncEvidence() }
        assertTrue(store.read().tasks.isEmpty())
        assertEquals(1, store.read().evidence.single().rechecks)
        assertEquals("phone_uncertain", store.read().evidence.single().reason)
    }

    @Test fun evaluatorMigrationKeepsThePlaybackEpochButANewGeneratorDoesNot() {
        val store = store(); unresolved(store)
        val teacher = store.addUserReading("天気", "てんき")
        assertEquals(fingerprint, store.adoptGeneration("render-one", compatibleLegacy = fingerprint))
        assertEquals(1L, store.read().study.originals)
        assertEquals(fingerprint, store.read().evidence.single().task.evidenceFingerprint)
        assertEquals(fingerprint, store.adoptGeneration("render-one"))
        assertEquals("render-two", store.adoptGeneration("render-two", compatibleLegacy = fingerprint))
        assertEquals(0L, store.read().study.originals)
        assertEquals(fingerprint, store.read().study.previous?.fingerprint)
        assertEquals(fingerprint, store.read().evidence.single().task.evidenceFingerprint)
        assertTrue(store.read().rules.any { it.id == teacher && it.active && it.profile.nativeText == "てんき" })
    }

    @Test fun originalOrthographySurvivesNormalizationWithoutInventingAmbiguousMappings() {
        assertEquals("歴史です。", SpeechQualityOrigins.source("歴史です。", "れきしです。"))
        assertEquals("歴史です。", SpeechQualityOrigins.source("歴史です。天気です。", "れきしです。"))
        assertNull(SpeechQualityOrigins.source("歴史です。歴史です。", "れきしです。"))
        assertNull(SpeechQualityOrigins.source("全く別の文章です。", "れきしです。"))
    }

    @Test fun unrelatedCompoundsAndAmbiguousNativeMappingsCannotReceiveANewGlobalReading() {
        val rule = SpeechQualityRule("review", fingerprint, "人気", "人気", SpeechQualityProfile("にんき", 7), "user", 1,
            reviewConfirmed = true, proofSources = listOf(speechQualityHash("proof")))
        val snapshot = SpeechQualitySnapshot(fingerprint, listOf(rule))
        assertNull(snapshot.decision("大人気です。", "大人気です。"))
        assertNotNull(snapshot.decision("人気です。", "人気です。"))
        val aliasRule = rule.copy(source = "橋", aliases = listOf("橋"), nativeAliases = listOf("はし"))
        assertNull(SpeechQualitySnapshot(fingerprint, listOf(aliasRule)).decision("橋と箸です。", "はしとはしです。"))
    }

    @Test fun auditFlowCanResolveRetainedUncertaintyUsingANewAuthoritativeReading() = runBlocking<Unit> {
        val store = store()
        val task = recording()
        val pcm = FloatArray(24_000) { (.1 * kotlin.math.sin(it * 2 * Math.PI * 200 / 24_000)).toFloat() }
        store.enqueue(task, pcm)
        val kana = "さとうさんです"
        fun auditor() = SpeechQualityAuditor(RuntimeEnvironment.getApplication(), store, { true },
            renderOverride = { _, _, _ -> error("A retained original must not be re-synthesized") },
            recognizeOverride = { "佐藤さんです" to SpeechQualityReading.canonical(kana) },
            phonemeOverride = { SpeechQualityPhones(SpeechQualityPhonemes.expected(SpeechQualityReading.canonical(kana))!!, .99f, .99f) })
        auditor().run(maxTasks = 1, seed = false)
        assertEquals("expected_unknown", store.read().evidence.single().reason)
        val review = review(store)
        store.confirmReview(review.id, review.evidenceId, "さとう")
        auditor().run(maxTasks = 1, seed = false)
        assertEquals("verified", store.read().evidence.single().outcome)
        assertEquals(1L, store.read().study.originals)
        assertEquals(1L, store.read().study.uncertain)
    }
}
