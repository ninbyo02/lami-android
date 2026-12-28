package io.github.ninbyo02.lami.tts

import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SpeechQualityAdaptiveTest {
    private val fingerprint = "f".repeat(64)
    private fun store() = SpeechQualityStore(Files.createTempDirectory("adaptive-pronunciation-").toFile()).also {
        it.setCollectionEnabled(true)
        it.adoptFingerprint(fingerprint)
    }
    private fun phones(text: String) = SpeechQualityPhones(SpeechQualityPhonemes.expected(SpeechQualityReading.canonical(text))!!, .99f, .98f)
    private fun audio(pitch: Float = 360f, frames: Int = 48_000, clipped: Int = 0, jumps: Int = 0) =
        SpeechQualityAuditor.Render(floatArrayOf(0f), SpeechQualityWave(frames, .5f, .2f, clipped, 0, pitch, jumps), 100, 80)
    private fun assess(expected: String, spoken: String, rendered: SpeechQualityAuditor.Render = audio(),
        reference: SpeechQualityUserEvidence? = null) = SpeechQualityUserAssessment.inspect(0, 0,
        SpeechQualityReading.canonical(expected), expected, SpeechQualityReading.canonical(expected), phones(spoken), rendered, reference)

    @Test fun accurateWrittenTranscriptionCannotHideAMissingConsonant() {
        val result = assess("びょうしゃ", "りょうしゃ")
        assertFalse(result.passed)
        assertEquals("描写の誤った子音を、文字起こしの正しさで合格にしない", listOf("reading"), result.issues)
        assertTrue(SpeechQualityPhonemes.differences(result.expectedPhones, result.phones!!.phones).contains("by→ry"))
    }

    @Test fun numbersAreCheckedFromTheSavedKanaAndDistinguishShichiFromNana() {
        val expected = SpeechQualityReading.canonical("じゅうしちにち")
        val result = SpeechQualityUserAssessment.inspect(0, 0, expected, "十七日", null,
            phones("じゅうななにち"), audio())
        assertFalse(result.passed)
        assertTrue(result.issues.any { it.startsWith("reading") })
        assertTrue(SpeechQualityUserAssessment.inspect(0, 0, expected, "十七日", null,
            phones("じゅうしちにち"), audio()).passed)
    }

    @Test fun exactPhonemesWithLowConfidenceRemainUncertain() {
        val result = SpeechQualityUserAssessment.inspect(0, 0, SpeechQualityReading.canonical("ものがたり"), "物語", null,
            phones("ものがたり").copy(confidence = .5f), audio())
        assertEquals(listOf("phone_uncertain"), result.issues)
    }

    @Test fun decodingDoesNotInjectAnExpectedAnswerOrCollapseTheVowelsOfALongSound() {
        val vocab = MutableList(48) { "unused$it" }.also { it[0] = "PAD"; it[4] = "a"; it[7] = "e"; it[9] = "I"; it[46] = "pau" }
        val ids = listOf(0, 7, 7, 0, 7, 46, 9, 0, 4)
        val logits = FloatArray(ids.size * 48) { -12f }
        ids.forEachIndexed { frame, id -> logits[frame * 48 + id] = 12f }
        val result = SpeechQualityPhonemes.decode(logits, vocab)
        assertEquals("e e i a", result.phones)
        assertTrue(result.confidence > .99f)
        assertEquals("e e g a", SpeechQualityPhonemes.expected(SpeechQualityReading.canonical("えいが")))
        assertEquals("y u u u ts u", SpeechQualityPhonemes.expected(SpeechQualityReading.canonical("ゆううつ")))
    }

    @Test fun abruptPitchChangesAndClippingFailEvenWhenEveryPhoneIsCorrect() {
        assertTrue(assess("ものがたり", "ものがたり", audio(jumps = 1)).issues.contains("pitch_jump"))
        assertTrue(assess("ものがたり", "ものがたり", audio(clipped = 1)).issues.contains("clipping"))
        val base = assess("ものがたり", "ものがたり")
        assertTrue(assess("ものがたり", "ものがたり", audio(pitch = 600f), base).issues.contains("pitch"))
        assertTrue(assess("ものがたり", "ものがたり", audio(frames = 24_000), base).issues.contains("fast"))
    }

    @Test fun missingAudioIsNotApprovedAsFasterOrSmootherSpeech() {
        assertTrue(assess("ものがたり", "ものがたり", audio(frames = 0)).issues.contains("silent"))
        assertTrue(assess("ものがたり", "ものがたり", audio(pitch = 0f)).issues.contains("pitch_unknown"))
    }

    @Test fun moreCandidatesKeepEverySavedMoraAndPreferTheRelevantControls() {
        val store = store(); val id = store.addUserReading("物語", "ものがたり")
        val rule = store.read().rules.single { it.id == id }
        val candidates = SpeechQualityUserReadings.candidates(rule)
        assertTrue(candidates.size > 6)
        assertTrue(candidates.all { SpeechQualityUserReadings.validTuning("ものがたり", it) })
        assertTrue(candidates.any { it.steps == 9 })
        assertNotEquals(42, SpeechQualityUserReadings.candidates(rule, setOf("pitch_jump")).first().actualSeed)
        assertEquals(.97f, SpeechQualityUserReadings.candidates(rule, setOf("fast")).first().actualSpeed)
        assertFalse(SpeechQualityUserReadings.validTuning("ものがたり", SpeechQualityProfile("ものがり", 7)))
        assertFalse(SpeechQualityUserReadings.validTuning("ものがたり", SpeechQualityProfile("ものがたり", 7, speed = 1.2f)))
    }

    private fun auditor(store: SpeechQualityStore, calls: MutableList<SpeechQualityProfile>,
        wrongBaseline: Boolean = false, interruptAt: Int? = null): SpeechQualityAuditor {
        val responses = mutableListOf<String>()
        return SpeechQualityAuditor(RuntimeEnvironment.getApplication(), store, { true },
            renderOverride = { _, profile, _ ->
                if (interruptAt != null && calls.size == interruptAt) throw CancellationException("会話を優先")
                calls += profile
                responses += if (wrongBaseline && profile.steps == 7 && profile.actualSeed == 42)
                    profile.nativeText.replace("ものがたり", "ものがり").replace("モノガタリ", "モノガリ") else profile.nativeText
                audio().copy(pcm = floatArrayOf(responses.lastIndex.toFloat()))
            }, recognizeOverride = { responses[it.single().toInt()].let { text -> text to SpeechQualityReading.canonical(text) } },
            phonemeOverride = { phones(responses[it.single().toInt()]) })
    }

    @Test fun interruptedInspectionResumesFromTheNextCaseAcrossStoreAndWorkerRestarts() = runBlocking {
        val store = store(); store.addUserReading("物語", "ものがたり"); store.requestUserAudit()
        val calls = mutableListOf<SpeechQualityProfile>()
        auditor(store, calls).run(maxTasks = 3, seed = false, importUserReadings = true)
        assertEquals(3, calls.size)
        assertEquals("再検査待ち", store.read().userChecks.single().statusLabel)
        val reopened = SpeechQualityStore(store.directory)
        auditor(reopened, calls).run(maxTasks = 5, seed = false, importUserReadings = true)
        assertEquals(8, calls.size)
        assertEquals("verified", reopened.read().userChecks.single().status)
        assertEquals(8, reopened.read().userChecks.single().progress!!.baseline.size)
        assertNull(reopened.read().rules.single().tuning)
    }

    @Test fun autoAdoptionWaitsForAllContextsAndBothRepeatsAndKeepsTheReading() = runBlocking {
        val store = store(); store.addUserReading("物語", "ものがたり")
        val calls = mutableListOf<SpeechQualityProfile>()
        auditor(store, calls, wrongBaseline = true).run(maxTasks = 12, seed = false, importUserReadings = true)
        assertNull(store.read().rules.single().tuning)
        assertTrue(store.read().userChecks.single().progress!!.failures.containsKey("reading_missing"))
        auditor(store, calls, wrongBaseline = true).run(maxTasks = 4, seed = false, importUserReadings = true)
        val state = store.read()
        assertEquals("improved", state.userChecks.single().status)
        assertEquals(8, state.userChecks.single().progress!!.passed.size)
        assertEquals("ものがたり", state.rules.single().profile.nativeText)
        assertEquals(5, state.rules.single().tuning!!.steps)
        val decision = SpeechQualitySnapshot(fingerprint, state.rules).decision("物語", "物語")!!
        assertEquals(5, decision.steps)
    }

    @Test fun capturedConversationAddsStableRealContextsWithoutTakingAnotherWordsCorrection() {
        val store = store(); store.addUserReading("物語", "ものがたり")
        store.addUserReading("短い物語", "みじかいものがたり")
        val id = speechQualityHash("conversation")
        store.enqueue(SpeechQualityTask(id, fingerprint, "物語をおはなしします。", "ものがたりをおはなしします。", 7,
            true, null, null, "actual", System.currentTimeMillis(), captureId = "reply", evidenceFingerprint = fingerprint))
        val plans = SpeechQualityUserReadings.plans(store.read())
        val check = plans.single { it.word == "物語" }
        assertTrue(check.cases.any { it.label == "実際の発話1" })
        store.syncUserChecks(fingerprint, plans)
        store.update { it.tasks.removeAll { task -> task.captureId == "reply" } }
        assertEquals(check.signature, SpeechQualityUserReadings.plans(store.read()).single { it.word == "物語" }.signature)
        store.enqueue(SpeechQualityTask(speechQualityHash("overlap"), fingerprint, "短い物語をおはなしします。", "", 7,
            true, null, null, "actual-2", System.currentTimeMillis(), captureId = "reply2", evidenceFingerprint = fingerprint))
        assertFalse(SpeechQualityUserReadings.plans(store.read()).single { it.word == "物語" }.cases.any { it.source.startsWith("短い物語") })
    }

    @Test fun cacheAndPlaybackUseTheSameSpeedAndSeedThatWereValidated() {
        val store = store(); val id = store.addUserReading("物語", "ものがたり")
        val before = SpeechQualitySnapshot(fingerprint, store.read().rules).decision("物語", "物語")!!
        val tuning = SpeechQualityProfile("モノガタリ", 9, speed = .97f, seed = 17)
        store.update { state -> state.rules[0] = state.rules[0].copy(tuning = tuning) }
        val decision = SpeechQualitySnapshot(fingerprint, store.read().rules).decision("物語", "物語")!!
        assertEquals(.97f, decision.speed); assertEquals(17, decision.seed); assertEquals(9, decision.steps)
        assertNotEquals(before.cacheSuffix, decision.cacheSuffix)
        val capture = SpeechQualityCapture(SpeechQualitySnapshot(fingerprint, store.read().rules), true)
        capture.offer("物語", "物語", 7, true, ChatReplyPcm.prepare(listOf(FloatArray(4800) { .1f })))
        capture.markComplete(); capture.playbackDrained(0); capture.finish()
        val part = capture.selected().single()
        assertEquals(id, part.ruleId); assertEquals(.97f, part.speechSpeed); assertEquals(17, part.voiceSeed)
    }

    @Test fun anOlderSeedsFailureCannotRollbackTheCurrentValidatedSettings() {
        val store = store(); val id = store.addUserReading("物語", "ものがたり")
        val tuning = SpeechQualityProfile("モノガタリ", 7, seed = 17)
        store.update { state -> state.rules[0] = state.rules[0].copy(tuning = tuning) }
        repeat(2) { n ->
            store.enqueue(SpeechQualityTask(speechQualityHash("old-$n"), fingerprint, "物語", "モノガタリ", 7, true,
                null, null, "old", System.currentTimeMillis(), appliedRule = id, voiceSeed = 42))
            store.finish(store.claim("worker")!!, "mismatch", "古い設定の音声")
        }
        assertEquals(tuning, store.read().rules.single().tuning)
    }

    @Test fun aPhraseUsingTwoSavedWordsDoesNotBlameAnUnidentifiedSingleRule() {
        val store = store(); store.addUserReading("科学", "かがく"); store.addUserReading("歴史", "れきし")
        val snapshot = SpeechQualitySnapshot(fingerprint, store.read().rules)
        val capture = SpeechQualityCapture(snapshot, true)
        capture.offer("科学と歴史", "科学と歴史", 7, true, ChatReplyPcm.prepare(listOf(FloatArray(4800) { .1f })))
        val part = capture.selected().single()
        assertNull(part.ruleId)
        assertEquals(2, part.ruleIds!!.size)
        store.record(capture)
        val task = store.read().tasks.single()
        assertEquals(2, task.appliedRuleIds!!.size)
        assertNotNull(task.expected)
        assertNull(task.appliedRule)
    }

    @Test fun changedSynthesisControlsRejectAnOlderWorkersCommit() {
        val store = store(); val id = store.addUserReading("物語", "ものがたり")
        store.syncUserChecks(fingerprint, SpeechQualityUserReadings.plans(store.read()))
        val claimed = store.claim("old")!!
        store.update { state -> state.rules[0] = state.rules[0].copy(tuning = SpeechQualityProfile("モノガタリ", 7, seed = 17)) }
        store.finishUserCheck(claimed, "improved", "古い設定の検査", SpeechQualityProfile("ものがたり", 5))
        assertEquals(17, store.read().rules.single { it.id == id }.tuning!!.actualSeed)
        assertEquals("pending", store.read().userChecks.single().status)
        assertNull(store.read().userChecks.single().progress)
    }

    @Test fun commitRejectsMissingIncompleteOrDuplicatedProofEvenWhenTheWorkerClaimsSuccess() = runBlocking {
        val store = store(); store.addUserReading("物語", "ものがたり")
        auditor(store, mutableListOf(), wrongBaseline = true).run(maxTasks = 12, seed = false, importUserReadings = true)
        val progress = store.read().userChecks.single().progress!!
        val claimed = store.claim("incorrect-success")!!
        val candidate = progress.candidate!!
        assertThrows(IllegalArgumentException::class.java) { store.finishUserCheck(claimed, "improved", "記録なし", candidate) }
        assertThrows(IllegalArgumentException::class.java) { store.finishUserCheck(claimed, "improved", "未完了", candidate, progress) }
        assertThrows(IllegalArgumentException::class.java) { store.finishUserCheck(claimed, "improved", "重複", candidate,
            progress.copy(passed = progress.passed + progress.passed)) }
        assertNull(store.read().rules.single().tuning)
        assertEquals("ものがたり", store.read().rules.single().profile.nativeText)
    }

    @Test fun corruptDerivedCheckpointsResetOnlyInspectionMetadata() = runBlocking {
        val store = store(); store.addUserReading("物語", "ものがたり")
        auditor(store, mutableListOf()).run(maxTasks = 2, seed = false, importUserReadings = true)
        val file = store.directory.resolve("state.json")
        val json = com.google.gson.JsonParser.parseString(file.readText()).asJsonObject
        val baseline = json.getAsJsonArray("userChecks")[0].asJsonObject.getAsJsonObject("progress").getAsJsonArray("baseline")
        baseline[1].asJsonObject.addProperty("caseIndex", 0)
        file.writeText(json.toString())
        val recovered = store.read()
        assertTrue(recovered.enabled)
        assertTrue(recovered.userChecks.isEmpty())
        assertEquals("ものがたり", recovered.rules.single().profile.nativeText)
    }

    @Test fun sourceEiAndOuAllowBothRealizationsWithoutDroppingAMora() {
        val nature = SpeechQualityPhonemes.expected(SpeechQualityReading.canonical("ねいちゃーりも"), "ねいちゃーりも")!!
        assertTrue(SpeechQualityPhonemes.matches(nature, "n e i ch a a r i m o"))
        assertTrue(SpeechQualityPhonemes.matches(nature, "n e e ch a a r i m o"))
        assertFalse(SpeechQualityPhonemes.matches(nature, "n e ch a a r i m o"))
        assertEquals("", SpeechQualityPhonemes.differences(nature, "n e i ch a a r i m o"))
        val summary = SpeechQualityPhonemes.expected(SpeechQualityReading.canonical("ようやく"), "ようやく")!!
        assertTrue(SpeechQualityPhonemes.matches(summary, "y o o y a k u"))
        assertTrue(SpeechQualityPhonemes.matches(summary, "y o u y a k u"))
        assertFalse(SpeechQualityPhonemes.matches(summary, "y o y a k u"))
    }

    @Test fun explicitLongVowelsAndThreeSuccessiveVowelsRemainExact() {
        val explicit = SpeechQualityPhonemes.expected(SpeechQualityReading.canonical("ねえ"), "ねえ")!!
        assertFalse(SpeechQualityPhonemes.matches(explicit, "n e i"))
        val three = SpeechQualityPhonemes.expected(SpeechQualityReading.canonical("ゆううつ"), "ゆううつ")!!
        assertEquals("y u u u ts u", three)
        assertFalse(SpeechQualityPhonemes.matches(three, "y u u ts u"))
        val luck = SpeechQualityPhonemes.expected(SpeechQualityReading.canonical("こううん"), "こううん")!!
        assertTrue(SpeechQualityPhonemes.matches(luck, "k o o u N"))
        assertFalse(SpeechQualityPhonemes.matches(luck, "k o o o N"))
        val resolution = SpeechQualityPhonemes.expected(SpeechQualityReading.canonical("えいい"), "えいい")!!
        assertTrue(SpeechQualityPhonemes.matches(resolution, "e e i"))
        assertFalse(SpeechQualityPhonemes.matches(resolution, "e e e"))
    }

    @Test fun aSavedSubjectPhraseIsInspectedInGrammaticalSentences() {
        val store = store(); store.addUserReading("Nature Remoが", "ねいちゃーりもが")
        val check = SpeechQualityUserReadings.plans(store.read()).single()
        assertEquals(4, check.cases.size)
        assertTrue(check.cases.any { it.source == "Nature Remoがうごきます。" })
        assertTrue(check.cases.any { it.source == "Nature Remoがたいおうします。" })
        assertFalse(check.cases.any { it.source.contains("がについて") || it.source.contains("がです") })
        assertTrue(check.cases.all { it.phoneReference(check.reading)!!.contains("e/i") })
    }

    @Test fun searchIncludesExistingMixedKanaFixesAndLongMarksWithoutChangingTheSavedMorae() {
        val rule = SpeechQualityRule("vowels", fingerprint, "憂鬱", "ユウうつ", SpeechQualityProfile("ゆううつ", 7), "user", 1)
        val candidates = SpeechQualityUserReadings.candidates(rule)
        assertTrue(candidates.any { it.nativeText == "ユウうつ" })
        assertTrue(candidates.any { it.nativeText == "ユーウツ" || it.nativeText == "ゆーうつ" })
        assertTrue(candidates.all { SpeechQualityReading.canonical(it.nativeText) == SpeechQualityReading.canonical("ゆううつ") })
        assertFalse(candidates.any { SpeechQualityReading.canonical(it.nativeText) == SpeechQualityReading.canonical("ゆうつ") })
    }
}
