package io.github.ninbyo02.lami.infrared

import android.content.SharedPreferences
import io.github.ninbyo02.remotest.RemoSignal
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.concurrent.CancellationException

class AcSettingLearningStoreTest {
    private val signal = RemoSignal("us", 38, listOf(4500, 4500, 550, 1600, 550))
    private val endpoint = "http://192.168.52.85/messages"

    @Test fun startAndResumeRetainTargetModelCurrentStepAndAllDrafts() {
        val prefs = FakePreferences()
        val store = AcSettingLearningStore(prefs.preferences)
        val initial = store.loadOrCreate("device-a", "model-a", AcLearningMode.TEMPERATURE)
        val draft = store.saveDraft(initial, signal, endpoint, "温度▲")
        assertEquals(draft, AcSettingLearningStore(prefs.preferences).loadOrCreate("device-a", "model-a", AcLearningMode.TEMPERATURE))
        val accepted = store.confirm(draft, draft.captures.single().id)
        val selected = store.selectStep(accepted, initial.currentStepId)
        val retake = store.saveDraft(selected, signal, endpoint, "温度▼")
        assertEquals(2, retake.captures.size)
        assertTrue(retake.captures.first().confirmed)
        assertFalse(retake.captures.last().confirmed)
        assertEquals(retake, store.load("device-a", AcLearningMode.TEMPERATURE))
        assertThrows(IOException::class.java) { store.loadOrCreate("device-a", "changed-model", AcLearningMode.TEMPERATURE) }
        assertEquals(retake, store.load("device-a", AcLearningMode.TEMPERATURE))
    }

    @Test fun staleUpdateAndStaleConfirmationNeverReplaceNewDrafts() {
        val prefs = FakePreferences()
        val first = AcSettingLearningStore(prefs.preferences)
        val second = AcSettingLearningStore(prefs.preferences)
        val initial = first.loadOrCreate("device-a", null, AcLearningMode.TEMPERATURE)
        val draft = first.saveDraft(initial, signal, endpoint, "温度▲")
        assertThrows(IOException::class.java) { second.saveDraft(initial, signal, endpoint, "冷房") }
        val retake = second.saveDraft(draft, signal.copy(freq = 36), endpoint, "温度▼")
        val before = prefs.stored
        assertThrows(IOException::class.java) { first.confirm(draft, draft.captures.single().id) }
        assertEquals(before, prefs.stored)
        assertEquals(retake, first.load("device-a", AcLearningMode.TEMPERATURE))
    }

    @Test fun failedCommitRestoresOriginalDocumentEvenWhenPreferencesChangedItsMemoryFirst() {
        val prefs = FakePreferences()
        val store = AcSettingLearningStore(prefs.preferences)
        val initial = store.loadOrCreate("device-a", "model-a", AcLearningMode.SWING)
        val before = prefs.stored
        prefs.nextCommitSucceeds = false
        assertThrows(IOException::class.java) { store.saveDraft(initial, signal, endpoint, "スイング") }
        assertEquals(before, prefs.stored)
        assertEquals(initial, store.load("device-a", AcLearningMode.SWING))
        assertEquals(3, prefs.commits) // start + failed update + rollback
    }

    @Test fun invalidatedScreenCannotStartACommit() {
        val prefs = FakePreferences()
        val store = AcSettingLearningStore(prefs.preferences)
        val session = store.loadOrCreate("device-a", null, AcLearningMode.SWING)
        val draft = store.saveDraft(session, signal, endpoint, "スイング")
        val before = prefs.stored
        val commits = prefs.commits
        val invalidated = AcSettingLearningStore(prefs.preferences) { throw CancellationException() }

        assertThrows(CancellationException::class.java) { invalidated.confirm(draft, draft.captures.single().id) }
        assertThrows(CancellationException::class.java) { invalidated.loadOrCreate("device-b", null, AcLearningMode.SWING) }

        assertEquals(commits, prefs.commits)
        assertEquals(before, prefs.stored)
    }

    @Test fun failedFirstCommitRemovesOnlyTheAttemptedDocument() {
        val prefs = FakePreferences()
        prefs.nextCommitSucceeds = false
        val store = AcSettingLearningStore(prefs.preferences)
        assertThrows(IOException::class.java) { store.loadOrCreate("fixture", null, AcLearningMode.SWING) }
        assertNull(prefs.stored)
        assertNull(store.load("fixture", AcLearningMode.SWING))
    }

    @Test fun malformedStoredDataCannotBeOverwrittenByNewSessionOrCleanup() {
        val prefs = FakePreferences("broken json")
        val store = AcSettingLearningStore(prefs.preferences)
        assertThrows(IOException::class.java) { store.load("device-a", AcLearningMode.SWING) }
        assertThrows(IOException::class.java) { store.loadOrCreate("device-a", null, AcLearningMode.SWING) }
        assertThrows(IOException::class.java) { store.removeDeviceSessions("device-a") }
        assertEquals("broken json", prefs.stored)
        assertEquals(0, prefs.commits)
    }

    @Test fun saveRechecksDocumentBeforeCommitAndPreservesConcurrentOtherDeviceUpdate() {
        val prefs = FakePreferences()
        val store = AcSettingLearningStore(prefs.preferences)
        val first = store.loadOrCreate("device-a", null, AcLearningMode.SWING)
        val other = newAcSettingLearningSession("device-b", null, AcLearningMode.TEMPERATURE)
        val newerRaw = AcSettingLearningJson.encode(listOf(first, other))
        prefs.replaceOnRead = prefs.reads + 2 to newerRaw
        val commits = prefs.commits
        assertThrows(IOException::class.java) { store.saveDraft(first, signal, endpoint, "スイング") }
        assertEquals(commits, prefs.commits)
        assertEquals(newerRaw, prefs.stored)
        assertEquals(other, store.load("device-b", AcLearningMode.TEMPERATURE))
    }

    @Test fun fixtureCleanupOnlyRemovesThatDevicesSessionsAndPreservesLiveHistory() {
        val prefs = FakePreferences()
        val store = AcSettingLearningStore(prefs.preferences)
        val live = store.loadOrCreate("live", "model-live", AcLearningMode.SWING)
        val liveDraft = store.saveDraft(live, signal, endpoint, "スイング")
        store.loadOrCreate("fixture", null, AcLearningMode.SWING)
        store.loadOrCreate("fixture", null, AcLearningMode.TEMPERATURE)
        store.removeDeviceSessions("fixture")
        assertEquals(liveDraft, store.load("live", AcLearningMode.SWING))
        assertNull(store.load("fixture", AcLearningMode.SWING))
        assertNull(store.load("fixture", AcLearningMode.TEMPERATURE))
        assertEquals(listOf(liveDraft), AcSettingLearningJson.decode(prefs.stored!!))
    }

    @Test fun legacyVersionOneReadsAndResumesWithoutRewriteThenExplicitNewCollectionPreservesEverything() {
        val legacy = """{"version":1,"sessions":[{"id":"00000000-0000-0000-0000-000000000001","deviceId":"live","remoteModelId":null,"mode":"SWING","currentStepId":"swing-2","createdAtEpochMillis":100,"updatedAtEpochMillis":102,"revision":2,"captures":[{"id":"00000000-0000-0000-0000-000000000002","stepId":"swing-1","signal":${signal.toJson()},"endpoint":"$endpoint","receivedAtEpochMillis":101,"pressedButton":"スイング","previousResponseFingerprint":null,"confirmed":true,"confirmedAtEpochMillis":102,"sameSignalAcknowledged":false}],"acceptedCaptureIds":{"swing-1":"00000000-0000-0000-0000-000000000002"}}]}"""
        val prefs = FakePreferences(legacy)
        val store = AcSettingLearningStore(prefs.preferences)
        val old = store.load("live", AcLearningMode.SWING)!!
        assertEquals(listOf(old), store.loadAll("live"))
        assertEquals(old, store.loadOrCreate("live", null, AcLearningMode.SWING))
        assertEquals(legacy, prefs.stored)
        assertEquals(0, prefs.commits)
        val timer = store.loadOrCreate("live", null, AcLearningMode.TIMER_ON, 90)
        assertEquals(old, store.load("live", AcLearningMode.SWING))
        assertEquals(old, store.loadAll("live").single { it.mode == AcLearningMode.SWING })
        assertEquals(90, timer.timerMinutes)
        assertEquals(2, org.json.JSONObject(prefs.stored!!).getInt("version"))
        assertEquals(signal, old.captures.single().signal)
        assertNull(old.captures.single().condition)
        assertEquals(mapOf("swing-1" to "00000000-0000-0000-0000-000000000002"), old.acceptedCaptureIds)
    }

    @Test fun timerDurationSwitchCreatesIndependentSessionAndReturningResumesOriginalRawAndProgress() {
        val prefs = FakePreferences()
        val store = AcSettingLearningStore(prefs.preferences)
        val oneHour = store.loadOrCreate("device-a", null, AcLearningMode.TIMER_OFF)
        assertEquals(60, oneHour.timerMinutes)
        val draft = store.saveDraft(oneHour, signal, endpoint, oneHour.currentStep.pressedButton)
        val accepted = store.confirm(draft, draft.captures.single().id)
        val source = accepted.captures.single()
        assertEquals(60, source.condition?.timerMinutes)
        val ninety = store.loadOrCreate("device-a", null, AcLearningMode.TIMER_OFF, 90)
        assertNotEquals(accepted.id, ninety.id)
        assertTrue(ninety.captures.isEmpty())
        assertEquals(ninety, store.load("device-a", AcLearningMode.TIMER_OFF))
        val ninetyDraft = store.saveDraft(ninety, signal, endpoint, ninety.currentStep.pressedButton)
        assertEquals(90, ninetyDraft.captures.single().condition?.timerMinutes)
        assertEquals(accepted, store.loadOrCreate("device-a", null, AcLearningMode.TIMER_OFF, 60))
        assertEquals(source, store.load("device-a", AcLearningMode.TIMER_OFF, 60)!!.captures.single())
        assertEquals(accepted.currentStepId, store.load("device-a", AcLearningMode.TIMER_OFF, 60)!!.currentStepId)
        assertEquals(2, store.loadAll("device-a").size)
        assertEquals(60, source.condition?.timerMinutes)
        assertTrue(source.condition!!.label.contains("1時間"))
        assertFalse(source.condition!!.label.contains("1.5時間"))
    }

    @Test fun differentDurationConcurrentUpdatesRetainBothHistoriesAndInvalidDurationCannotWrite() {
        val prefs = FakePreferences()
        val store = AcSettingLearningStore(prefs.preferences)
        val hour = store.loadOrCreate("device-a", null, AcLearningMode.TIMER_CANCEL, 60)
        val longer = store.loadOrCreate("device-a", null, AcLearningMode.TIMER_CANCEL, 120)
        val longerDraft = store.saveDraft(longer, signal, endpoint, "とりけし")
        val hourDraft = store.saveDraft(hour, signal.copy(freq = 36), endpoint, "とりけし")
        assertEquals(longerDraft, store.load("device-a", AcLearningMode.TIMER_CANCEL, 120))
        assertEquals(hourDraft, store.load("device-a", AcLearningMode.TIMER_CANCEL, 60))
        val before = prefs.stored
        listOf(0, 15, 630, 1470).forEach { minutes ->
            assertThrows(IllegalArgumentException::class.java) { store.loadOrCreate("device-a", null, AcLearningMode.TIMER_CANCEL, minutes) }
            assertThrows(IllegalArgumentException::class.java) { store.load("device-a", AcLearningMode.TIMER_CANCEL, minutes) }
        }
        assertThrows(IllegalArgumentException::class.java) { store.loadOrCreate("device-a", null, AcLearningMode.DIRECTION, 60) }
        assertEquals(before, prefs.stored)
    }

    @Test fun cleanupRemovesOnlyFixtureAcrossDurationsAndCollectionKinds() {
        val prefs = FakePreferences()
        val store = AcSettingLearningStore(prefs.preferences)
        val live = store.loadOrCreate("live", null, AcLearningMode.TIMER_ON, 60)
        val liveDraft = store.saveDraft(live, signal, endpoint, "入タイマー")
        listOf(AcLearningMode.TIMER_ON, AcLearningMode.TIMER_OFF, AcLearningMode.TIMER_CANCEL).forEach { mode ->
            listOf(60, 90).forEach { store.loadOrCreate("fixture", null, mode, it) }
        }
        store.loadOrCreate("fixture", null, AcLearningMode.DIRECTION)
        assertEquals(7, store.loadAll("fixture").size)
        store.removeDeviceSessions("fixture")
        assertTrue(store.loadAll("fixture").isEmpty())
        assertEquals(listOf(liveDraft), store.loadAll("live"))
    }

    /** Mimics Android's memory update before the disk commit reports failure. */
    private class FakePreferences(var stored: String? = null) {
        var commits = 0
        var reads = 0
        var nextCommitSucceeds = true
        var replaceOnRead: Pair<Int, String>? = null
        val preferences: SharedPreferences = Proxy.newProxyInstance(SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getString" -> {
                    assertEquals(AcSettingLearningStore.STORAGE_KEY, args!![0])
                    reads++
                    if (replaceOnRead?.first == reads) stored = replaceOnRead!!.second
                    stored ?: args[1]
                }
                "edit" -> editor()
                else -> error("Unexpected preferences call: ${method.name}")
            }
        } as SharedPreferences

        private fun editor(): SharedPreferences.Editor {
            var pending: String? = null
            lateinit var result: SharedPreferences.Editor
            result = Proxy.newProxyInstance(SharedPreferences.Editor::class.java.classLoader,
                arrayOf(SharedPreferences.Editor::class.java)) { _, method, args ->
                when (method.name) {
                    "putString" -> { assertEquals(AcSettingLearningStore.STORAGE_KEY, args!![0]); pending = args[1] as String; result }
                    "remove" -> { assertEquals(AcSettingLearningStore.STORAGE_KEY, args!![0]); pending = null; result }
                    "commit" -> {
                        commits++
                        stored = pending
                        nextCommitSucceeds.also { nextCommitSucceeds = true }
                    }
                    else -> error("Unexpected preferences editor call: ${method.name}")
                }
            } as SharedPreferences.Editor
            return result
        }
    }
}
