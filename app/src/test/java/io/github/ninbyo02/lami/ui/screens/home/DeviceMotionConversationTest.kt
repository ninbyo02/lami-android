package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.skills.motion.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceMotionConversationTest {
    private class Fixture(val test: TestScope, var x: Double = 0.0, val available: Boolean = true, val events: Boolean = true) {
        var foreground = true
        var started = 0
        var stopped = 0
        var sampleJob: Job? = null
        val replies = mutableListOf<String>()
        val spoken = mutableListOf<String>()
        val timedSpeech = mutableListOf<Pair<Long, String>>()
        var speechBusy = false
        var startGate: CompletableDeferred<Unit>? = null
        var speechGate: CompletableDeferred<Unit>? = null
        val controller = DeviceMotionConversation(test, {
            object : DeviceAccelerationSource {
                override fun start(onSample: (AccelerationSample) -> Unit): Boolean {
                    started++
                    if (events && available) sampleJob = test.backgroundScope.launch {
                        while (true) { onSample(AccelerationSample(test.testScheduler.currentTime, x, 0.0, 9.81)); delay(20) }
                    }
                    return available
                }
                override fun close() { stopped++; sampleJob?.cancel() }
            }
        }, DeviceMotionMessagePorts(
            user = { _, _ -> }, start = { _, _ -> startGate?.await(); 42 },
            finish = { _, text -> replies += text }, speak = { _, text, current ->
                speechGate?.await()
                if (current()) { spoken += text; timedSpeech += test.testScheduler.currentTime to text; true } else false
            },
            stopSpeech = { spoken.clear() },
            speechBusy = { speechBusy },
        ), { 0 }, { foreground }, { test.testScheduler.currentTime })
    }

    @Test fun continuousMeterStaysQuietAfterCenterAndRunsBeyondThirtySecondsUntilStopped() = runTest {
        val f = Fixture(this)
        f.controller.submit(1, "水平器モードを開始して", DeviceMotionRequest.METER)
        advanceTimeBy(35_100); runCurrent()
        assertTrue(f.controller.active)
        assertNull(f.controller.pending!!.remainingSeconds)
        assertEquals(1, f.timedSpeech.size)
        assertTrue(f.timedSpeech.first().first in 1_400L..1_600L)
        assertEquals(LEVEL_CENTER_ARRIVAL, f.timedSpeech.first().second)
        assertTrue(f.timedSpeech.none { it.second == LEVEL_CENTER_HOLD })
        assertTrue(f.controller.pending!!.centered)
        f.controller.stop()
        advanceTimeBy(100); runCurrent()
        assertFalse(f.controller.active)
        assertTrue(f.replies.single().contains("停止しました"))
        assertTrue(f.replies.single().contains("実測"))
        val count = f.timedSpeech.size
        advanceTimeBy(10_000); runCurrent()
        assertEquals(count, f.timedSpeech.size)
    }

    @Test fun changingIntervalReschedulesFutureFeedbackAndToleranceAffectsTheActualResult() = runTest {
        val f = Fixture(this, x = 0.13)
        f.controller.submit(1, "水平器モード", DeviceMotionRequest.METER)
        advanceTimeBy(2_000); runCurrent()
        f.controller.setSpeechInterval(3)
        f.controller.setLevelTolerance(0.5)
        advanceTimeBy(3_200); runCurrent()
        assertEquals(1, f.timedSpeech.size)
        assertTrue(f.timedSpeech.single().second.contains("右"))
        f.controller.setSpeechInterval(10)
        advanceTimeBy(10_100); runCurrent()
        assertEquals(2, f.timedSpeech.size)
        assertTrue(f.timedSpeech[1].first - f.timedSpeech[0].first >= 10_000)
        f.controller.stop()
        advanceTimeBy(100); runCurrent()
        assertTrue(f.replies.single().contains("音声間隔10秒"))
        assertTrue(f.replies.single().contains("目安0.5°以内"))
        assertFalse(f.replies.single().contains("ほぼ水平"))
    }

    @Test fun busySpeechSlotsAreDroppedAndTheNextSlotUsesFreshMeasurements() = runTest {
        val f = Fixture(this)
        f.speechBusy = true
        f.controller.submit(1, "水平器モード", DeviceMotionRequest.METER)
        advanceTimeBy(10_500); runCurrent()
        assertTrue(f.timedSpeech.isEmpty())
        f.speechBusy = false
        f.x = 4.0
        advanceTimeBy(500); runCurrent()
        assertTrue(f.timedSpeech.isEmpty())
        advanceTimeBy(4_000); runCurrent()
        assertEquals(15_000L, f.timedSpeech.single().first)
        assertTrue(f.timedSpeech.single().second.contains("右"))
        f.controller.stop()
        advanceTimeBy(100); runCurrent()
    }

    @Test fun staleSamplesAreNotSpokenAndPersistentMissingDataEndsTheMeter() = runTest {
        val f = Fixture(this)
        f.controller.submit(1, "水平器モード", DeviceMotionRequest.METER)
        advanceTimeBy(4_000); runCurrent()
        f.sampleJob!!.cancel()
        advanceTimeBy(2_500); runCurrent()
        assertTrue(f.timedSpeech.last().second.contains("測定値を確認できません"))
        assertTrue(f.timedSpeech.none { it.first > 4_000 && it.second == LEVEL_CENTER_HOLD })
        advanceTimeBy(5_000); runCurrent()
        assertFalse(f.controller.active)
        assertTrue(f.replies.single().contains("5秒間届かなかった"))
        assertFalse(f.replies.single().contains("ほぼ水平"))
        assertTrue(f.stopped > 0)
    }

    @Test fun continuousMeterStopsOnBackgroundAndCannotResumeItself() = runTest {
        val f = Fixture(this)
        f.controller.submit(1, "水平器モード", DeviceMotionRequest.METER)
        advanceTimeBy(5_100); runCurrent()
        assertEquals(1, f.timedSpeech.size)
        f.foreground = false
        f.controller.stop("画面を離れたため測定を終了しました。")
        advanceTimeBy(100); runCurrent()
        assertFalse(f.controller.active)
        f.foreground = true
        advanceTimeBy(10_000); runCurrent()
        assertEquals(1, f.timedSpeech.size)
        assertTrue(f.spoken.isEmpty())
        assertTrue(f.replies.single().contains("画面を離れた"))
    }

    @Test fun explicitlyRequestedIntervalIsUsedFromTheFirstFeedback() = runTest {
        val f = Fixture(this, x = 4.0)
        f.controller.submit(1, "スマホの傾きを3秒おきに教えて", DeviceMotionRequest.METER)
        advanceTimeBy(3_100); runCurrent()
        assertEquals(3, f.controller.meterOptions.speechIntervalSeconds)
        assertEquals(3_000L, f.timedSpeech.single().first)
        f.controller.stop()
        advanceTimeBy(100); runCurrent()
    }

    @Test fun centeredArrivalWaitsForBusySpeechAndThenRemainsQuiet() = runTest {
        val f = Fixture(this)
        f.speechBusy = true
        f.controller.submit(1, "水平器モード", DeviceMotionRequest.METER)
        advanceTimeBy(2_500); runCurrent()
        assertTrue(f.controller.pending!!.centered)
        assertTrue(f.timedSpeech.isEmpty())
        f.speechBusy = false
        advanceTimeBy(200); runCurrent()
        assertEquals(LEVEL_CENTER_ARRIVAL, f.timedSpeech.single().second)
        advanceTimeBy(5_000); runCurrent()
        assertEquals(1, f.timedSpeech.size)
        assertEquals(1, f.timedSpeech.count { it.second == LEVEL_CENTER_ARRIVAL })
        f.controller.stop()
        advanceTimeBy(100); runCurrent()
    }

    @Test fun aNewArrivalRequiresLeavingTheCenterAndSettlingBackAgain() = runTest {
        val f = Fixture(this)
        f.controller.submit(1, "水平器モード", DeviceMotionRequest.METER)
        advanceTimeBy(2_000); runCurrent()
        assertEquals(1, f.timedSpeech.count { it.second == LEVEL_CENTER_ARRIVAL })
        f.x = 0.0257 // About 0.15°: inside the release band.
        advanceTimeBy(2_000); runCurrent()
        assertTrue(f.controller.pending!!.centered)
        assertEquals(1, f.timedSpeech.count { it.second == LEVEL_CENTER_ARRIVAL })
        assertEquals(1, f.timedSpeech.size)
        f.x = 0.06 // About 0.35°: an observed departure.
        advanceTimeBy(2_000); runCurrent()
        assertFalse(f.controller.pending!!.centered)
        advanceTimeBy(1_000); runCurrent()
        assertTrue(f.timedSpeech.any { it.second != LEVEL_CENTER_ARRIVAL && it.first >= 6_000 })
        f.x = 0.0
        advanceTimeBy(2_500); runCurrent()
        assertEquals(2, f.timedSpeech.count { it.second == LEVEL_CENTER_ARRIVAL })
        assertTrue(f.controller.pending!!.centered)
        f.controller.stop()
        advanceTimeBy(100); runCurrent()
    }

    @Test fun stoppingWhileArrivalIsWaitingForSpeechCannotPlayItLater() = runTest {
        val f = Fixture(this)
        f.speechBusy = true
        f.controller.submit(1, "水平器モード", DeviceMotionRequest.METER)
        advanceTimeBy(2_000); runCurrent()
        assertTrue(f.controller.pending!!.centered)
        f.controller.stop()
        f.speechBusy = false
        advanceTimeBy(6_000); runCurrent()
        assertTrue(f.timedSpeech.isEmpty())
        assertFalse(f.controller.active)
    }

    @Test fun stoppingDuringVoicePreparationCannotPlayALateArrival() = runTest {
        val f = Fixture(this)
        val gate = CompletableDeferred<Unit>()
        f.speechGate = gate
        f.controller.submit(1, "水平器モード", DeviceMotionRequest.METER)
        advanceTimeBy(2_000); runCurrent()
        f.controller.stop()
        gate.complete(Unit)
        advanceTimeBy(200); runCurrent()
        assertTrue(f.timedSpeech.isEmpty())
        assertFalse(f.controller.active)
    }

    @Test fun voicePreparedAfterLeavingTheCenterDoesNotAnnounceAnOldSuccess() = runTest {
        val f = Fixture(this)
        val gate = CompletableDeferred<Unit>()
        f.speechGate = gate
        f.controller.submit(1, "水平器モード", DeviceMotionRequest.METER)
        advanceTimeBy(2_000); runCurrent()
        f.x = 0.06
        advanceTimeBy(1_500); runCurrent()
        gate.complete(Unit)
        advanceTimeBy(200); runCurrent()
        assertTrue(f.timedSpeech.isEmpty())
        assertFalse(f.controller.pending!!.centered)
        f.controller.stop()
        advanceTimeBy(100); runCurrent()
    }

    @Test fun snapshotSavesOneRealResultAndUnregisters() = runTest {
        val f = Fixture(this)
        assertTrue(f.controller.submit(1, "今スマホは水平？", DeviceMotionRequest.LEVEL))
        advanceTimeBy(2_600); runCurrent()
        assertFalse(f.controller.active)
        assertEquals(1, f.replies.size)
        assertTrue(f.replies.single().contains("実測"))
        assertTrue(f.replies.single().contains("測定日時"))
        assertEquals(1, f.stopped)
        assertEquals(1, f.spoken.size)
    }

    @Test fun guideCompletesOnlyAfterSustainedLevelAndStopsOnTimeout() = runTest {
        val flat = Fixture(this)
        flat.controller.submit(1, "水平になるまで教えて", DeviceMotionRequest.GUIDE)
        advanceTimeBy(1_300); runCurrent()
        assertTrue(flat.controller.active)
        advanceTimeBy(500); runCurrent()
        assertFalse(flat.controller.active)
        assertTrue(flat.replies.single().contains("水平になりました"))
        val tilted = Fixture(this, x = 4.0)
        tilted.controller.submit(1, "水平になるまで教えて", DeviceMotionRequest.GUIDE)
        advanceTimeBy(30_100); runCurrent()
        assertFalse(tilted.controller.active)
        assertTrue(tilted.replies.single().contains("30秒"))
        assertFalse(tilted.replies.single().contains("水平になりました"))
        assertEquals(1, tilted.stopped)
    }

    @Test fun stopAndBackgroundEndMeasurementWithoutLateSpeech() = runTest {
        val f = Fixture(this, x = 4.0)
        f.controller.submit(1, "水平調整を開始", DeviceMotionRequest.GUIDE)
        advanceTimeBy(800); runCurrent()
        f.controller.stop()
        val stopped = f.stopped
        assertTrue(stopped > 0)
        advanceTimeBy(1_000); runCurrent()
        assertFalse(f.controller.active)
        assertTrue(f.replies.single().contains("停止"))
        assertTrue(f.spoken.isEmpty())
        val background = Fixture(this)
        background.controller.submit(1, "今スマホは水平？", DeviceMotionRequest.LEVEL)
        advanceTimeBy(500); runCurrent()
        background.foreground = false
        advanceTimeBy(200); runCurrent()
        assertTrue(background.replies.single().contains("画面を離れた"))
        assertTrue(background.spoken.isEmpty())
        assertEquals(1, background.stopped)
    }

    @Test fun missingSensorAndMissingEventsAreExplicitFailures() = runTest {
        val absent = Fixture(this, available = false)
        absent.controller.submit(1, "今スマホは水平？", DeviceMotionRequest.LEVEL)
        runCurrent()
        assertTrue(absent.replies.single().contains("利用できません"))
        val silent = Fixture(this, events = false)
        silent.controller.submit(1, "今スマホは水平？", DeviceMotionRequest.LEVEL)
        advanceTimeBy(2_600); runCurrent()
        assertTrue(silent.replies.single().contains("届きませんでした"))
        assertFalse(silent.replies.single().contains("ほぼ水平"))
    }

    @Test fun dismissalWhileSavingStartNeverRegistersSensorsLater() = runTest {
        val f = Fixture(this)
        val gate = CompletableDeferred<Unit>()
        f.startGate = gate
        f.controller.submit(1, "今スマホは水平？", DeviceMotionRequest.LEVEL)
        runCurrent()
        f.controller.close()
        gate.complete(Unit)
        runCurrent()
        assertEquals(0, f.started)
        assertTrue(f.replies.single().contains("画面を離れた"))
        assertTrue(f.spoken.isEmpty())
    }
}
