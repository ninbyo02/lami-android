package io.github.ninbyo02.lami.tts

import com.google.gson.JsonParser
import java.nio.file.Files
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SpeechQualityUserReadingsTest {
    private val fingerprint = "f".repeat(64)
    private fun store() = SpeechQualityStore(Files.createTempDirectory("user-reading-check-").toFile()).also {
        it.setCollectionEnabled(true)
        it.adoptFingerprint(fingerprint)
    }
    private fun sync(store: SpeechQualityStore) = store.read().let { state ->
        store.syncUserChecks(state.fingerprint, SpeechQualityUserReadings.plans(state))
    }
    /** Metadata tests use explicit complete proof fixtures; acoustic behavior is tested by the auditor tests. */
    private fun finishUser(store: SpeechQualityStore, task: SpeechQualityTask, status: String,
        tuning: SpeechQualityProfile? = null) {
        val check = store.read().userChecks.single { it.ruleId == task.userRuleId }
        val rows = (0..1).flatMap { round -> check.cases.mapIndexed { index, case ->
            val expected = case.phoneReference(check.reading)!!
            SpeechQualityUserEvidence(index, round, "", null, expected, SpeechQualityPhones(SpeechQualityPhonemes.preferred(expected), .99f, .99f),
                SpeechQualityWave(48_000, .5f, .2f, 0, 0, 360f), 100, 80, emptyList())
        } }
        store.finishUserCheck(task, status, "検査記録のテスト", tuning, SpeechQualityUserProgress(baseline = rows,
            candidate = tuning, passed = if (tuning == null) emptyList() else rows, rendered = rows.size * if (tuning == null) 1 else 2))
    }
    private fun verifyAll(store: SpeechQualityStore) {
        while (true) {
            val task = store.claim("test") ?: break
            finishUser(store, task, "verified")
        }
    }

    @Test fun importsEverySavedWordAndUsesTheSavedReadingRatherThanTheDictionary() {
        val store = store()
        val id = store.addUserReading("科学", "れきし")
        store.addUserReading("Nature Remo", "ねいちゃーりも")
        store.addUserReading("描写", "びょうしゃ")
        store.addUserReading("映画", "えいが")
        store.addUserReading("17日", "じゅうしちにち")
        store.addUserReading("生", "なま")
        sync(store)
        val state = store.read()
        assertEquals(6, state.userChecks.size)
        assertEquals(6, state.tasks.count { it.userRuleId != null })
        val science = state.userChecks.single { it.ruleId == id }
        assertEquals(4, science.cases.size)
        assertTrue(science.cases.all { it.input(SpeechQualityProfile(science.reading, 7)).contains("れきし") })
        for (word in listOf("Nature Remo", "描写", "映画")) assertEquals(word, 4, state.userChecks.single { it.word == word }.cases.size)
        for (word in listOf("17日", "生")) assertEquals(word, 1, state.userChecks.single { it.word == word }.cases.size)
        assertTrue(SpeechQualityUserReadings.candidates(state.rules.single { it.id == id }).all {
            SpeechQualityReading.canonical(it.nativeText) == SpeechQualityReading.canonical("れきし")
        })
    }

    @Test fun englishKanaKeepsDigraphsInTheManualPhonemeReference() {
        val store = store()
        store.addUserReading("software", "そふとうぇあ")
        sync(store)
        val check = store.read().userChecks.single()
        assertEquals(4, check.cases.size)
        assertEquals("s o f u t o w e a", check.cases.first().phoneReference(check.reading))
        assertTrue(check.cases.all { it.phoneReference(check.reading) != null })
        assertEquals("ソ|エ|イェ", SpeechQualityReading.canonical("そえいぇ"))
        assertEquals("ト|オ|エ|エ", SpeechQualityReading.canonical("とうえい"))
    }

    @Test fun englishSuggestionsIncludeKnownWordReadingsAndSkipUnknownIdentifiers() {
        assertEquals(listOf("なす"), SpeechQualityUserReadings.suggestions("ＮＡＳ"))
        assertEquals(listOf("ねいちゃーりも"), SpeechQualityUserReadings.suggestions("Nature Remo"))
        assertEquals(listOf("ぴんぐ", "ぴーえぬじー"), SpeechQualityUserReadings.suggestions("PNG"))
        assertEquals(listOf("じぇいそん"), SpeechQualityUserReadings.suggestions("JSON"))
        assertEquals(listOf("じーぴーゆー"), SpeechQualityUserReadings.suggestions("GPU"))
        for (word in listOf("NAS2", "UNKNOWN", "https://example.test/NAS", "舞台")) {
            assertTrue(word, SpeechQualityUserReadings.suggestions(word).isEmpty())
        }
    }

    @Test fun previewUsesTheDraftWithoutChangingTheSavedReadingOrChecks() {
        val store = store()
        store.addUserReading("NAS", "えぬえーえす")
        sync(store)
        val before = store.read()
        val preview = store.previewReading(fingerprint, "NAS", "なす")
        val source = JapaneseCodeSpeechText.normalize("NAS", preview)
        assertEquals("なす", preview.decision(source, LamiSupertonicJapaneseText.nativeInput(source))?.nativeText)
        val after = store.read()
        assertEquals("えぬえーえす", SpeechQualitySnapshot(fingerprint, after.rules).decision(source,
            LamiSupertonicJapaneseText.nativeInput(source))?.nativeText)
        assertEquals(before, after)
    }

    @Test fun englishTuningTriesKanaAndFiveOrSevenStepsFirst() {
        val store = store()
        store.addUserReading("ＮＡＳ", "なす")
        val rule = store.read().rules.single()
        val candidates = SpeechQualityUserReadings.candidates(rule)
        assertEquals(SpeechQualityProfile("なす", 7), SpeechQualityUserReadings.profile(rule))
        assertEquals(listOf(SpeechQualityProfile("ナス", 5), SpeechQualityProfile("ナス", 7),
            SpeechQualityProfile("なす", 5)), candidates.take(3))
        assertTrue(candidates.all { SpeechQualityReading.canonical(it.nativeText) == "ナ|ス" })
    }

    @Test fun registeredEnglishWordsReachTheManualReadingBeforeGenericCodeSpeech() {
        val store = store()
        store.addUserReading("NAS", "なす")
        store.addUserReading("GitHub", "ぎっとはぶ")
        store.addUserReading("Nature Remo", "ねいちゃーりも")
        val snapshot = SpeechQualitySnapshot(fingerprint, store.read().rules)
        val source = "GitHubとNASを確認します。"
        val projected = JapaneseCodeSpeechText.normalize(source, snapshot)
        assertEquals(source, projected)
        assertNotEquals(source, JapaneseCodeSpeechText.normalize(source))
        val native = LamiSupertonicJapaneseText.nativeInput(projected)
        assertTrue(snapshot.decision(projected, native)!!.nativeText.startsWith("ぎっとはぶとなす"))
        for (literal in listOf("NASA", "NAS2", "`NAS`", "https://example.test/NAS")) {
            assertEquals(literal, JapaneseCodeSpeechText.normalize(literal), JapaneseCodeSpeechText.normalize(literal, snapshot))
        }
        runBlocking<Unit> {
            kotlinx.coroutines.withContext(SpeechQualityCapture(snapshot, false)) {
                val stream = JapaneseSpeechStream()
                assertTrue(stream.append("Nature ").isEmpty())
                assertEquals(listOf("Nature Remoです。"), stream.append("Remoです。", final = true))
            }
        }
    }

    @Test fun allLight5PlaybackRoutesApplyTheSavedReading() {
        val runtime = SpeechQualityRuntime.Runtime(RuntimeEnvironment.getApplication())
        try {
            runtime.store.setCollectionEnabled(true)
            runtime.store.adoptFingerprint(fingerprint)
            runtime.store.addUserReading("Nature Remo", "ねいちゃーりも")
            runtime.store.addUserReading("Nature Remoが", "ねいちゃーりもが")
            runtime.refresh()

            val source = "Nature Remoが送信要求を受け付けました。"
            val native = LamiSupertonicJapaneseText.nativeInput(source)
            val modelIds = listOf(LamiSupertonicNpuBundle.CPU_MODEL_ID, LamiSupertonicNpuBundle.MODEL_ID,
                LamiSupertonicGpuBundle.MODEL_ID)
            for (modelId in modelIds) {
                val capture = checkNotNull(runtime.begin(modelId))
                val decision = checkNotNull(capture.decision(source, native))
                assertTrue(modelId, decision.nativeText.startsWith("ねいちゃーりもが"))
                assertTrue(modelId, decision.cpu)
                assertTrue(modelId, capture.collecting)
            }
            assertNull(runtime.begin(ANDROID_VOICE_MODEL_ID))

            runtime.setCollectionEnabled(false)
            val capture = checkNotNull(runtime.begin(LamiSupertonicGpuBundle.MODEL_ID))
            assertFalse(capture.collecting)
            assertEquals("ねいちゃーりも", capture.decision("Nature Remo", "Nature Remo")?.nativeText)
        } finally {
            runtime.scope.cancel()
            runtime.recorder.close()
        }
    }

    @Test fun all128WordsRemainVisibleRatherThanBeingTruncatedToASmallSample() {
        val store = store()
        store.update { state -> repeat(128) { n ->
            val word = "登録語$n"
            state.rules += SpeechQualityRule("rule-$n", fingerprint, word, word, SpeechQualityProfile("てすと", 7),
                "user", n.toLong(), listOf(word), listOf(word))
        } }
        sync(store)
        assertEquals(128, store.read().userChecks.size)
        assertEquals(128, store.read().tasks.size)
    }

    @Test fun repeatedRunsReuseResultsAndFullRecheckDoesNotEraseTheSavedDictionary() {
        val store = store(); store.addUserReading("描写", "びょうしゃ"); store.addUserReading("映画", "えいが")
        val rules = store.read().rules
        store.requestUserAudit(); sync(store); verifyAll(store)
        store.requestUserAudit(); sync(store)
        assertTrue(store.read().tasks.isEmpty())
        assertTrue(store.read().userChecks.all { it.status == "verified" })
        store.requestUserAudit(force = true); sync(store)
        assertEquals(2, store.read().tasks.size)
        assertTrue(store.read().userChecks.all { it.pending })
        assertEquals(rules, store.read().rules)
        val firstClaim = store.claim("first-batch")!!
        finishUser(store, firstClaim, "verified")
        sync(store) // A rescheduled job must not reset the same forced request again.
        assertEquals(1, store.read().userChecks.count { it.status == "verified" })
        assertEquals(1, store.read().tasks.size)
    }

    @Test fun editsAndUndoReplaceOnlyTheirOwnTargetsAndRejectOldWorkers() {
        val store = store(); val first = store.addUserReading("科学", "かがく")
        store.addUserReading("映画", "えいが"); sync(store); verifyAll(store)
        store.requestUserAudit(force = true); sync(store)
        val old = generateSequence { store.claim("old") }.first { it.userRuleId == first }
        val next = store.addUserReading("科学", "れきし")
        sync(store)
        store.finishUserCheck(old, "improved", "古い結果", SpeechQualityProfile("カガク", 5))
        assertFalse(store.read().userChecks.any { it.ruleId == first })
        assertEquals("れきし", store.read().userChecks.single { it.ruleId == next }.reading)
        assertNull(store.read().rules.single { it.id == next }.tuning)
        store.revoke(next); sync(store)
        assertEquals(listOf("映画"), store.read().userChecks.map { it.word })
        assertFalse(store.read().tasks.any { it.userRuleId == next })
    }

    @Test fun editedWordIsPendingWhileUnchangedWordsKeepTheirVerifiedResults() {
        val store = store(); store.addUserReading("科学", "かがく"); store.addUserReading("映画", "えいが")
        sync(store); verifyAll(store)
        store.addUserReading("科学", "れきし"); sync(store)
        assertEquals("verified", store.read().userChecks.single { it.word == "映画" }.status)
        assertEquals("pending", store.read().userChecks.single { it.word == "科学" }.status)
        assertEquals(1, store.read().tasks.size)
    }

    @Test fun aNewFullRecheckRequestCannotBeConsumedByThePreviousRunFinishing() {
        val store = store(); store.addUserReading("科学", "かがく")
        store.requestUserAudit(); sync(store)
        val previous = store.claim("previous")!!
        store.requestUserAudit(force = true)
        finishUser(store, previous, "verified")
        assertTrue(store.shouldResumeUserAudit())
        sync(store)
        assertEquals("pending", store.read().userChecks.single().status)
        assertEquals(1, store.read().tasks.size)
        assertEquals("かがく", store.read().rules.single().profile.nativeText)
    }

    @Test fun voiceChangesDiscardOnlyDerivedTargetsAndTuningAndPreserveRecordedAudio() {
        val store = store(); val id = store.addUserReading("科学", "かがく"); sync(store)
        val owned = store.claim("worker")!!
        finishUser(store, owned, "improved", SpeechQualityProfile("カガク", 5))
        val taskId = speechQualityHash("recording")
        store.enqueue(SpeechQualityTask(taskId, fingerprint, "こんにちは。", "こんにちは。", 5, true, null,
            null, "actual-chat", System.currentTimeMillis()), FloatArray(4800) { .1f })
        val next = store.adoptFingerprint("next-voice")
        assertTrue(next.userChecks.isEmpty())
        assertEquals(taskId, next.tasks.single().id)
        assertTrue(next.tasks.single().pcm != null)
        assertEquals("かがく", next.rules.single { it.id == id }.profile.nativeText)
        assertNull(next.rules.single { it.id == id }.tuning)
        sync(store)
        assertEquals(1, store.read().userChecks.size)
    }

    @Test fun tuningCannotChangeTheReadingAndImmediatelyInvalidatesThePreparedAudioKey() {
        val store = store(); val id = store.addUserReading("科学", "かがく"); sync(store)
        val before = store.read(); val task = store.claim("worker")!!
        assertThrows(IllegalArgumentException::class.java) {
            store.finishUserCheck(task, "improved", "誤った読み", SpeechQualityProfile("れきし", 5))
        }
        finishUser(store, task, "improved", SpeechQualityProfile("カガク", 5))
        val after = store.read()
        assertEquals(before.rules.single { it.id == id }.profile, after.rules.single { it.id == id }.profile)
        val oldSnapshot = SpeechQualitySnapshot(fingerprint, before.rules)
        val newSnapshot = SpeechQualitySnapshot(fingerprint, after.rules)
        assertEquals("カガク", newSnapshot.decision("科学", "科学")?.nativeText)
        assertEquals(5, newSnapshot.decision("科学", "科学")?.steps)
        assertNotEquals(SpeechQualityCapture(oldSnapshot, false, {}).cacheKey("科学", "科学"),
            SpeechQualityCapture(newSnapshot, false, {}).cacheKey("科学", "科学"))
        assertEquals("かがく", oldSnapshot.decision("科学", "科学")?.nativeText)
        store.requestUserAudit(force = true); sync(store)
        assertEquals(SpeechQualityProfile("カガク", 5), store.read().rules.single().tuning)
        assertEquals("かがく", store.read().rules.single().profile.nativeText)
    }

    @Test fun boundedQueueNeverEvictsActualChatRecordingsToMakeRoomForImportedWords() {
        val store = store(); store.addUserReading("科学", "かがく")
        store.update { state -> repeat(SpeechQualityPolicy.MAX_TASKS) { n ->
            state.tasks += SpeechQualityTask(speechQualityHash("record-$n"), fingerprint, "記録", "きろく", 5,
                true, null, null, "actual-$n", System.currentTimeMillis())
        } }
        store.requestUserAudit(); sync(store)
        assertEquals(1, store.read().userChecks.size)
        assertEquals(SpeechQualityPolicy.MAX_TASKS, store.read().tasks.size)
        assertTrue(store.shouldResumeUserAudit())
        store.finish(store.claim("free-one")!!, "verified", "一致")
        sync(store)
        assertNotNull(store.claim("priority")!!.userRuleId)
        assertEquals(SpeechQualityPolicy.MAX_TASKS - 1, store.read().tasks.count { it.userRuleId == null })
    }

    @Test fun workerLeasesSurviveRestartAndReclaimedResultsRejectTheOldOwner() {
        val store = store(); store.addUserReading("科学", "かがく"); sync(store)
        val first = store.claim("old", now = 1000)!!
        val reopened = SpeechQualityStore(store.directory)
        assertNull(reopened.claim("too-soon", now = 1001))
        val second = reopened.claim("new", now = 122_000)!!
        store.finishUserCheck(first, "verified", "古い結果")
        assertTrue(store.read().userChecks.single().pending)
        finishUser(reopened, second, "verified")
        assertEquals("verified", store.read().userChecks.single().status)
    }

    @Test fun clippingAndRepeatedMismatchesRollbackTuningWithoutDisablingTheManualReading() {
        val store = store(); val id = store.addUserReading("科学", "かがく"); sync(store)
        finishUser(store, store.claim("tune")!!, "improved", SpeechQualityProfile("カガク", 5))
        repeat(2) { n ->
            store.enqueue(SpeechQualityTask(speechQualityHash("mismatch$n"), fingerprint, "科学", "カガク", 5,
                true, null, null, "actual$n", System.currentTimeMillis(), appliedRule = id))
            store.finish(store.claim("actual$n")!!, "mismatch", "照合不一致")
        }
        assertTrue(store.read().rules.single().active)
        assertEquals("かがく", store.read().rules.single().profile.nativeText)
        assertNull(store.read().rules.single().tuning)
        assertEquals("deferred", store.read().userChecks.single().status)
        store.requestUserAudit(force = true); sync(store)
        finishUser(store, store.claim("again")!!, "improved", SpeechQualityProfile("カガク", 5))
        store.enqueue(SpeechQualityTask(speechQualityHash("clipping"), fingerprint, "科学", "カガク", 5,
            true, null, null, "actual-clip", System.currentTimeMillis(), appliedRule = id, captureId = "clip", clipped = true))
        assertNull(store.read().rules.single().tuning)
        assertEquals("かがく", store.read().rules.single().profile.nativeText)
    }

    @Test fun oldStateFilesLoadWithEmptyDerivedTargetsAndKeepTheirManualDictionary() {
        val store = store(); store.addUserReading("科学", "かがく")
        val file = store.directory.resolve("state.json")
        val old = JsonParser.parseString(file.readText()).asJsonObject
        for (name in listOf("userChecks", "userAuditRequested", "userAuditRequestId", "lastUserAuditRequest", "forceUserAudit")) old.remove(name)
        old.getAsJsonArray("rules").forEach { it.asJsonObject.remove("tuningFailures") }
        file.writeText(old.toString())
        val reopened = SpeechQualityStore(store.directory)
        assertTrue(reopened.read().enabled)
        assertTrue(reopened.read().userChecks.isEmpty())
        assertEquals("かがく", reopened.read().rules.single().profile.nativeText)
        sync(reopened)
        assertEquals(1, reopened.read().userChecks.size)
    }

    @Test fun resettingInvalidImportedMetadataKeepsTheDictionaryAndActualRecordings() {
        val store = store(); store.addUserReading("科学", "かがく"); sync(store)
        val actual = speechQualityHash("actual-audio")
        store.enqueue(SpeechQualityTask(actual, fingerprint, "こんにちは。", "こんにちは。", 5, true,
            null, null, "actual-chat", System.currentTimeMillis()), FloatArray(4800) { .1f })
        val saved = store.read().rules
        val file = store.directory.resolve("state.json")
        val data = JsonParser.parseString(file.readText()).asJsonObject
        data.getAsJsonArray("userChecks")[0].asJsonObject.addProperty("status", "unknown-new-format")
        file.writeText(data.toString())
        val recovered = SpeechQualityStore(store.directory).read()
        assertTrue(recovered.enabled)
        assertEquals(saved, recovered.rules)
        assertTrue(recovered.userChecks.isEmpty())
        assertEquals(actual, recovered.tasks.single().id)
        assertEquals(4800, SpeechQualityAudio.read(store.audioDirectory.resolve(recovered.tasks.single().pcm!!)).size)
        sync(store)
        assertEquals(1, store.read().userChecks.size)
    }

    private fun fakeAuditor(store: SpeechQualityStore, badCandidate: Boolean = false,
        beforeCandidate: (() -> Unit)? = null): SpeechQualityAuditor {
        val responses = mutableListOf<Pair<String, String?>>()
        return SpeechQualityAuditor(RuntimeEnvironment.getApplication(), store, { true },
            renderOverride = { _, profile, userSettings ->
                assertTrue(userSettings)
                if (profile.steps == 5) beforeCandidate?.invoke()
                val spoken = if (profile.steps == 7) profile.nativeText.replace("れきし", "かがく").replace("レキシ", "カガク") else profile.nativeText
                responses += spoken to SpeechQualityReading.canonical(spoken)
                SpeechQualityAuditor.Render(floatArrayOf(responses.lastIndex.toFloat()),
                    SpeechQualityWave(48_000, .5f, .2f, 0, 0, if (badCandidate && profile.steps != 7) 600f else 360f), 100)
            }, recognizeOverride = { responses[it.single().toInt()] }, phonemeOverride = {
                SpeechQualityPhones(SpeechQualityPhonemes.expected(responses[it.single().toInt()].second!!)!!, .99f, .99f)
            })
    }

    @Test fun auditorValidatesAllContextsBeforeAdoptingSameReadingTuning() = runBlocking {
        val store = store(); store.addUserReading("科学", "れきし")
        fakeAuditor(store).run(maxTasks = 24, seed = false, importUserReadings = true)
        assertEquals("improved", store.read().userChecks.single().status)
        assertEquals(4, store.read().userChecks.single().cases.size)
        assertEquals("れきし", store.read().rules.single().profile.nativeText)
        assertEquals(5, store.read().rules.single().tuning?.steps)
    }

    @Test fun auditorRejectsPitchChangesAndPreservesTheReadingWhenCandidatesFail() = runBlocking {
        val store = store(); store.addUserReading("科学", "れきし")
        fakeAuditor(store, badCandidate = true).run(maxTasks = 80, seed = false, importUserReadings = true)
        assertEquals("deferred", store.read().userChecks.single().status)
        assertNull(store.read().rules.single().tuning)
        assertEquals("れきし", store.read().rules.single().profile.nativeText)
    }

    @Test fun changingASavedReadingDuringSynthesisCannotCommitTheOldTuning() = runBlocking {
        val store = store(); store.addUserReading("科学", "れきし")
        var changed = false
        fakeAuditor(store, beforeCandidate = {
            if (!changed) { changed = true; store.addUserReading("科学", "かがく") }
        }).run(maxTasks = 16, seed = false, importUserReadings = true)
        assertEquals("かがく", store.read().rules.single { it.active }.profile.nativeText)
        assertNull(store.read().rules.single { it.active }.tuning)
        assertEquals("かがく", store.read().userChecks.single().reading)
    }
}
