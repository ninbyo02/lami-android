package io.github.ninbyo02.lami.tts

import com.google.gson.Gson
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SpeechQualityStoreTest {
    private val fingerprint = "f".repeat(64)
    private fun store() = SpeechQualityStore(Files.createTempDirectory("speech-quality-test").toFile()).also {
        it.setCollectionEnabled(true)
        it.adoptFingerprint(fingerprint)
    }
    private fun task(n: Int = 0, created: Long = System.currentTimeMillis()) = SpeechQualityTask(
        speechQualityHash("case:$n"), fingerprint, "検査項目$n", "てすと", 5, true, null,
        "${speechQualityHash("case:$n")}.pcm", "context:$n", created)

    @Test fun newStoreRequiresOptInAndPersistsTheChoice() {
        val directory = Files.createTempDirectory("speech-quality-first-start").toFile()
        val first = SpeechQualityStore(directory)
        assertFalse(first.read().enabled)
        assertFalse(first.enqueue(task(), FloatArray(2_500)))
        assertTrue(first.audioDirectory.listFiles().orEmpty().isEmpty())

        first.setCollectionEnabled(true)
        val reopened = SpeechQualityStore(directory)
        assertTrue(reopened.read().enabled)
        first.setCollectionEnabled(false)
        assertFalse(SpeechQualityStore(directory).enqueue(task(), FloatArray(2_500)))
        assertFalse(reopened.read().enabled)
    }

    @Test fun pendingTextExpiresAtThirtyDaysEvenWhenCollectionIsOff() {
        val store = store()
        val now = System.currentTimeMillis()
        val pending = task(created = now)
        val fresh = task(1, created = now + 60_000)
        assertTrue(store.enqueue(pending, FloatArray(2_500)))
        assertTrue(store.enqueue(fresh))
        store.setCollectionEnabled(false)

        val reopened = SpeechQualityStore(store.directory)
        val withoutAudio = reopened.readWithRetention(now + SpeechQualityPolicy.RETENTION_MS)
        assertEquals(pending.source, withoutAudio.tasks.first().source)
        assertNull(withoutAudio.tasks.first().pcm)
        assertFalse(reopened.audioDirectory.resolve(pending.pcm!!).exists())

        val deadline = now + SpeechQualityPolicy.TEXT_RETENTION_MS
        assertTrue(reopened.readWithRetention(deadline - 1).tasks.any { it.id == pending.id })
        assertFalse(reopened.readWithRetention(deadline).enabled)
        assertEquals(fresh.id, SpeechQualityStore(store.directory).read().tasks.single().id)
        assertFalse(store.directory.resolve("state.json").readText().contains(pending.source))
    }

    @Test fun queueSurvivesRestartAndStaleOwnerCannotCommitAfterReclaim() {
        val first = store(); first.enqueue(task(), FloatArray(4_800) { .1f })
        val reopened = SpeechQualityStore(first.directory)
        val claim = reopened.claim("old", now = 1000)!!
        assertNull(first.claim("other", now = 1001))
        val reclaimed = first.claim("new", now = 122_000)!!
        reopened.finish(claim, "verified", "古い実行")
        assertEquals(1, first.read().tasks.size)
        first.finish(reclaimed, "verified", "新しい実行")
        assertEquals(1, reopened.read().checked)
        assertTrue(reopened.read().tasks.isEmpty())
        assertTrue(first.audioDirectory.listFiles().orEmpty().isEmpty())
    }

    @Test fun retentionCapacityAndDailyQuotaAreBounded() {
        val store = store()
        repeat(60) { store.enqueue(task(it), FloatArray(2_500) { .1f }) }
        assertEquals(60, store.read().tasks.size)
        assertTrue(store.audioDirectory.listFiles().orEmpty().sumOf(File::length) <= SpeechQualityPolicy.MAX_AUDIO_BYTES)
        val one = store.claim("one", dailyLimit = 1)!!
        store.finish(one, "verified", "検査済み")
        assertNull(store.claim("two", dailyLimit = 1))
        assertNotNull(store.claim("manual", dailyLimit = Int.MAX_VALUE))
        store.enqueue(task(100, System.currentTimeMillis() - SpeechQualityPolicy.RETENTION_MS - 1), FloatArray(2_500))
        assertTrue(store.read().tasks.any { it.id == task(100).id && it.pcm == null })
    }

    @Test fun disableModelChangeAndCorruptionFailClosed() {
        val store = store(); store.enqueue(task(), FloatArray(2_500))
        val claim = store.claim("worker")!!
        store.setCollectionEnabled(false)
        store.finish(claim, "verified", "未適用")
        assertEquals(0, store.read().checked)
        assertNull(store.claim("disabled"))
        store.setCollectionEnabled(true)
        store.adoptFingerprint("new-model")
        store.finish(claim, "verified", "別モデル")
        assertEquals(0, store.read().checked)
        val stateFile = store.directory.resolve("state.json")
        stateFile.writeText("{broken")
        val unavailable = store.read()
        assertFalse(unavailable.enabled)
        assertTrue(unavailable.readFailed)
        assertNull(store.claim("corrupt"))
        assertEquals("{broken", stateFile.readText())
    }

    @Test fun invalidStateCannotBeOverwrittenOrPruneRecordings() {
        val store = store()
        val ruleId = store.addUserReading("描写", "びょうしゃ")
        val item = task()
        assertTrue(store.enqueue(item, FloatArray(2_500) { .1f }))
        val audio = store.audioDirectory.resolve(checkNotNull(item.pcm))
        val pcm = audio.readBytes()
        val stateFile = store.directory.resolve("state.json")
        val saved = stateFile.readText()
        val invalid = saved.replace("\"version\":2", "\"version\":99")
        assertNotEquals(saved, invalid)
        stateFile.writeText(invalid)

        assertFalse(store.read().enabled)
        var modified = false
        assertThrows(SpeechQualityStateReadException::class.java) {
            store.update { modified = true }
        }
        assertFalse(modified)
        assertThrows(SpeechQualityStateReadException::class.java) { store.readRequired() }
        assertThrows(SpeechQualityStateReadException::class.java) { store.clearPending() }
        assertEquals(invalid, stateFile.readText())
        assertArrayEquals(pcm, audio.readBytes())

        stateFile.writeText(saved)
        store.setCollectionEnabled(false)
        assertEquals(ruleId, store.read().rules.single().id)
        assertEquals(item.id, store.read().tasks.single().id)
        assertArrayEquals(pcm, audio.readBytes())
    }

    @Test fun unreadableStatePreservesRecordingsAndReportsUntilItCanBeReadAgain() {
        val store = store()
        val ruleId = store.addUserReading("描写", "びょうしゃ")
        val item = task()
        assertTrue(store.enqueue(item, FloatArray(2_500) { .1f }))
        val audio = store.audioDirectory.resolve(checkNotNull(item.pcm))
        val pcm = audio.readBytes()
        val report = store.writeStudyReport()
        val reportContent = report.readBytes()
        val stateFile = store.directory.resolve("state.json")
        val saved = store.directory.resolve("temporarily-unavailable.json")
        check(stateFile.renameTo(saved))
        check(stateFile.mkdir())
        try {
            assertFalse(store.read().enabled)
            assertNull(store.claim("waiting"))
            assertThrows(SpeechQualityStateReadException::class.java) { store.clearAudio() }
            assertThrows(SpeechQualityStateReadException::class.java) { store.writeStudyReport() }
            assertTrue(stateFile.isDirectory)
            assertArrayEquals(pcm, audio.readBytes())
            assertArrayEquals(reportContent, report.readBytes())
        } finally {
            check(stateFile.delete())
            check(saved.renameTo(stateFile))
        }

        assertEquals(ruleId, store.read().rules.single().id)
        assertEquals(item.id, store.claim("recovered")?.id)
        assertArrayEquals(pcm, audio.readBytes())
    }

    @Test fun invalidLegacyBackupDoesNotReplaceTheBaseFile() {
        val store = store()
        val ruleId = store.addUserReading("描写", "びょうしゃ")
        val base = store.directory.resolve("state.json")
        val saved = base.readBytes()
        val backup = store.directory.resolve("state.json.bak")
        backup.writeText("{broken")

        assertFalse(store.read().enabled)
        assertThrows(SpeechQualityStateReadException::class.java) { store.addUserReading("読書", "どくしょ") }
        assertArrayEquals(saved, base.readBytes())
        assertEquals("{broken", backup.readText())

        check(backup.delete())
        assertEquals(ruleId, store.read().rules.single().id)
    }

    @Test fun uncertainRecognitionDoesNotRevokeButRepeatedKnownMismatchesDo() {
        val store = store()
        val rule = SpeechQualityRule("auto", fingerprint, "描写", "描写", SpeechQualityProfile("びょうしゃ", 7), "auto", 1)
        store.update { it.rules += rule }
        repeat(3) { index ->
            val item = task(index).copy(pcm = null, appliedRule = rule.id)
            store.enqueue(item)
            val owned = store.claim("worker-$index")!!
            store.finish(owned, if (index == 0) "uncertain" else "mismatch", "照合結果")
            if (index < 2) assertTrue(store.read().rules.single().active)
        }
        assertFalse(store.read().rules.single().active)
        assertEquals(1, store.read().rollbacks)
    }

    @Test fun allOccurrencesStayQueuedAndCapacityFailureDoesNotEvictOldWork() {
        val store = store()
        store.enqueue(task(), FloatArray(2_500))
        store.enqueue(task(1).copy(source = task().source), FloatArray(2_500))
        assertEquals(2, store.read().tasks.size)
        store.update { state ->
            state.tasks.clear()
            state.tasks += (0 until SpeechQualityPolicy.MAX_TASKS).map { task(it).copy(pcm = null) }
        }
        assertFalse(store.enqueue(task(99_999)))
        assertEquals(SpeechQualityPolicy.MAX_TASKS, store.read().tasks.size)
        assertTrue(store.read().tasks.any { it.id == task().id })
        assertEquals(1, store.read().notRecorded)
        assertTrue(store.read().lastError.isNotBlank())
    }

    @Test fun explicitReadingsSurviveModelChangesButAutomaticProfilesMustBeRechecked() {
        val store = store()
        val id = store.addUserReading("描写", "びょうしゃ")
        store.update { it.rules += SpeechQualityRule("old-auto", fingerprint, "科学", "科学", SpeechQualityProfile("かがく", 7), "auto", 1) }
        val next = store.adoptFingerprint("next")
        assertEquals("next", next.rules.single { it.id == id }.fingerprint)
        val snapshot = SpeechQualitySnapshot(next.fingerprint, next.rules)
        val source = LamiSupertonicJapaneseText.split("描写").single()
        assertEquals("びょうしゃ", snapshot.decision(source, LamiSupertonicJapaneseText.nativeInput(source))?.nativeText)
        assertNull(snapshot.decision("科学", "科学"))
    }

    @Test fun undoTombstonesDoNotExhaustManualDictionaryAndAtomicBackupRecovers() {
        val store = store()
        repeat(SpeechQualityPolicy.MAX_RULES + 2) { store.revoke(store.addUserReading("描写", "びょうしゃ")) }
        val id = store.addUserReading("描写", "びょうしゃ")
        assertTrue(store.read().rules.any { it.id == id && it.active })
        val base = store.directory.resolve("state.json")
        check(base.renameTo(store.directory.resolve("state.json.bak")))
        assertTrue(SpeechQualityStore(store.directory).read().rules.any { it.id == id && it.active })
    }
    @Test fun stagedAudioCannotBeInspectedUntilPlaybackCompletesAndCrashRecoveryExcludesIt() {
        val store = store()
        val staged = task().copy(captureId = "reply", confirmed = false)
        store.enqueue(staged, FloatArray(2_500))
        assertNull(store.claim("too-soon"))
        store.finishCapture("reply", true)
        assertNotNull(store.claim("played"))
        assertEquals(1, store.read().recorded)
        val abandoned = task(1).copy(captureId = "abandoned", confirmed = false)
        store.enqueue(abandoned, FloatArray(2_500))
        SpeechQualityStore(store.directory).discardUnfinishedCaptures()
        assertFalse(store.read().tasks.any { it.id == abandoned.id })
        assertEquals(1, store.read().cancelled)
    }

    @Test fun audioDeletionAndExpiryKeepTheWholePendingTextAndItsCoverageStatus() {
        val store = store()
        val item = task().copy(captureId = "reply")
        store.enqueue(item, FloatArray(24_000 * 8) { .1f })
        assertTrue(store.read().tasks.single().pcm != null)
        assertEquals(24_000 * 8, SpeechQualityAudio.read(store.audioDirectory.resolve(item.pcm!!)).size)
        store.clearAudio()
        assertEquals(item.source, store.read().tasks.single().source)
        assertNull(store.read().tasks.single().pcm)
        assertEquals(1, store.read().audioUnavailable)
        val claimed = store.claim("replay")!!
        store.finish(claimed, "verified", "再合成の一致")
        assertEquals(0, store.read().originalChecked)
        assertEquals(1, store.read().replayChecked)
    }

    @Test fun failedStateWritesKeepAudioDuringClearFinishAndExpiry() {
        val store = store()
        val now = System.currentTimeMillis()
        val item = task(created = now)
        assertTrue(store.enqueue(item, FloatArray(2_500) { .1f }))
        val claim = checkNotNull(store.claim("worker", now))
        val audio = store.audioDirectory.resolve(checkNotNull(item.pcm))
        val recording = audio.readBytes()
        val stateFile = store.directory.resolve("state.json")
        val committedState = stateFile.readBytes()
        val blocked = store.directory.resolve("state.json.new")
        check(blocked.mkdir())

        val deadline = now + SpeechQualityPolicy.RETENTION_MS
        assertThrows(IOException::class.java) { store.clearAudio() }
        assertThrows(IOException::class.java) { store.finish(claim, "verified", "検査済み") }
        assertThrows(IOException::class.java) { store.readWithRetention(deadline) }
        assertArrayEquals(committedState, stateFile.readBytes())
        assertArrayEquals(recording, audio.readBytes())

        check(blocked.delete())
        val reopened = SpeechQualityStore(store.directory)
        assertEquals(item.pcm, reopened.readRequired().tasks.single().pcm)
        assertNull(reopened.readWithRetention(deadline).tasks.single().pcm)
        assertFalse(audio.exists())
    }

    @Test fun reopeningRecoversCleanupOnlyAfterTheStateRename() {
        val store = store()
        val removed = task()
        val retained = task(1)
        assertTrue(store.enqueue(removed, FloatArray(2_500)))
        assertTrue(store.enqueue(retained, FloatArray(2_500)))
        val removedFile = store.audioDirectory.resolve(checkNotNull(removed.pcm))
        val retainedFile = store.audioDirectory.resolve(checkNotNull(retained.pcm))
        val next = store.readRequired()
        next.tasks[0] = next.tasks[0].copy(pcm = null, audioUnavailable = "deleted")
        val pending = store.directory.resolve("state.json.new")
        pending.writeText(Gson().toJson(next))

        val beforeCommit = SpeechQualityStore(store.directory).readRequired()
        assertEquals(removed.pcm, beforeCommit.tasks.first().pcm)
        assertTrue(removedFile.isFile)

        Files.move(pending.toPath(), store.directory.resolve("state.json").toPath(), ATOMIC_MOVE)
        val afterCommit = SpeechQualityStore(store.directory).readRequired()
        assertEquals(removed.source, afterCommit.tasks.first().source)
        assertNull(afterCommit.tasks.first().pcm)
        assertFalse(removedFile.exists())
        assertTrue(retainedFile.isFile)
    }

    @Test fun failedAudioRemovalIsRetriedOnReopen() {
        val store = store()
        val item = task()
        assertTrue(store.enqueue(item, FloatArray(2_500)))
        val audio = store.audioDirectory.resolve(checkNotNull(item.pcm))
        val recording = audio.readBytes()
        check(audio.delete() && audio.mkdir())
        val blocked = audio.resolve("recording")
        blocked.writeBytes(recording)

        store.clearAudio()
        assertArrayEquals(recording, blocked.readBytes())
        assertNull(SpeechQualityStore(store.directory).readRequired().tasks.single().pcm)

        check(blocked.delete() && audio.delete())
        audio.writeBytes(recording)
        assertNull(SpeechQualityStore(store.directory).readWithRetention().tasks.single().pcm)
        assertFalse(audio.exists())
    }

    @Test fun uncommittedEvidenceRepairDoesNotRemoveReferencedAudio() {
        val store = store()
        val item = task().copy(captureId = "reply", sampleKind = "live_playback")
        assertTrue(store.enqueue(item, FloatArray(2_500)))
        store.finish(checkNotNull(store.claim("worker")), "uncertain", "")
        val audio = store.audioDirectory.resolve(checkNotNull(item.pcm))
        assertTrue(audio.isFile)
        val stateFile = store.directory.resolve("state.json")
        val invalidEvidence = stateFile.readText().replace("\"reason\":\"manual_uncertain\"", "\"reason\":\"unknown\"")
        stateFile.writeText(invalidEvidence)

        val reopened = SpeechQualityStore(store.directory)
        assertTrue(reopened.readRequired().evidence.isEmpty())
        assertTrue(audio.isFile)
        reopened.clearAudio()
        assertFalse(audio.exists())
    }

    @Test fun retryGoesToTheBackAndModelChangesDoNotEraseUninspectedRecordings() {
        val store = store()
        store.enqueue(task().copy(captureId = "first", evidenceFingerprint = fingerprint), FloatArray(2_500))
        store.enqueue(task(1).copy(captureId = "second"), FloatArray(2_500))
        store.finish(store.claim("first-try")!!, "retry", "候補の続き")
        assertEquals(task(1).id, store.claim("second-try")!!.id)
        val changed = store.adoptFingerprint("new-fingerprint")
        assertEquals(2, changed.tasks.size)
        assertTrue(changed.tasks.all { it.fingerprint == "new-fingerprint" })
        assertEquals(fingerprint, changed.tasks.first { it.id == task().id }.evidenceFingerprint)
    }

    @Test fun legacyQueueMigratesToConfirmedWithoutLosingAudio() {
        val store = store(); store.enqueue(task(), FloatArray(2_500))
        val file = store.directory.resolve("state.json")
        file.writeText(file.readText().replace("\"version\":2", "\"version\":1").replace("\"confirmed\":true", "\"confirmed\":false"))
        val reopened = SpeechQualityStore(store.directory)
        assertEquals(2, reopened.read().version)
        assertTrue(reopened.read().tasks.single().confirmed)
        reopened.finish(reopened.claim("migrated")!!, "verified", "旧版の実音声")
        assertEquals(1, reopened.read().originalChecked)
        assertEquals(0, reopened.read().replayChecked)
    }

    @Test fun confirmedPlaybackClippingRollsBackOnlyAutomaticRules() {
        val store = store()
        store.update { it.rules += SpeechQualityRule("auto", fingerprint, "科学", "科学", SpeechQualityProfile("かがく", 7), "auto", 1) }
        val item = task().copy(captureId = "reply", confirmed = false, appliedRule = "auto", clipped = true)
        store.enqueue(item, FloatArray(2_500))
        assertTrue(store.read().rules.single().active)
        store.finishCapture("reply", true)
        assertFalse(store.read().rules.single().active)
    }

    @Test fun unfinishedAtomicAudioFilesDoNotLeakAndCommittedBackupsRecover() {
        val store = store(); store.enqueue(task(), FloatArray(2_500) { .1f })
        val file = store.audioDirectory.resolve(task().pcm!!)
        check(file.renameTo(File(file.path + ".bak")))
        store.audioDirectory.resolve("orphan.pcm.new").writeBytes(ByteArray(100))
        store.update { store.prune(it) }
        assertEquals(2_500, SpeechQualityAudio.read(file).size)
        assertFalse(store.audioDirectory.resolve("orphan.pcm.new").exists())
        assertNotNull(store.read().tasks.single().pcm)
    }

}
