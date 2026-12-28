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
class SpeechQualityAutomaticTest {
    private val fingerprint = "f".repeat(64)
    private val expected = SpeechQualityReading.canonical("ものがたり")

    private fun store(applied: Boolean = false) = SpeechQualityStore(Files.createTempDirectory("automatic-reading-").toFile()).also {
        it.setCollectionEnabled(true)
        it.adoptFingerprint(fingerprint)
        if (applied) it.update { state -> state.rules += SpeechQualityRule("existing", fingerprint, "物語", "物語",
            SpeechQualityProfile("ものがたり", 7), "auto", 1) }
        it.enqueue(SpeechQualityTask(speechQualityHash("recording"), fingerprint, "物語", "ものがたり", 5, true,
            null, null, "diagnostic", System.currentTimeMillis(), appliedRule = "existing".takeIf { applied }))
    }

    private fun phones(spoken: String = "ものがたり", confidence: Float = .99f) = SpeechQualityPhones(
        SpeechQualityPhonemes.expected(SpeechQualityReading.canonical(spoken))!!, confidence, confidence)

    private suspend fun inspect(store: SpeechQualityStore, recognizedPhones: SpeechQualityPhones?, baselineTranscriptWrong: Boolean = false) {
        var renders = 0
        SpeechQualityAuditor(RuntimeEnvironment.getApplication(), store, { true },
            renderOverride = { _, _, _ ->
                renders++
                SpeechQualityAuditor.Render(floatArrayOf(renders.toFloat()),
                    SpeechQualityWave(if (renders == 1 && baselineTranscriptWrong) 40_000 else 50_000, .5f, .2f, 0, 0, 360f, 0), 100, 80)
            }, recognizeOverride = {
                if (baselineTranscriptWrong && it.single() == 1f) "ものがり" to SpeechQualityReading.canonical("ものがり")
                else "物語" to expected
            }, phonemeOverride = { recognizedPhones })
            .run(maxTasks = 1, seed = false)
    }

    @Test fun repairedWrittenTranscriptionDoesNotVerifyAMissingSound() = runBlocking<Unit> {
        val store = store()
        inspect(store, phones("ものがり"))
        assertEquals("ASRの補完で、欠けた音を正しく読めたことにしません", 0, store.read().checked)
        assertEquals(0, store.read().improved)
    }

    @Test fun candidateMustPassIndependentPhonesEvenWhenEveryTranscriptLooksCorrect() = runBlocking<Unit> {
        val store = store()
        inspect(store, phones("ものがり"), baselineTranscriptWrong = true)
        assertEquals("候補の文字起こしが合っても、音の欠けが残れば採用しません", 0, store.read().improved)
        assertTrue(store.read().rules.isEmpty())
    }

    @Test fun lowConfidencePhoneMismatchDoesNotVerifyOrRevokeAnExistingCorrection() = runBlocking<Unit> {
        val store = store(applied = true)
        repeat(2) { index ->
            if (index > 0) store.enqueue(SpeechQualityTask(speechQualityHash("uncertain-$index"), fingerprint,
                "物語", "ものがたり", 5, true, null, null, "diagnostic", System.currentTimeMillis(), appliedRule = "existing"))
            inspect(store, phones("ものがり", .1f))
        }
        val state = store.read()
        assertEquals(0, state.checked)
        assertEquals(2, state.deferred)
        assertTrue(state.rules.single().active)
        assertEquals(0, state.rules.single().failures)
    }

    @Test fun unsupportedPhoneEvidenceIsDeferredWithoutChangingTheReading() = runBlocking<Unit> {
        val store = store()
        inspect(store, null)
        assertEquals(0, store.read().checked)
        assertEquals(1, store.read().deferred)
        assertTrue(store.read().rules.isEmpty())
    }

    @Test fun matchingTranscriptionAndConfidentPhonesVerifyTheOriginalReading() = runBlocking<Unit> {
        val store = store()
        inspect(store, phones())
        assertEquals(1, store.read().checked)
        assertEquals(0, store.read().deferred)
        assertEquals(0, store.read().improved)
    }

    @Test fun disagreementBetweenRecognizersDoesNotRevokeACorrectPronunciation() = runBlocking<Unit> {
        val store = store(applied = true)
        inspect(store, phones(), baselineTranscriptWrong = true)
        val state = store.read()
        assertEquals(0, state.checked)
        assertEquals(1, state.deferred)
        assertEquals(0, state.rules.single().failures)
        assertTrue(state.rules.single().active)
    }

    private suspend fun inspectWithContextProsody(store: SpeechQualityStore, changesVoice: Boolean) {
        val profiles = mutableListOf<SpeechQualityProfile>()
        SpeechQualityAuditor(RuntimeEnvironment.getApplication(), store, { true },
            renderOverride = { _, profile, _ ->
                profiles += profile
                val quoted = '「' in profile.nativeText
                val pitch = if (!quoted) 300f else if (changesVoice && profile.steps == 7) 600f else 440f
                SpeechQualityAuditor.Render(floatArrayOf(profiles.lastIndex.toFloat()),
                    SpeechQualityWave(if (profile.steps == 5) 40_000 else 50_000, .5f, .2f, 0, 0, pitch, 0), 100, 80)
            }, recognizeOverride = {
                if (profiles[it.single().toInt()].steps == 5) "ものがり" to SpeechQualityReading.canonical("ものがり")
                else "物語" to expected
            }, phonemeOverride = { phones(if (profiles[it.single().toInt()].steps == 5) "ものがり" else "ものがたり") })
            .run(maxTasks = 1, seed = false)
    }

    @Test fun naturalQuoteProsodyUsesTheCorrespondingBaselineInsteadOfTheUnquotedPitch() = runBlocking<Unit> {
        val store = store()
        inspectWithContextProsody(store, changesVoice = false)
        assertEquals("括弧の前後で自然に高さが変わっても、同じ条件の元音声と比較します", 1, store.read().improved)
    }

    @Test fun aVoiceChangeWithinTheSameQuotedContextStillRejectsTheCandidate() = runBlocking<Unit> {
        val store = store()
        inspectWithContextProsody(store, changesVoice = true)
        assertEquals(0, store.read().improved)
        assertTrue(store.read().rules.isEmpty())
    }
}
