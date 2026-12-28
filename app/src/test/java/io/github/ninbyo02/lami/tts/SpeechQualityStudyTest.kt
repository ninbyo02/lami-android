package io.github.ninbyo02.lami.tts

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SpeechQualityStudyTest {
    private val f get() = SpeechQualityTransferFixtures
    private fun observation(actual: String, before: String? = null, source: String = "天気を調べます。", heldOut: Boolean = true) =
        SpeechQualityObservation(actual, generalized = true, heldOut = heldOut, before = before, sourceHash = SpeechQualityTransfers.contextKey(source))

    @Test fun pairedRatesIncludeRegressionsAndKeepUnknownPairsOutOfTheDenominator() {
        val study = SpeechQualityStudy(fingerprint = f.fingerprint)
        study.record(observation("correct", "error"), now = 1, day = 1)
        assertEquals(100.0, study.beforeRate!!, .001)
        assertEquals(0.0, study.actualRate!!, .001)
        study.record(observation("error", "correct", "天気の本です。"), now = 2, day = 1)
        study.record(observation("uncertain", "error"), now = 3, day = 1)
        assertEquals(3L, study.pairEligible)
        assertEquals(2L, study.pairs)
        assertEquals(1L, study.pairUncertain)
        assertEquals(1L, study.improved); assertEquals(1L, study.regressed)
        assertEquals(50.0, study.beforeRate!!, .001); assertEquals(50.0, study.actualRate!!, .001)
        assertTrue(study.valid()); assertFalse(study.enoughContexts)
    }

    @Test fun proofSentencesAreExcludedAndZeroSamplesNeverClaimAnImprovement() {
        val study = SpeechQualityStudy(fingerprint = f.fingerprint)
        study.record(observation("correct", "error", heldOut = false), now = 1, day = 1)
        assertEquals(1L, study.generalized); assertEquals(1L, study.proofExcluded)
        assertEquals(0L, study.pairs); assertNull(study.actualRate)
        assertEquals("awaiting_real_use_data", study.report().getString("status"))
        assertTrue(study.valid())
    }

    @Test fun recognitionRepairDoesNotHideAMissingSoundAndLowConfidenceDoesNotBecomeAnError() {
        val expected = SpeechQualityReading.reading("天気")!!
        val reference = SpeechQualityTransfers.reference("天気")!!
        val wave = SpeechQualityWave(48_000, .5f, .2f, 0, 0, 360f)
        assertEquals("error", SpeechQualityMeasurement.reading(expected, expected, f.phones("科学"), wave, reference))
        assertEquals("uncertain", SpeechQualityMeasurement.reading(expected, expected, f.phones("科学").copy(confidence = .1f), wave, reference))
        assertEquals("correct", SpeechQualityMeasurement.reading(expected, expected, f.phones("天気"), wave, reference))
    }

    @Test fun onlyConfirmedCurrentRealPlaybackCanEnterTheStudy() {
        val cap = "a".repeat(64); val context = "$cap:0"
        val task = SpeechQualityTask(speechQualityHash(f.fingerprint + context), f.fingerprint, "天気", "天気", 5, true,
            null, "file.pcm", context, 1, captureId = cap, evidenceFingerprint = f.fingerprint, sampleKind = "live_playback")
        assertTrue(SpeechQualityMeasurement.isLive(task, f.fingerprint))
        for (changed in listOf(task.copy(sampleKind = "test_playback"), task.copy(sampleKind = null), task.copy(confirmed = false),
            task.copy(pcm = null), task.copy(evidenceFingerprint = "old"), task.copy(context = "corpus:science"),
            task.copy(captureId = "b".repeat(64))))
            assertFalse(SpeechQualityMeasurement.isLive(changed, f.fingerprint))
    }

    @Test fun streamingMeasurementRetainsThePlayedSamplesWithoutChangingPauses() {
        val samples = SpeechQualityStreamSamples(limit = 8)
        val first = floatArrayOf(.1f, .2f, 0f)
        samples.add(first); first[0] = .9f
        samples.add(floatArrayOf(0f, .3f))
        assertArrayEquals(floatArrayOf(.1f, .2f, 0f, 0f, .3f), samples.finish()!!.qualitySamples(), 0f)
        samples.add(FloatArray(4))
        assertNull(samples.finish())
    }

    @Test fun metricsCommitOnceWithTheOwnedTaskAndAReplayIsNotAnOriginal() {
        val store = f.store(); val cap = "a".repeat(64); val context = "$cap:0"
        val task = SpeechQualityTask(speechQualityHash(f.fingerprint + context), f.fingerprint, "天気", "天気", 5, true,
            null, null, context, System.currentTimeMillis(), captureId = cap, evidenceFingerprint = f.fingerprint, sampleKind = "live_playback")
        store.enqueue(task, FloatArray(4_800) { .1f })
        val claim = store.claim("first")!!
        store.finish(claim, "retry", "retry", observation = observation("error", "error"))
        assertEquals(0L, store.read().study.originals)
        val next = store.claim("second")!!
        store.finish(claim, "verified", "stale", observation = observation("error", "error"))
        assertEquals(0L, store.read().study.originals)
        store.finish(next, "verified", "ok", observation = observation("correct", "error"))
        store.finish(next, "verified", "duplicate", observation = observation("correct", "error"))
        assertEquals(1L, store.read().study.originals)
        assertEquals(1L, store.read().study.pairs)
        val exported = store.writeStudyReport().readText()
        assertFalse(exported.contains("天気"))
        assertFalse(org.json.JSONObject(exported).has("contexts"))
        assertFalse(exported.contains(SpeechQualityTransfers.contextKey("天気を調べます。")))
    }

    @Test fun modelUpdatesKeepTheirMeasurementsInSeparateCohortsAndExportsContainNoContextHashes() {
        val original = SpeechQualityStudy(fingerprint = "old")
        val row = observation("correct", "error")
        original.record(row, now = 10, day = 1)
        assertFalse(original.report().toString().contains(row.sourceHash))
        val current = original.forModel("new")
        assertEquals(0L, current.originals); assertNull(current.beforeRate)
        val previous = checkNotNull(current.previous)
        assertEquals(1L, previous.pairs)
        assertEquals("old", previous.fingerprint)
    }

    @Test fun aTransferredReadingThatRegressesTwiceRollsBackOnlyTheGeneralization() = runBlocking<Unit> {
        val store = f.verifiedStore()
        repeat(2) { index ->
            val task = SpeechQualityTask(speechQualityHash("mismatch-$index"), f.fingerprint, "天気を調べます。", "てんきを学びます。",
                7, true, null, null, "unit", System.currentTimeMillis(), appliedRule = "parent", generalizedRuleIds = listOf("parent"))
            store.enqueue(task)
            val owned = store.claim("check-$index")!!
            store.finish(owned, "mismatch", "known wrong phone")
        }
        val rule = store.read().rules.single()
        assertTrue(rule.active)
        assertEquals("deferred", rule.transfer!!.status)
        val snapshot = SpeechQualitySnapshot(f.fingerprint, listOf(rule))
        assertNotNull(snapshot.decision(rule.source, rule.baselineNative))
        assertNull(snapshot.decision("天気を調べます。", "天気を調べます。"))
    }

    @Test fun auditorPairsActualPlaybackWithItsOriginalProfileAndExcludesTestAndNpuReplays() = runBlocking<Unit> {
        val store = f.verifiedStore()
        val source = "天気を調べます。"
        val original = SpeechQualityProfile(LamiSupertonicJapaneseText.nativeInput(source), 5, speed = 1.03f)
        repeat(3) { index ->
            val cap = speechQualityHash("capture-$index"); val context = "$cap:0"
            store.enqueue(SpeechQualityTask(speechQualityHash(f.fingerprint + context), f.fingerprint, source,
                "てんきを学びます。", 7, true, null, null, context, System.currentTimeMillis(), appliedRule = "parent",
                captureId = cap, evidenceFingerprint = f.fingerprint, sampleKind = if (index == 1) "test_playback" else "live_playback",
                generalizedRuleIds = listOf("parent"), comparisonProfile = original.copy(cpu = index != 2)), FloatArray(6_000) { .2f })
        }
        val rendered = mutableListOf<Pair<String, SpeechQualityProfile>>()
        val auditor = SpeechQualityAuditor(org.robolectric.RuntimeEnvironment.getApplication(), store, { true },
            renderOverride = { text, profile, _ ->
                rendered += text to profile
                SpeechQualityAuditor.Render(floatArrayOf(.8f), SpeechQualityWave(6_000, .5f, .2f, 0, 0, 360f), 100)
            }, recognizeOverride = { samples ->
                val text = if (samples[0] > .5f) "科学" else source
                text to SpeechQualityReading.reading(text, strict = false)
            }, phonemeOverride = { samples -> f.phones(if (samples[0] > .5f) "科学" else source) })
        auditor.run(maxTasks = 3, seed = false)
        assertEquals(listOf(source to original), rendered)
        val study = store.read().study
        assertEquals(2L, study.originals); assertEquals(1L, study.pairs)
        assertEquals(1L, study.improved); assertEquals(1L, study.pairUncertain)
        assertEquals(0.0, study.actualRate!!, .001)
    }
}
