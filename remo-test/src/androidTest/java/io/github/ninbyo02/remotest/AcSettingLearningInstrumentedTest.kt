package io.github.ninbyo02.remotest

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AtomicFile
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.github.ninbyo02.lami.infrared.AcLearningCapture
import io.github.ninbyo02.lami.infrared.AcLearningMode
import io.github.ninbyo02.lami.infrared.AcLearningPrerequisite
import io.github.ninbyo02.lami.infrared.AC_LEARNING_TIMER_MINUTES
import io.github.ninbyo02.lami.infrared.AcSettingLearningActivity
import io.github.ninbyo02.lami.infrared.AcSettingLearningJson
import io.github.ninbyo02.lami.infrared.AcSettingLearningStore
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.InfraredRemotesActivity
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import io.github.ninbyo02.lami.infrared.RemoteModel
import io.github.ninbyo02.lami.infrared.ToshibaAcState
import io.github.ninbyo02.lami.infrared.ToshibaAcStateStore
import io.github.ninbyo02.lami.infrared.appendToshibaAcActions
import io.github.ninbyo02.lami.infrared.newAcSettingLearningSession
import io.github.ninbyo02.lami.infrared.toshibaAcSignal
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Analysis-only learning through real native screens. HTTP is loopback GET and IR is forbidden. */
@RunWith(AndroidJUnit4::class)
class AcSettingLearningInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun theAcEntryCollectsTwoAutomaticallyLabelledSamplesPerTemperatureAndSwingWithoutAddingActions() = withFixture { f ->
        val activity = f.openThroughAcEntry()
        assertNull("画面を開いただけでGETしました。", f.server.requests.poll(200, TimeUnit.MILLISECONDS))
        assertEquals(f.ac.remoteModelId, f.session().remoteModelId)
        val steps = f.session().steps
        assertEquals(listOf(52, 53, 54, 52, 53, 54), steps.map { it.temperatureHalfDegrees })
        assertEquals(listOf(1, 1, 1, 2, 2, 2), steps.map { it.repeatIndex })
        screenshot(activity, "ac-setting-learning-step.png")
        steps.forEachIndexed { index, step ->
            assertEquals(step.id, f.session().currentStepId)
            onMain { assertTrue(label(activity, "ac-learning-condition").contains(step.temperatureLabel!!)) }
            acquire(activity, f, temperatureSignal(step.temperatureHalfDegrees!!))
            val draft = f.session().captures.last()
            assertEquals(step.id, draft.stepId)
            assertEquals("取得だけで次の手順へ進みました。", step.id, f.session().currentStepId)
            assertFalse(draft.confirmed)
            assertEquals("http://${f.server.host}/messages", draft.endpoint)
            if (index == 0) screenshot(activity, "ac-setting-learning-review.png", reveal = "ac-learning-confirm")
            if (draft.quality.sameAsPreviousResponse) {
                onMain { assertFalse(control(activity, "ac-learning-confirm").isEnabled) }
            }
            confirm(activity, f)
            assertEquals(index + 1, f.session().acceptedCaptureIds.size)
        }
        assertTrue(f.session().isComplete)
        val temperatureSession = f.session()
        selectLearningMode(activity, f, AcLearningMode.SWING)
        repeat(2) { index ->
            acquire(activity, f, temperatureSignal(54), AcLearningMode.SWING)
            if (index == 0) assertTrue("モードを切り替えると直前と同じ応答の注意が消えました。",
                f.session(AcLearningMode.SWING).captures.last().quality.sameAsPreviousResponse)
            confirm(activity, f, AcLearningMode.SWING)
            assertEquals(index + 1, f.session(AcLearningMode.SWING).acceptedCaptureIds.size)
        }
        assertTrue(f.session(AcLearningMode.SWING).isComplete)
        assertEquals(temperatureSession, f.session())
        assertNull("確認後に追加GETしました。", f.server.requests.poll(200, TimeUnit.MILLISECONDS))
        f.assertProtected()
    }

    @Test
    fun aDraftResumesAfterRecreationAndRelaunchWhileRetakesKeepEveryEarlierCapture() = withFixture { f ->
        var activity = f.openDirect()
        val firstStep = f.session().steps.first()
        acquire(activity, f, temperatureSignal(52))
        val firstDraft = f.session().captures.single()
        activity = f.recreate(activity)
        assertEquals(firstDraft, f.session().captures.single())
        onMain { assertTrue(control(activity, "ac-learning-confirm").isEnabled) }
        assertNull("再作成だけでGETしました。", f.server.requests.poll(200, TimeUnit.MILLISECONDS))
        f.finishLearning()
        activity = f.openDirect()
        assertEquals(firstDraft, f.session().captures.single())
        assertEquals(firstStep.id, f.session().currentStepId)
        assertNull("起動し直すだけでGETしました。", f.server.requests.poll(200, TimeUnit.MILLISECONDS))
        confirm(activity, f)
        acquire(activity, f, temperatureSignal(52))
        val secondDraft = f.session().captures.last()
        assertTrue(secondDraft.quality.sameAsPreviousResponse)
        val beforeBlockedConfirm = f.session()
        onMain { assertFalse(control(activity, "ac-learning-confirm").isEnabled); control(activity, "ac-learning-confirm").performClick() }
        assertEquals("同じ応答を確認せず採用しました。", beforeBlockedConfirm, f.session())
        confirm(activity, f)
        val beforeRetake = f.session()
        onMain {
            val choice = spinner(activity, "ac-learning-step")
            choice.setSelection(0)
        }
        instrumentation.waitForIdleSync()
        waitUntil("個別の取り直し対象へ移動しません。") {
            f.session().currentStepId == firstStep.id && onMain { control(activity, "ac-learning-receive").isEnabled }
        }
        val retake = temperatureSignal(57)
        acquire(activity, f, retake)
        assertEquals(beforeRetake.captures.size + 1, f.session().captures.size)
        assertTrue(f.session().captures.containsAll(beforeRetake.captures))
        assertNull("取り直した未確認データを採用しました。", f.session().acceptedCaptureIds[firstStep.id])
        confirm(activity, f)
        val latest = f.session()
        assertEquals(retake, latest.captures.single { it.id == latest.acceptedCaptureIds[firstStep.id] }.signal)
        assertTrue("以前の確認済みデータを消しました。", latest.captures.containsAll(beforeRetake.captures))
        f.assertProtected()
    }

    @Test
    fun invalidOnTimingsDoNotAdvanceAndCancelledOrHiddenScreensCannotSaveLateResponses() = withFixture { f ->
        val activity = f.openDirect()
        val initialStep = f.session().currentStepId
        val initialSession = f.session()
        val invalidFrequency = "{\"format\":\"us\",\"freq\":24,\"data\":[60,750,192,436,105,420,110,10657,80]}"
        val actualServer = "Remo/1.0.79-gbbcb0e8"
        val valid = temperatureSignal(52)
        val validGate = CountDownLatch(1)
        f.server.enqueue(Response(invalidFrequency, serverHeader = actualServer))
        f.server.enqueue(Response(valid.toJson(), validGate))
        onMain { control(activity, "ac-learning-receive").performClick() }
        f.server.nextGet()
        f.server.nextGet()
        waitUntil("Remoの24kHz応答で即座に失敗し、信号の再確認へ進みません。") { onMain {
            control(activity, "ac-learning-cancel").isShown && control(activity, "ac-learning-cancel").isEnabled &&
                label(activity, "ac-learning-status").contains("Remoに接続済み・信号を再確認中")
        } }
        assertEquals("無効な周波数を収集資料へ保存しました。", initialSession, f.session())
        onMain { assertFalse(control(activity, "ac-learning-confirm").isEnabled) }
        validGate.countDown()
        f.server.awaitIdle()
        waitUntil("同じ取得操作の再確認で38kHzの資料を保存しません。") {
            f.session().captures.size == 1 && onMain { control(activity, "ac-learning-receive").isEnabled }
        }
        val afterRecovery = f.session()
        assertEquals("正常な最終応答以外を保存しました。", valid, afterRecovery.captures.single().signal)
        assertEquals(initialSession.revision + 1, afterRecovery.revision)
        assertEquals(initialStep, afterRecovery.currentStepId)
        assertTrue(afterRecovery.acceptedCaptureIds.isEmpty())
        assertNull("正常な資料取得後もGETを繰り返しました。", f.server.requests.poll(200, TimeUnit.MILLISECONDS))

        val invalidGate = CountDownLatch(1)
        repeat(2) { f.server.enqueue(Response(invalidFrequency, serverHeader = actualServer)) }
        f.server.enqueue(Response(invalidFrequency, invalidGate, allowDisconnect = true, serverHeader = actualServer))
        onMain {
            assertTrue(control(activity, "ac-learning-receive").isShown)
            control(activity, "ac-learning-receive").performClick()
        }
        repeat(3) { f.server.nextGet() }
        waitUntil("無効な周波数が続くと取消操作が使えません。") { onMain {
            control(activity, "ac-learning-cancel").isShown && control(activity, "ac-learning-cancel").isEnabled &&
                label(activity, "ac-learning-status").contains("Remoに接続済み・信号を再確認中")
        } }
        assertEquals(afterRecovery, f.session())
        onMain { control(activity, "ac-learning-cancel").performClick() }
        invalidGate.countDown(); f.server.awaitIdle(); settle()
        assertEquals("無効な周波数の再確認や取消で前の正常資料を変更しました。", afterRecovery, f.session())
        onMain { assertTrue(control(activity, "ac-learning-receive").isShown && control(activity, "ac-learning-receive").isEnabled) }
        assertNull("取消後も無効な周波数のGETを繰り返しました。", f.server.requests.poll(750, TimeUnit.MILLISECONDS))

        val broken = temperatureSignal(52).let { it.copy(data = it.data.toMutableList().apply { this[0] = 65_535 }) }
        acquire(activity, f, broken)
        val rejected = f.session()
        assertTrue(rejected.captures.last().quality.blockers.isNotEmpty())
        onMain { assertFalse(control(activity, "ac-learning-confirm").isEnabled); control(activity, "ac-learning-confirm").performClick() }
        assertEquals(initialStep, f.session().currentStepId)
        assertTrue(f.session().acceptedCaptureIds.isEmpty())

        val cancelledGate = CountDownLatch(1)
        f.server.enqueue(Response(temperatureSignal(53).toJson(), cancelledGate, allowDisconnect = true))
        onMain { control(activity, "ac-learning-receive").performClick() }
        f.server.nextGet()
        onMain { control(activity, "ac-learning-cancel").performClick() }
        cancelledGate.countDown()
        f.server.awaitIdle()
        settle()
        assertEquals("取消後の応答を下書きへ保存しました。", rejected, f.session())
        onMain { assertTrue(control(activity, "ac-learning-receive").isEnabled) }

        val hiddenGate = CountDownLatch(1)
        f.server.enqueue(Response(temperatureSignal(54).toJson(), hiddenGate, allowDisconnect = true))
        onMain { control(activity, "ac-learning-receive").performClick() }
        f.server.nextGet()
        f.finishLearning()
        hiddenGate.countDown()
        f.server.awaitIdle()
        settle()
        assertEquals("画面離脱後の応答を下書きへ保存しました。", rejected, f.session())
        assertNull(f.server.requests.poll(200, TimeUnit.MILLISECONDS))
        f.assertProtected()
    }

    @Test
    fun devicesHaveSeparateSessionsAndDeletingATargetPreventsLateDraftsOrDeviceResurrection() = withFixture { f ->
        var activity = f.openDirect()
        acquire(activity, f, temperatureSignal(52))
        confirm(activity, f)
        val primary = f.session()
        f.finishLearning()
        activity = f.openDirect(f.second)
        assertTrue(f.session(deviceId = f.second.id).captures.isEmpty())
        acquire(activity, f, temperatureSignal(58), deviceId = f.second.id)
        confirm(activity, f, deviceId = f.second.id)
        val other = f.session(deviceId = f.second.id)
        assertEquals(primary, f.session())
        f.finishLearning()
        activity = f.openDirect()
        val gate = CountDownLatch(1)
        f.server.enqueue(Response(temperatureSignal(53).toJson(), gate, allowDisconnect = true))
        onMain { control(activity, "ac-learning-receive").performClick() }
        f.server.nextGet()
        onMain {
            val current = f.irStore.load()
            f.irStore.save(current.filterNot { it.id == f.ac.id }, expected = current)
        }
        f.deleted = true
        gate.countDown()
        f.server.awaitIdle()
        settle()
        f.sessions.load(f.ac.id, AcLearningMode.TEMPERATURE)?.let {
            assertEquals("削除した対象へ遅い応答を追加しました。", primary.captures, it.captures)
            assertEquals(primary.acceptedCaptureIds, it.acceptedCaptureIds)
        }
        assertFalse("削除した機器を復活させました。", f.irStore.load().any { it.id == f.ac.id })
        assertEquals(other, f.session(deviceId = f.second.id))
        assertNull(f.server.requests.poll(200, TimeUnit.MILLISECONDS))
        f.assertProtected()
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun aMalformedFirstResponseKeepsCollectionEmptyAndExposesTheActualHttpAndParserFailure() = withFixture { f ->
        val activity = f.openDirect()
        val step = f.session().currentStepId
        val malformed = "{\"format\":\"us\",\"freq\":38,\"data\":[500,"
        f.server.enqueue(Response(malformed))
        onMain { control(activity, "ac-learning-receive").performClick() }
        f.server.nextGet()
        waitUntil("初回の受信失敗で詳しい診断が使えません。") {
            onMain { control(activity, "ac-learning-receive").isEnabled && control(activity, "ac-learning-details").isEnabled }
        }
        assertEquals(step, f.session().currentStepId)
        assertTrue(f.session().captures.isEmpty())
        assertTrue(f.session().acceptedCaptureIds.isEmpty())
        onMain { assertFalse(control(activity, "ac-learning-confirm").isEnabled); control(activity, "ac-learning-details").performClick() }
        instrumentation.waitForIdleSync()
        onMain {
            val popup = WindowInspector.getGlobalWindowViews().filterNot { it === activity.window.decorView }
                .flatMap(::views).filterIsInstance<TextView>().joinToString("\n") { it.text.toString() }
            assertTrue("実際のHTTP200を表示していません。", popup.replace(" ", "").contains("HTTP200"))
            assertTrue("JSON解析エラーを表示していません。", popup.contains("JSON"))
            assertTrue("失敗した応答の先頭を表示していません。", popup.contains(malformed))
            WindowInspector.getGlobalWindowViews().flatMap(::views).filterIsInstance<Button>()
                .single { it.text.toString() == "閉じる" && it.isShown }.performClick()
        }
        instrumentation.waitForIdleSync()
        assertNull("別の不正JSONを自動で再取得しました。", f.server.requests.poll(750, TimeUnit.MILLISECONDS))
        assertTrue(f.session().captures.isEmpty())
        f.assertProtected()
    }

    @Test
    fun timerTimesKeepSeparateDraftsAndResumeTheirOwnStepWithoutRelabellingEarlierOrOtherModeSamples() = withFixture { f ->
        var activity = f.openDirect()
        acquire(activity, f, temperatureSignal(52)); confirm(activity, f)
        val temperature = f.session()
        selectLearningMode(activity, f, AcLearningMode.SWING)
        acquire(activity, f, temperatureSignal(54), AcLearningMode.SWING); confirm(activity, f, AcLearningMode.SWING)
        val swing = f.session(AcLearningMode.SWING)
        selectLearningMode(activity, f, AcLearningMode.TIMER_ON)
        onMain {
            val times = spinner(activity, "ac-learning-timer")
            assertEquals(34, times.count)
            assertEquals(34, AC_LEARNING_TIMER_MINUTES.size)
            assertEquals(listOf(30, 60, 90), AC_LEARNING_TIMER_MINUTES.take(3))
            assertEquals(listOf(570, 600, 660, 720), AC_LEARNING_TIMER_MINUTES.drop(18).take(4))
            assertEquals(1440, AC_LEARNING_TIMER_MINUTES.last())
            assertTrue(label(activity, "ac-learning-instructions").contains("3秒"))
            assertTrue("モード切替後も前の案内が残っています。", label(activity, "ac-learning-status").contains("入タイマー"))
            assertFalse(label(activity, "ac-learning-status").contains("スイング"))
        }
        selectTimer(activity, f, AcLearningMode.TIMER_ON, 390)
        onMain {
            assertTrue(label(activity, "ac-learning-status").contains("6.5時間"))
            assertTrue(spinner(activity, "ac-learning-step").selectedItem.toString().contains("6.5時間"))
        }
        screenshot(activity, "ac-learning-timer-on.png", reveal = "ac-learning-condition")
        val originalId = f.session(AcLearningMode.TIMER_ON, timerMinutes = 390).id
        acquire(activity, f, temperatureSignal(56), AcLearningMode.TIMER_ON, timerMinutes = 390)
        val draft = f.session(AcLearningMode.TIMER_ON, timerMinutes = 390).captures.single()
        assertEquals(390, draft.condition!!.timerMinutes)
        assertEquals(AcLearningPrerequisite.STOPPED, draft.condition!!.prerequisite)
        assertTrue(draft.condition!!.label.contains("6.5"))
        confirm(activity, f, AcLearningMode.TIMER_ON, timerMinutes = 390)
        val firstTime = f.session(AcLearningMode.TIMER_ON, timerMinutes = 390)
        selectTimer(activity, f, AcLearningMode.TIMER_ON, 90)
        val otherTime = f.session(AcLearningMode.TIMER_ON, timerMinutes = 90)
        assertNotEquals(originalId, otherTime.id)
        assertTrue(otherTime.captures.isEmpty())
        assertEquals(firstTime, f.session(AcLearningMode.TIMER_ON, timerMinutes = 390))
        selectTimer(activity, f, AcLearningMode.TIMER_ON, 390)
        assertEquals(firstTime, f.session(AcLearningMode.TIMER_ON, timerMinutes = 390))
        activity = f.recreate(activity)
        onMain {
            assertEquals(AcLearningMode.TIMER_ON.ordinal, spinner(activity, "ac-learning-mode").selectedItemPosition)
            assertEquals("6.5時間後", spinner(activity, "ac-learning-timer").selectedItem.toString())
            assertTrue(label(activity, "ac-learning-condition").contains("6.5"))
            control(activity, "ac-learning-history-toggle").performClick()
            assertTrue("履歴の取得時条件を表示していません。", label(activity, "ac-learning-history").contains(draft.condition!!.label))
        }
        assertEquals(firstTime, f.session(AcLearningMode.TIMER_ON, timerMinutes = 390))
        assertEquals(originalId, f.session(AcLearningMode.TIMER_ON, timerMinutes = 390).id)
        acquire(activity, f, temperatureSignal(57), AcLearningMode.TIMER_ON, timerMinutes = 390)
        confirm(activity, f, AcLearningMode.TIMER_ON, timerMinutes = 390)
        assertTrue(f.session(AcLearningMode.TIMER_ON, timerMinutes = 390).isComplete)
        val completedOn = f.session(AcLearningMode.TIMER_ON, timerMinutes = 390)
        selectLearningMode(activity, f, AcLearningMode.TIMER_OFF)
        selectTimer(activity, f, AcLearningMode.TIMER_OFF, 1440)
        repeat(2) { index ->
            acquire(activity, f, temperatureSignal(58 + index), AcLearningMode.TIMER_OFF, timerMinutes = 1440)
            val capture = f.session(AcLearningMode.TIMER_OFF, timerMinutes = 1440).captures.last()
            assertEquals(1440, capture.condition!!.timerMinutes)
            assertEquals(AcLearningPrerequisite.OPERATING, capture.condition!!.prerequisite)
            confirm(activity, f, AcLearningMode.TIMER_OFF, timerMinutes = 1440)
        }
        assertTrue(f.session(AcLearningMode.TIMER_OFF, timerMinutes = 1440).isComplete)
        assertEquals(completedOn, f.session(AcLearningMode.TIMER_ON, timerMinutes = 390))
        assertEquals(otherTime, f.session(AcLearningMode.TIMER_ON, timerMinutes = 90))
        assertEquals(temperature, f.session())
        assertEquals(swing, f.session(AcLearningMode.SWING))
        assertEquals("時間変更で取得時の条件を書き換えました。", draft.condition,
            f.session(AcLearningMode.TIMER_ON, timerMinutes = 390).captures.single { it.id == draft.id }.condition)
        assertNull("確認や時間変更で自動GETしました。", f.server.requests.poll(200, TimeUnit.MILLISECONDS))
        f.assertProtected()
    }

    @Test
    fun timerCancellationCollectsFourExplicitStepsAfterEachOfTheTwoDifferentTimerPrerequisites() = withFixture { f ->
        val activity = f.openDirect()
        selectLearningMode(activity, f, AcLearningMode.TIMER_CANCEL)
        selectTimer(activity, f, AcLearningMode.TIMER_CANCEL, 120)
        val steps = f.session(AcLearningMode.TIMER_CANCEL, timerMinutes = 120).steps
        assertEquals(4, steps.size)
        assertEquals(listOf(AcLearningPrerequisite.ON_TIMER_SET, AcLearningPrerequisite.ON_TIMER_SET,
            AcLearningPrerequisite.OFF_TIMER_SET, AcLearningPrerequisite.OFF_TIMER_SET), steps.map { it.prerequisite })
        assertEquals(listOf(1, 2, 1, 2), steps.map { it.repeatIndex })
        onMain {
            val choices = spinner(activity, "ac-learning-step")
            val labels = (0 until choices.count).map { choices.getItemAtPosition(it).toString() }
            assertEquals(4, labels.distinct().size)
            assertTrue(labels.take(2).all { it.startsWith("入予約") })
            assertTrue(labels.drop(2).all { it.startsWith("切予約") })
            assertTrue(labels[0].contains("1回目")); assertTrue(labels[1].contains("2回目"))
            choices.requestRectangleOnScreen(Rect(0, 0, choices.width, choices.height), true)
            choices.performClick()
        }
        instrumentation.waitForIdleSync()
        screenshot(activity, "ac-learning-timer-cancel-steps.png")
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        instrumentation.waitForIdleSync()
        waitUntil("条件一覧を閉じても学習画面へ戻りません。") { onMain { activity.hasWindowFocus() && !activity.isFinishing } }
        steps.forEachIndexed { index, step ->
            onMain {
                assertTrue(label(activity, "ac-learning-condition").contains(if (step.prerequisite == AcLearningPrerequisite.ON_TIMER_SET) "入" else "切"))
                assertFalse("解析前のとりけしを操作へ登録できます。", control(activity, "ac-learning-register-swing").isShown)
            }
            acquire(activity, f, temperatureSignal(60 + index), AcLearningMode.TIMER_CANCEL, timerMinutes = 120)
            val capture = f.session(AcLearningMode.TIMER_CANCEL, timerMinutes = 120).captures.last()
            assertEquals(step.id, capture.stepId)
            assertEquals(120, capture.condition!!.timerMinutes)
            assertEquals(step.prerequisite, capture.condition!!.prerequisite)
            assertTrue(capture.pressedButton.contains("とりけし"))
            assertEquals(step.id, f.session(AcLearningMode.TIMER_CANCEL, timerMinutes = 120).currentStepId)
            confirm(activity, f, AcLearningMode.TIMER_CANCEL, timerMinutes = 120)
        }
        assertTrue(f.session(AcLearningMode.TIMER_CANCEL, timerMinutes = 120).isComplete)
        assertEquals(4, f.session(AcLearningMode.TIMER_CANCEL, timerMinutes = 120).acceptedCaptureIds.size)
        f.assertProtected()
    }

    @Test
    fun directionHasTwoOperatingSamplesAndCancelledTimerResponsesCannotLeakIntoAnotherTimeSession() = withFixture { f ->
        val activity = f.openDirect()
        selectLearningMode(activity, f, AcLearningMode.DIRECTION)
        assertEquals(2, f.session(AcLearningMode.DIRECTION).steps.size)
        repeat(2) { index ->
            acquire(activity, f, temperatureSignal(64 + index), AcLearningMode.DIRECTION)
            val capture = f.session(AcLearningMode.DIRECTION).captures.last()
            assertEquals(AcLearningPrerequisite.OPERATING, capture.condition!!.prerequisite)
            assertNull(capture.condition!!.timerMinutes)
            assertTrue(capture.pressedButton.contains("風向"))
            confirm(activity, f, AcLearningMode.DIRECTION)
        }
        val direction = f.session(AcLearningMode.DIRECTION)
        assertTrue(direction.isComplete)
        selectLearningMode(activity, f, AcLearningMode.TIMER_ON)
        selectTimer(activity, f, AcLearningMode.TIMER_ON, 60)
        val pending = f.session(AcLearningMode.TIMER_ON, timerMinutes = 60)
        val gate = CountDownLatch(1)
        f.server.enqueue(Response(temperatureSignal(66).toJson(), gate, allowDisconnect = true))
        onMain { control(activity, "ac-learning-receive").performClick() }
        f.server.nextGet()
        onMain {
            assertFalse("受信中にも条件の時間を変更できます。", spinner(activity, "ac-learning-timer").isEnabled)
            control(activity, "ac-learning-cancel").performClick()
        }
        selectTimer(activity, f, AcLearningMode.TIMER_ON, 90)
        val separate = f.session(AcLearningMode.TIMER_ON, timerMinutes = 90)
        gate.countDown(); f.server.awaitIdle(); settle()
        assertEquals("取消後の遅い応答を元の時間へ保存しました。", pending, f.session(AcLearningMode.TIMER_ON, timerMinutes = 60))
        assertEquals("取消後の遅い応答を別の時間へ保存しました。", separate, f.session(AcLearningMode.TIMER_ON, timerMinutes = 90))
        assertTrue(separate.captures.isEmpty())
        assertEquals(direction, f.session(AcLearningMode.DIRECTION))
        assertNull(f.server.requests.poll(200, TimeUnit.MILLISECONDS))
        f.assertProtected()
    }

    @Test
    fun nearCapacityCollectionKeepsEarlierWaveformsAndMeasuresMainDispatch() = withFixture { f ->
        val session = f.sessions.loadOrCreate(f.ac.id, f.ac.remoteModelId, AcLearningMode.TEMPERATURE)
        val draft = f.sessions.saveDraft(session, temperatureSignal(52), "http://127.0.0.1:1/messages", "温度▲")
        val archive = newAcSettingLearningSession(f.second.id, f.second.remoteModelId, AcLearningMode.TEMPERATURE)
        // Long raw intervals are valid retained data even when capture quality blocks confirmation.
        val signal = RemoSignal("us", 38, List(AcSettingLearningJson.MAX_INTERVALS_PER_CAPTURE) { Int.MAX_VALUE - it })
        val history = archive.copy(revision = 23, captures = List(23) {
            AcLearningCapture(UUID.randomUUID().toString(), archive.currentStepId, signal, "http://127.0.0.1:1/messages",
                archive.createdAtEpochMillis, "温度▲", condition = archive.currentStep.conditionSnapshot)
        })
        val nearLimit = AcSettingLearningJson.encode(readSessions(f.context) + history)
        val bytes = nearLimit.toByteArray(Charsets.UTF_8).size
        assertTrue("The fixture must be within 2% of the storage limit", bytes >= AcSettingLearningJson.MAX_JSON_BYTES * 98 / 100)
        val preferences = f.context.getSharedPreferences(AcSettingLearningStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        assertTrue(preferences.edit().putString(AcSettingLearningStore.STORAGE_KEY, nearLimit).commit())

        val activity = measureMain("open", bytes) { f.openDirect() }
        measureMain("confirm", bytes) {
            onMain { assertTrue(control(activity, "ac-learning-confirm").performClick()) }
            waitUntil("確認済みの次の条件が表示されません。") { onMain {
                control(activity, "ac-learning-receive").isEnabled && label(activity, "ac-learning-status").startsWith("次は")
            } }
        }
        assertEquals(draft.captures.single().id, f.session().acceptedCaptureIds[draft.currentStepId])
        measureMain("step", bytes) {
            onMain { spinner(activity, "ac-learning-step").setSelection(3) }
            waitUntil("次巡の条件が表示されません。") { onMain { label(activity, "ac-learning-status").contains("2回目") } }
        }
        measureMain("mode", bytes) {
            onMain { spinner(activity, "ac-learning-mode").setSelection(AcLearningMode.TIMER_ON.ordinal) }
            waitUntil("入タイマーが表示されません。") { onMain { label(activity, "ac-learning-status").contains("入タイマー") } }
        }
        measureMain("timer", bytes) {
            onMain { spinner(activity, "ac-learning-timer").setSelection(AC_LEARNING_TIMER_MINUTES.indexOf(90)) }
            waitUntil("変更後のタイマー時間が表示されません。") { onMain { label(activity, "ac-learning-status").contains("1.5時間") } }
        }
        val received = temperatureSignal(53)
        f.server.enqueue(Response(received.toJson()))
        measureMain("receive-and-save", bytes) {
            onMain { assertTrue(control(activity, "ac-learning-receive").performClick()) }
            f.server.nextGet()
            waitUntil("受信した資料が表示されません。") { onMain { control(activity, "ac-learning-confirm").isEnabled } }
        }
        assertEquals(received, f.session(AcLearningMode.TIMER_ON, timerMinutes = 90).captures.single().signal)
        assertEquals(history, f.session(deviceId = f.second.id))
        f.assertProtected()
    }

    @Test
    fun blockedStorageLeavesMainResponsiveAndRejectsAnOlderConfirmation() = withFixture { f ->
        var activity = f.openDirect()
        acquire(activity, f, temperatureSignal(52))
        val draft = f.session()
        val newer = synchronized(storageLock()) {
            runMainWithTimeout {
                control(activity, "ac-learning-confirm").performClick()
                assertFalse(control(activity, "ac-learning-receive").isEnabled)
            }
            // The competing writer already owns the lock and commits first.
            f.sessions.selectStep(draft, draft.steps[3].id)
        }
        waitUntil("古い確認を拒否した理由が表示されません。") { onMain {
            label(activity, "ac-learning-status").contains("別の画面で変更されました")
        } }
        assertEquals(newer, f.session())
        activity = f.recreate(activity)
        onMain { assertEquals(3, spinner(activity, "ac-learning-step").selectedItemPosition) }
        assertEquals(newer, f.session())
    }

    @Test
    fun changingTheTargetWhileConfirmationWaitsLeavesTheOldDraftUnconfirmed() = withFixture { f ->
        val activity = f.openDirect()
        acquire(activity, f, temperatureSignal(52))
        val draft = f.session()
        synchronized(storageLock()) {
            runMainWithTimeout {
                control(activity, "ac-learning-confirm").performClick()
                val preferences = f.context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
                assertTrue(preferences.edit().putString(SELECTION_KEY, f.second.id).commit())
                assertTrue(activity.isFinishing)
            }
        }
        assertEquals(draft, f.session())
        f.finishLearning()
        val reopened = f.openDirect()
        onMain { assertTrue(control(reopened, "ac-learning-confirm").isEnabled) }
        confirm(reopened, f)
        assertTrue(f.session().captures.single().confirmed)
    }

    private fun storageLock(): Any =
        checkNotNull(AcSettingLearningStore::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(null))

    private fun runMainWithTimeout(action: () -> Unit) {
        val task = FutureTask(Runnable { action() }, Unit)
        assertTrue(Handler(Looper.getMainLooper()).post(task))
        task.get(3, TimeUnit.SECONDS)
    }

    private fun <T> measureMain(operation: String, bytes: Int, action: () -> T): T {
        val looper = Looper.getMainLooper()
        var wallStart = 0L
        var cpuStart = 0L
        var wallMax = 0L
        var cpuMax = 0L
        onMain {
            looper.setMessageLogging { line ->
                if (line.startsWith(">>>>>")) {
                    wallStart = SystemClock.elapsedRealtimeNanos()
                    cpuStart = Debug.threadCpuTimeNanos()
                } else if (wallStart != 0L) {
                    wallMax = maxOf(wallMax, SystemClock.elapsedRealtimeNanos() - wallStart)
                    cpuMax = maxOf(cpuMax, Debug.threadCpuTimeNanos() - cpuStart)
                    wallStart = 0
                }
            }
        }
        try {
            return action()
        } finally {
            val measurement = onMain {
                looper.setMessageLogging(null)
                String.format(Locale.ROOT, "%s bytes=%d maxMainWallMs=%.2f maxMainCpuMs=%.2f",
                    operation, bytes, wallMax / 1_000_000.0, cpuMax / 1_000_000.0)
            }
            instrumentation.sendStatus(2, Bundle().apply { putString("AcLearning2957", measurement) })
        }
    }

    private inner class Fixture(val context: Context, val server: LoopbackServer, val baseline: List<IrRemoteDevice>, val ac: IrRemoteDevice, val second: IrRemoteDevice) {
        val irStore = InfraredRemoteStore(context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE))
        val sessions = AcSettingLearningStore(context)
        val infraredCalls = AtomicInteger()
        val controlStates = context.getSharedPreferences(ToshibaAcStateStore.PREFERENCES_NAME, Context.MODE_PRIVATE).all
        var deleted = false
        private var learning: AcSettingLearningActivity? = null
        private var main: InfraredRemotesActivity? = null
        private fun created(onCreate: (AcSettingLearningActivity) -> Unit = {}) = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED) {
                if (activity is InfraredRemotesActivity) {
                    val forbidden: (RemoSignal) -> Unit = { infraredCalls.incrementAndGet(); error("Learning must not emit IR") }
                    InfraredRemotesActivity::class.java.getDeclaredField("transmitSignal").apply { isAccessible = true }.set(activity, forbidden)
                }
                if (activity is AcSettingLearningActivity) onCreate(activity)
            }
        }
        fun openThroughAcEntry(): AcSettingLearningActivity {
            val next = AtomicReference<AcSettingLearningActivity>()
            val callback = created { next.set(it) }
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            monitor.addLifecycleCallback(callback)
            try {
                val activity = instrumentation.startActivitySync(InfraredRemotesActivity.learningIntent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as InfraredRemotesActivity
                main = activity
                instrumentation.waitForIdleSync()
                onMain {
                    val entry = views(activity.window.decorView).filterIsInstance<Button>().single { it.tag == "ac-setting-learning-open" }
                    assertTrue(entry.isShown && entry.isEnabled)
                    entry.performClick()
                }
                waitUntil("エアコン設定の学習画面へ移動しません。") { onMain { next.get()?.hasWindowFocus() == true } }
                return prepare(checkNotNull(next.get()))
            } finally { monitor.removeLifecycleCallback(callback) }
        }
        fun openDirect(device: IrRemoteDevice = ac): AcSettingLearningActivity {
            val preferences = context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
            check(preferences.edit().putString(SELECTION_KEY, device.id).commit())
            val activity = instrumentation.startActivitySync(AcSettingLearningActivity.learningIntent(context, device.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as AcSettingLearningActivity
            return prepare(activity)
        }
        private fun prepare(activity: AcSettingLearningActivity): AcSettingLearningActivity {
            learning = activity
            instrumentation.waitForIdleSync()
            waitUntil("学習画面を表示できません。") { onMain {
                activity.hasWindowFocus() && control(activity, "ac-learning-receive").let { it.width > 0 && it.isEnabled }
            } }
            onMain { tagged<EditText>(activity, "ac-learning-host").setText(server.host) }
            return activity
        }
        fun recreate(previous: AcSettingLearningActivity): AcSettingLearningActivity {
            val next = AtomicReference<AcSettingLearningActivity>()
            val callback = created { if (it !== previous) next.set(it) }
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            monitor.addLifecycleCallback(callback)
            try {
                onMain { previous.recreate() }
                waitUntil("学習画面を再作成できません。") { onMain { next.get()?.hasWindowFocus() == true } }
                return prepare(checkNotNull(next.get()))
            } finally { monitor.removeLifecycleCallback(callback) }
        }
        fun finishLearning() { learning?.let { onMain { it.finish() } }; learning = null; instrumentation.waitForIdleSync() }
        fun finishAll() { finishLearning(); main?.let { onMain { it.finish() } }; main = null; instrumentation.waitForIdleSync() }
        fun session(mode: AcLearningMode = AcLearningMode.TEMPERATURE, deviceId: String = ac.id, timerMinutes: Int? = null) = checkNotNull(sessions.load(deviceId, mode, timerMinutes))
        fun assertProtected() {
            val devices = irStore.load()
            if (deleted) assertFalse(devices.any { it.id == ac.id }) else assertEquals(ac, devices.single { it.id == ac.id })
            assertEquals(second, devices.single { it.id == second.id })
            assertEquals(baseline, devices.filterNot { it.id in setOf(ac.id, second.id) })
            assertEquals(controlStates, context.getSharedPreferences(ToshibaAcStateStore.PREFERENCES_NAME, Context.MODE_PRIVATE).all)
            assertEquals(0, infraredCalls.get())
        }
    }

    private fun withFixture(test: (Fixture) -> Unit) = LoopbackServer().use { server ->
        val context = instrumentation.targetContext
        val preferences = context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val irStore = InfraredRemoteStore(preferences)
        val baseline = irStore.load()
        val hadSelection = preferences.contains(SELECTION_KEY); val selection = preferences.getString(SELECTION_KEY, null)
        val hadHost = preferences.contains("host"); val host = preferences.getString("host", null)
        val diagnostics = listOf("remo-last-http-response.json", "remo-last-read-error.json", RemoDiagnostics.RECEIVE_ATTEMPT_FILE)
            .associate { name -> File(context.filesDir, name).let { it to it.takeIf(File::isFile)?.readBytes() } }
        val ac = IrRemoteDevice(UUID.randomUUID().toString(), "専用学習テストAC", "エアコン", appendToshibaAcActions(emptyList()).actions, RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id)
        val second = IrRemoteDevice(UUID.randomUUID().toString(), "専用学習テスト別AC", "エアコン")
        val ids = setOf(ac.id, second.id)
        val f = Fixture(context, server, baseline, ac, second)
        var originalFailure: Throwable? = null
        try {
            irStore.save(baseline + ac + second, expected = baseline)
            check(preferences.edit().putString(SELECTION_KEY, ac.id).commit())
            test(f)
        } catch (error: Throwable) { originalFailure = error; throw error }
        finally {
            val cleanups = listOf<() -> Unit>(
                { server.release(); f.finishAll(); server.awaitIdle(); settle() },
                { val current = irStore.load(); val remaining = current.filterNot { it.id in ids }; if (current != remaining) irStore.save(remaining, expected = current) },
                {
                    val currentSessions = readSessions(context).filterNot { it.deviceId in ids }
                    ids.forEach { f.sessions.removeDeviceSessions(it) }
                    assertEquals("他機器の収集履歴を変更しました。", currentSessions, readSessions(context))
                },
                {
                    val editor = preferences.edit()
                    if (preferences.getString(SELECTION_KEY, null) in ids) { if (hadSelection) editor.putString(SELECTION_KEY, selection) else editor.remove(SELECTION_KEY) }
                    if (preferences.getString("host", null) == server.host) { if (hadHost) editor.putString("host", host) else editor.remove("host") }
                    check(editor.commit())
                },
                {
                    diagnostics.forEach { (file, original) ->
                        val current = file.takeIf(File::isFile)?.let { JSONObject(it.readText()) }
                        if (current != null && (current.optString("server") == server.marker || current.optString("endpoint") == "http://${server.host}/messages")) {
                            val atomic = AtomicFile(file)
                            if (original == null) atomic.delete() else {
                                val output = atomic.startWrite()
                                try { output.write(original); atomic.finishWrite(output) }
                                catch (error: Throwable) { atomic.failWrite(output); throw error }
                            }
                        }
                    }
                },
            )
            var cleanupFailure: Throwable? = null
            cleanups.forEach { cleanup -> runCatching(cleanup).exceptionOrNull()?.let {
                if (cleanupFailure == null) cleanupFailure = it else cleanupFailure?.addSuppressed(it)
            } }
            cleanupFailure?.let { if (originalFailure == null) throw it else originalFailure?.addSuppressed(it) }
        }
    }

    private fun acquire(activity: Activity, f: Fixture, signal: RemoSignal, mode: AcLearningMode = AcLearningMode.TEMPERATURE, deviceId: String = f.ac.id, timerMinutes: Int? = null) {
        val before = f.session(mode, deviceId, timerMinutes)
        f.server.enqueue(Response(signal.toJson()))
        onMain { control(activity, "ac-learning-receive").performClick() }
        f.server.nextGet()
        waitUntil("取得した信号を下書きへ保存しません。") {
            f.session(mode, deviceId, timerMinutes).captures.size == before.captures.size + 1 && onMain { control(activity, "ac-learning-receive").isEnabled }
        }
        assertEquals(signal, f.session(mode, deviceId, timerMinutes).captures.last().signal)
        assertEquals(before.currentStepId, f.session(mode, deviceId, timerMinutes).currentStepId)
    }
    private fun confirm(activity: Activity, f: Fixture, mode: AcLearningMode = AcLearningMode.TEMPERATURE, deviceId: String = f.ac.id, timerMinutes: Int? = null) {
        val before = f.session(mode, deviceId, timerMinutes)
        val capture = before.captures.last()
        onMain {
            if (capture.quality.sameAsPreviousResponse) {
                val acknowledgement = tagged<CheckBox>(activity, "ac-learning-same-buffer-confirm")
                assertTrue(acknowledgement.isShown)
                if (!acknowledgement.isChecked) acknowledgement.performClick()
            }
            assertTrue("確認して次へ進めません。", control(activity, "ac-learning-confirm").isEnabled)
            control(activity, "ac-learning-confirm").performClick()
        }
        waitUntil("確認した下書きを採用しません。") {
            onMain { control(activity, "ac-learning-receive").isEnabled } &&
                f.session(mode, deviceId, timerMinutes).acceptedCaptureIds[capture.stepId] == capture.id
        }
    }
    private fun selectLearningMode(activity: Activity, f: Fixture, mode: AcLearningMode) {
        onMain { spinner(activity, "ac-learning-mode").setSelection(mode.ordinal) }
        instrumentation.waitForIdleSync()
        waitUntil("収集モードを切り替えられません。") {
            onMain { control(activity, "ac-learning-receive").isEnabled } && f.sessions.load(f.ac.id, mode) != null
        }
    }
    private fun selectTimer(activity: Activity, f: Fixture, mode: AcLearningMode, minutes: Int) {
        val index = AC_LEARNING_TIMER_MINUTES.indexOf(minutes)
        assertTrue("許可されていない時間をfixtureに指定しました。", index >= 0)
        onMain { spinner(activity, "ac-learning-timer").setSelection(index) }
        instrumentation.waitForIdleSync()
        waitUntil("指定時間の独立した収集資料へ切り替わりません。") {
            onMain { control(activity, "ac-learning-receive").isEnabled } && f.sessions.load(f.ac.id, mode, minutes) != null
        }
    }
    private fun temperatureSignal(halfDegrees: Int): RemoSignal {
        val base = toshibaAcSignal(ToshibaAcState(power = true, temperatureC = 26))
        return base.copy(data = base.data.toMutableList().apply { this[1] += (halfDegrees - 52) * 10 })
    }
    private fun readSessions(context: Context) = context.getSharedPreferences(AcSettingLearningStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        .getString(AcSettingLearningStore.STORAGE_KEY, null)?.let(AcSettingLearningJson::decode) ?: emptyList()
    private fun screenshot(activity: Activity, name: String, reveal: String? = null) {
        if (reveal != null) onMain { tagged<View>(activity, reveal).let { it.requestRectangleOnScreen(Rect(0, 0, it.width, it.height), true) } }
        val frames = CountDownLatch(1)
        onMain { activity.window.decorView.postOnAnimation { activity.window.decorView.postOnAnimation { frames.countDown() } } }
        assertTrue("画面描画が完了しません。", frames.await(2, TimeUnit.SECONDS))
        instrumentation.waitForIdleSync()
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try { File(instrumentation.targetContext.getExternalFilesDir(null), name).outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        } } finally { bitmap.recycle() }
    }
    private data class Response(val body: String, val gate: CountDownLatch? = null, val allowDisconnect: Boolean = false, val serverHeader: String? = null)
    private inner class LoopbackServer : AutoCloseable {
        val requests = LinkedBlockingQueue<Map<String, String>>()
        private val responses = LinkedBlockingQueue<Response>()
        private val allResponses = CopyOnWriteArrayList<Response>()
        private val listener = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val host = "127.0.0.1:${listener.localPort}"
        val marker = "Remo/ac-setting-learning-${UUID.randomUUID()}"
        private val active = AtomicReference<Socket?>()
        private val failure = AtomicReference<Throwable?>()
        private val thread = Thread({
            while (!listener.isClosed) try {
                listener.accept().use { socket ->
                    active.set(socket)
                    try {
                        socket.soTimeout = 2_000
                        val request = readLine(socket.getInputStream()).split(' ', limit = 3)
                        require(request.size == 3 && request[0] == "GET" && request[1] == "/messages")
                        val headers = mutableMapOf("method" to request[0], "path" to request[1])
                        while (true) {
                            val header = readLine(socket.getInputStream()); if (header.isEmpty()) break
                            val colon = header.indexOf(':'); require(colon > 0)
                            headers[header.substring(0, colon).lowercase(Locale.ROOT)] = header.substring(colon + 1).trim()
                        }
                        requests.put(headers)
                        val response = checkNotNull(responses.poll(3, TimeUnit.SECONDS)) { "Unexpected GET without a fixture response" }
                        check(response.gate?.await(4, TimeUnit.SECONDS) != false)
                        try {
                            val body = response.body.toByteArray(Charsets.UTF_8)
                            socket.getOutputStream().apply {
                                write(("HTTP/1.1 200 OK\r\nServer: ${response.serverHeader ?: marker}\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                                write(body); flush()
                            }
                        } catch (error: IOException) { if (!response.allowDisconnect) throw error }
                    } finally { active.compareAndSet(socket, null) }
                }
            } catch (error: Throwable) { if (!listener.isClosed) failure.set(error); break }
        }, "ac-setting-learning-loopback").apply { isDaemon = true; start() }
        fun enqueue(response: Response) { allResponses.add(response); responses.put(response) }
        fun nextGet() { val request = checkNotNull(requests.poll(5, TimeUnit.SECONDS)); assertEquals("GET", request["method"]); assertEquals("curl", request["x-requested-with"]) }
        fun release() = allResponses.forEach { it.gate?.countDown() }
        fun awaitIdle() { waitUntil("Loopback response did not finish") { active.get() == null }; failure.get()?.let { throw AssertionError("Loopback failed", it) } }
        override fun close() { release(); listener.close(); active.get()?.close(); thread.interrupt(); thread.join(1_000); assertFalse(thread.isAlive); failure.get()?.let { throw AssertionError("Loopback failed", it) } }
        private fun readLine(input: InputStream): String {
            val result = StringBuilder()
            while (true) { val value = input.read(); require(value != -1 && result.length < 8192); if (value == 10) return result.toString().removeSuffix("\r"); result.append(value.toChar()) }
        }
    }
    private fun control(activity: Activity, tag: String) = tagged<Button>(activity, tag)
    private fun spinner(activity: Activity, tag: String) = tagged<Spinner>(activity, tag)
    private fun label(activity: Activity, tag: String) = tagged<TextView>(activity, tag).text.toString()
    @Suppress("UNCHECKED_CAST")
    private fun <T : View> tagged(activity: Activity, tag: String) = views(activity.window.decorView).single { it.tag == tag } as T
    private fun views(root: View): List<View> = listOf(root) + if (root is ViewGroup) (0 until root.childCount).flatMap { views(root.getChildAt(it)) } else emptyList()
    private fun settle() { instrumentation.waitForIdleSync(); SystemClock.sleep(200); instrumentation.waitForIdleSync() }
    private fun waitUntil(message: String, condition: () -> Boolean) { val end = SystemClock.elapsedRealtime() + 6_000; while (!condition()) { if (SystemClock.elapsedRealtime() >= end) fail(message); SystemClock.sleep(15) } }
    private fun <T> onMain(block: () -> T): T { if (Looper.myLooper() == Looper.getMainLooper()) return block(); var result: Result<T>? = null; instrumentation.runOnMainSync { result = runCatching(block) }; return checkNotNull(result).getOrThrow() }
    private companion object { const val SELECTION_KEY = "selected_device_id" }
}
