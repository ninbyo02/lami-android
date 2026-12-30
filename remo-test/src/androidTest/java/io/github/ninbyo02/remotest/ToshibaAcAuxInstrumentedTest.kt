package io.github.ninbyo02.remotest

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.Spinner
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.InfraredRemotesActivity
import io.github.ninbyo02.lami.infrared.IrPlaybackMode
import io.github.ninbyo02.lami.infrared.IrRemoteAction
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import io.github.ninbyo02.lami.infrared.NatureCloudAcFixedButton
import io.github.ninbyo02.lami.infrared.PhoneInfraredSender
import io.github.ninbyo02.lami.infrared.RemoteControlApi
import io.github.ninbyo02.lami.infrared.RemoteControlPorts
import io.github.ninbyo02.lami.infrared.RemoteControlResult
import io.github.ninbyo02.lami.infrared.RemoteModel
import io.github.ninbyo02.lami.infrared.ToshibaAcAuxSavedState
import io.github.ninbyo02.lami.infrared.ToshibaAcAuxStateStore
import io.github.ninbyo02.lami.infrared.ToshibaAcDirection
import io.github.ninbyo02.lami.infrared.ToshibaAcFan
import io.github.ninbyo02.lami.infrared.ToshibaAcMode
import io.github.ninbyo02.lami.infrared.ToshibaAcSavedState
import io.github.ninbyo02.lami.infrared.ToshibaAcState
import io.github.ninbyo02.lami.infrared.ToshibaAcStateStore
import io.github.ninbyo02.lami.infrared.ToshibaAcTimerSelection
import io.github.ninbyo02.lami.infrared.appendToshibaAcActions
import io.github.ninbyo02.lami.infrared.bindToshibaAcSwing
import io.github.ninbyo02.lami.infrared.boundToshibaAcSwingAction
import io.github.ninbyo02.lami.infrared.newRemoteControlRequestId
import io.github.ninbyo02.lami.infrared.toshibaAcDirectionSignal
import io.github.ninbyo02.lami.infrared.toshibaAcSignal
import io.github.ninbyo02.lami.infrared.toshibaAcTimerSignal
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Native auxiliary controls. CREATED replaces IR before every gesture; no receiver, TV, or mic. */
@RunWith(AndroidJUnit4::class)
class ToshibaAcAuxInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun everyAllowedTimerTimeIsDraftOnlyAndExplicitSendOncePreservesSettingsAndResumesAfterRecreation() = withFixture { f ->
        var activity = f.open()
        val mainBefore = f.states.get(f.device.id)
        val allowed = (30..600 step 30).toList() + (660..1440 step 60).toList()
        onMain { assertFalse(key(activity, "TIMER_SEND").isEnabled) }
        (allowed + listOf<Int?>(null)).forEach { minutes ->
            onMain { key(activity, "TIMER_ON").performClick() }
            assertEquals(minutes, f.auxiliary.get(f.device.id).timerSelection.onMinutes)
            assertEquals(mainBefore, f.states.get(f.device.id))
            assertEquals("時間選択だけで赤外線を送りました。", 0, f.sender.calls.get())
        }
        // The boundary must be 9.5 -> 10 -> 11 hours; 10.5 is never selectable.
        assertEquals(listOf(570, 600, 660), allowed.drop(18).take(3))
        repeat(2) { onMain { key(activity, "TIMER_ON").performClick() } }
        repeat(3) { onMain { key(activity, "TIMER_OFF").performClick() } }
        val selection = ToshibaAcTimerSelection(onMinutes = 60, offMinutes = 90)
        assertEquals(selection, f.auxiliary.get(f.device.id).timerSelection)
        assertEquals(0, f.sender.calls.get())
        onMain { key(activity, "TIMER_CLEAR").performClick() }
        assertEquals(ToshibaAcTimerSelection(), f.auxiliary.get(f.device.id).timerSelection)
        assertEquals("選択のクリアを本体の取消送信として扱いました。", 0, f.sender.calls.get())
        repeat(2) { onMain { key(activity, "TIMER_ON").performClick() } }
        repeat(3) { onMain { key(activity, "TIMER_OFF").performClick() } }
        screenshot(activity)
        onMain { views(activity.window.decorView).filterIsInstance<Button>().single { it.tag == "ac-details-toggle" }.performClick() }
        screenshot(activity, "ac-aux-problem", "toshiba-ac-aux-controls.png")
        val expected = toshibaAcTimerSignal(mainBefore.desired, selection)
        pressAndWait(activity, f, "TIMER_SEND", expected)
        val savedAux = f.auxiliary.get(f.device.id)
        assertNotNull(savedAux.lastSentLabel)
        assertEquals(selection, savedAux.timerSelection)
        assertEquals("タイマー送信で基本設定・基本送信記録を書き換えました。", mainBefore, f.states.get(f.device.id))
        activity = f.recreate(activity)
        assertEquals(savedAux, f.auxiliary.get(f.device.id))
        assertEquals(mainBefore, f.states.get(f.device.id))
        onMain {
            assertTrue(key(activity, "TIMER_SEND").isEnabled)
            assertTrue(label(activity, "ac-aux-timer-selection").contains("1.0"))
            assertTrue(label(activity, "ac-aux-timer-selection").contains("1.5"))
        }
        assertEquals("画面再作成でタイマーを再送しました。", 1, f.sender.calls.get())
        val externallyEdited = savedAux.copy(timerSelection = ToshibaAcTimerSelection(onMinutes = 60, offMinutes = 120))
        f.auxiliary.save(f.device.id, externallyEdited)
        onMain { key(activity, "TIMER_ON").performClick() }
        assertEquals("古い表示の入予約変更で、別画面の切予約を上書きしました。", externallyEdited, f.auxiliary.get(f.device.id))
        onMain { assertTrue("競合後に最新の切予約を表示しません。", label(activity, "ac-aux-timer-selection").contains("2.0")) }
        assertEquals("古い表示の更新時に送信しました。", 1, f.sender.calls.get())
        onMain { key(activity, "TIMER_ON").performClick() }
        assertEquals(ToshibaAcTimerSelection(onMinutes = 90, offMinutes = 120), f.auxiliary.get(f.device.id).timerSelection)
        assertEquals("最新表示での時間編集だけで送信しました。", 1, f.sender.calls.get())
        assertEquals(mainBefore, f.states.get(f.device.id))
        f.assertUnrelatedPreserved()
    }

    @Test
    fun fiveDirectionsCycleWithOneSignalEachAndBusyClicksCannotRepeatOrAlterTheOldSwing() = withFixture { f ->
        val activity = f.open()
        val mainBefore = f.states.get(f.device.id)
        val oldSwing = boundToshibaAcSwingAction(f.device)
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(1)
        f.sender.gate.set(gate); f.sender.entered.set(entered)
        onMain { key(activity, "DIRECTION").performClick() }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        onMain {
            AUX_KEYS.forEach { assertFalse("処理中も補助操作が有効です：$it", key(activity, it).isEnabled) }
            key(activity, "DIRECTION").performClick()
            key(activity, "TIMER_ON").performClick()
            key(activity, "TIMER_SEND").performClick()
        }
        assertEquals(1, f.sender.calls.get())
        gate.countDown()
        waitUntil("最初の風向送信が完了しません。") { f.sender.signals.size == 1 && onMain { key(activity, "DIRECTION").isEnabled } }
        f.sender.gate.set(null); f.sender.entered.set(null)
        assertEquals(toshibaAcDirectionSignal(ToshibaAcDirection.TOP), f.sender.signals.single())
        assertEquals(ToshibaAcDirection.TOP, f.auxiliary.get(f.device.id).direction)
        assertEquals(ToshibaAcTimerSelection(), f.auxiliary.get(f.device.id).timerSelection)
        val next = listOf(ToshibaAcDirection.HIGH, ToshibaAcDirection.MIDDLE, ToshibaAcDirection.LOW,
            ToshibaAcDirection.BOTTOM, ToshibaAcDirection.TOP)
        next.forEach { direction ->
            pressAndWait(activity, f, "DIRECTION", toshibaAcDirectionSignal(direction))
            assertEquals(direction, f.auxiliary.get(f.device.id).direction)
            assertEquals(mainBefore, f.states.get(f.device.id))
            assertEquals(oldSwing, boundToshibaAcSwingAction(f.current()))
            onMain { assertTrue("既存の学習スイングを使えなくしました。", key(activity, "SWING").isEnabled) }
        }
        assertEquals(6, f.sender.signals.size)
        assertEquals(1, f.sender.maxConcurrent.get())
        f.assertUnrelatedPreserved()
    }

    @Test
    fun delayedUiCompletionKeepsTheLaterApiDirectionInHistory() = withFixture { f ->
        val timerSelection = ToshibaAcTimerSelection(onMinutes = 60)
        f.auxiliary.save(f.device.id, ToshibaAcAuxSavedState(timerSelection))
        val activity = f.open()
        val api = f.api()
        val revision = api.catalog().devices.single { it.id == f.device.id }.revision
        val worker = Executors.newSingleThreadExecutor()
        val latest = ToshibaAcAuxSavedState(timerSelection, ToshibaAcDirection.HIGH, "風向：${ToshibaAcDirection.HIGH.label}")
        try {
            onMain {
                assertTrue(key(activity, "DIRECTION").performClick())
                // Keep the UI callback queued while the first worker finishes and the API sends.
                val request = InfraredRemotesActivity::class.java.getDeclaredField("requestFuture")
                    .apply { isAccessible = true }.get(activity) as Future<*>
                request.get(3, TimeUnit.SECONDS)
                val result = worker.submit<RemoteControlResult> {
                    api.sendAcFixedButton(f.device.id, NatureCloudAcFixedButton.TILT, newRemoteControlRequestId(), revision)
                }.get(3, TimeUnit.SECONDS)
                assertTrue(result.message, result.ok && result.emitted)
                assertNull(result.historyWarning)
                assertEquals(latest, f.auxiliary.get(f.device.id))
            }
        } finally { worker.shutdownNow() }
        instrumentation.waitForIdleSync()
        assertEquals(listOf(toshibaAcDirectionSignal(ToshibaAcDirection.TOP),
            toshibaAcDirectionSignal(ToshibaAcDirection.HIGH)), f.sender.signals.toList())
        assertEquals(latest, f.auxiliary.get(f.device.id))
        onMain { assertEquals(latest.lastSentLabel, label(activity, "ac-aux-last-sent").substringAfter('\n')) }
        f.assertUnrelatedPreserved()
    }

    @Test
    fun timerSelectionKeepsTheLatestHistoryWhileTheApiIsSending() = withFixture { f ->
        val activity = f.open()
        val api = f.api()
        val revision = api.catalog().devices.single { it.id == f.device.id }.revision
        val worker = Executors.newSingleThreadExecutor()
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(1)
        f.sender.gate.set(gate)
        f.sender.entered.set(entered)
        try {
            val request = worker.submit<RemoteControlResult> {
                api.sendAcFixedButton(f.device.id, NatureCloudAcFixedButton.TILT, newRemoteControlRequestId(), revision)
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            onMain { assertTrue(key(activity, "TIMER_ON").performClick()) }
            assertEquals(ToshibaAcAuxSavedState(), f.auxiliary.get(f.device.id))
            gate.countDown()
            val result = request.get(3, TimeUnit.SECONDS)
            assertTrue(result.message, result.ok && result.emitted)
            assertNull(result.historyWarning)
        } finally {
            gate.countDown()
            worker.shutdownNow()
        }
        val sent = ToshibaAcAuxSavedState(direction = ToshibaAcDirection.TOP,
            lastSentLabel = "風向：${ToshibaAcDirection.TOP.label}")
        assertEquals(sent, f.auxiliary.get(f.device.id))
        onMain {
            key(activity, "TIMER_ON").performClick() // Refresh the stale display.
            key(activity, "TIMER_ON").performClick()
        }
        assertEquals(sent.copy(timerSelection = ToshibaAcTimerSelection(onMinutes = 30)), f.auxiliary.get(f.device.id))
        assertEquals(listOf(toshibaAcDirectionSignal(ToshibaAcDirection.TOP)), f.sender.signals.toList())
        f.assertUnrelatedPreserved()
    }

    @Test
    fun cancellationSendsOneNormalStateOnlyWhileRunningAndStoppedOffOnlyCannotTransmit() = withFixture { f ->
        f.auxiliary.save(f.device.id, ToshibaAcAuxSavedState(ToshibaAcTimerSelection(60, 120)))
        var activity = f.open()
        val running = f.states.get(f.device.id).desired
        onMain { assertTrue(key(activity, "TIMER_CANCEL").isEnabled) }
        pressAndWait(activity, f, "TIMER_CANCEL", toshibaAcSignal(running))
        assertEquals(ToshibaAcSavedState(running, running), f.states.get(f.device.id))
        assertEquals(ToshibaAcTimerSelection(), f.auxiliary.get(f.device.id).timerSelection)
        f.finish()
        val stopped = running.copy(power = false)
        f.states.save(f.device.id, ToshibaAcSavedState(stopped, running))
        activity = f.open()
        val calls = f.sender.calls.get()
        onMain {
            assertFalse(key(activity, "TIMER_CANCEL").isEnabled)
            key(activity, "TIMER_CANCEL").performClick()
            key(activity, "TIMER_OFF").performClick()
            assertFalse(key(activity, "TIMER_SEND").isEnabled)
            key(activity, "TIMER_SEND").performClick()
        }
        assertEquals("停止中の取消／切だけの予約を送りました。", calls, f.sender.calls.get())
        assertEquals(ToshibaAcSavedState(stopped, running), f.states.get(f.device.id))
        onMain { key(activity, "TIMER_ON").performClick(); assertTrue(key(activity, "TIMER_SEND").isEnabled) }
        val stoppedSelection = ToshibaAcTimerSelection(onMinutes = 30, offMinutes = 30)
        pressAndWait(activity, f, "TIMER_SEND", toshibaAcTimerSignal(stopped, stoppedSelection))
        assertEquals(ToshibaAcSavedState(stopped, running), f.states.get(f.device.id))
        onMain { assertFalse(key(activity, "TIMER_CANCEL").isEnabled) }
        f.finish()
        val auxPreferences = f.context.getSharedPreferences(ToshibaAcAuxStateStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val invalid = "{\"version\":1,\"timerSelection\":{\"onMinutes\":\"30\",\"offMinutes\":null},\"direction\":null,\"lastSentLabel\":null}"
        check(auxPreferences.edit().putString(f.device.id, invalid).commit())
        activity = f.open()
        val beforeBlocked = f.sender.calls.get()
        onMain {
            AUX_KEYS.forEach { assertFalse("補助設定が不正でも操作できます：$it", key(activity, it).isEnabled) }
            assertTrue("補助設定の読取失敗で基本操作も無効になりました。", key(activity, "COOL").isEnabled)
            key(activity, "DIRECTION").performClick(); key(activity, "TIMER_SEND").performClick()
        }
        assertEquals(beforeBlocked, f.sender.calls.get())
        assertEquals("不正な補助設定を初期値で上書きしました。", invalid, auxPreferences.getString(f.device.id, null))
        assertEquals(ToshibaAcSavedState(stopped, running), f.states.get(f.device.id))
        f.assertUnrelatedPreserved()
    }

    @Test
    fun staleDeviceControlsAndASelectionChangedDuringTransmissionCannotWriteOrSendForAnotherTarget() = withFixture { f ->
        f.auxiliary.save(f.device.id, ToshibaAcAuxSavedState(ToshibaAcTimerSelection(onMinutes = 30)))
        var activity = f.open()
        val beforeMain = f.states.get(f.device.id)
        val beforeAux = f.auxiliary.get(f.device.id)
        val oldTimer = onMain { key(activity, "TIMER_SEND") }
        val oldDirection = onMain { key(activity, "DIRECTION") }
        select(activity, f.second)
        onMain { oldTimer.performClick(); oldDirection.performClick() }
        assertEquals(0, f.sender.calls.get())
        assertEquals(beforeMain, f.states.get(f.device.id))
        assertEquals(beforeAux, f.auxiliary.get(f.device.id))
        assertEquals(ToshibaAcAuxSavedState(), f.auxiliary.get(f.second.id))
        select(activity, f.device)
        val secondHistory = ToshibaAcAuxSavedState(direction = ToshibaAcDirection.LOW,
            lastSentLabel = "風向：${ToshibaAcDirection.LOW.label}")
        f.auxiliary.save(f.second.id, secondHistory)
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(1)
        f.sender.gate.set(gate); f.sender.entered.set(entered)
        onMain { key(activity, "TIMER_SEND").performClick() }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        select(activity, f.second)
        gate.countDown()
        waitUntil("対象変更前に開始した模擬送信が終了しません。") { f.sender.active.get() == 0 }
        instrumentation.waitForIdleSync()
        assertEquals("対象変更後に元の機器の履歴を書きました。", beforeAux, f.auxiliary.get(f.device.id))
        assertEquals(beforeMain, f.states.get(f.device.id))
        assertEquals(secondHistory, f.auxiliary.get(f.second.id))
        assertEquals(1, f.sender.calls.get())
        f.sender.gate.set(null); f.sender.entered.set(null)
        f.finish()
        check(f.preferences.edit().putString(SELECTION_KEY, f.device.id).commit())
        activity = f.open()
        onMain {
            check(f.preferences.edit().putString(SELECTION_KEY, f.second.id).commit())
            key(activity, "DIRECTION").performClick(); key(activity, "TIMER_SEND").performClick()
        }
        assertEquals("保存上の選択変更を無視して送信しました。", 1, f.sender.calls.get())
        assertEquals(beforeAux, f.auxiliary.get(f.device.id))
        assertEquals(beforeMain, f.states.get(f.device.id))
        f.assertUnrelatedPreserved()
    }

    private class FakeSender {
        val signals = CopyOnWriteArrayList<RemoSignal>()
        val calls = AtomicInteger(); val active = AtomicInteger(); val maxConcurrent = AtomicInteger()
        val gate = AtomicReference<CountDownLatch?>(null); val entered = AtomicReference<CountDownLatch?>(null)
        fun send(signal: RemoSignal) {
            calls.incrementAndGet()
            val concurrent = active.incrementAndGet()
            maxConcurrent.updateAndGet { maxOf(it, concurrent) }
            try {
                entered.get()?.countDown()
                check(gate.get()?.await(5, TimeUnit.SECONDS) != false)
                signals.add(signal.copy(data = signal.data.toList()))
            } finally { active.decrementAndGet() }
        }
    }

    private inner class Fixture(val context: Context, val baseline: List<IrRemoteDevice>, val device: IrRemoteDevice,
        val second: IrRemoteDevice, val light: IrRemoteDevice) {
        val preferences = context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val store = InfraredRemoteStore(preferences)
        val states = ToshibaAcStateStore(context)
        val auxiliary = ToshibaAcAuxStateStore(context)
        val sender = FakeSender()
        fun api() = RemoteControlApi(RemoteControlPorts(
            loadDevices = store::load,
            capabilities = PhoneInfraredSender(context)::capabilities,
            transmit = sender::send,
            loadAcState = states::get,
            saveAcState = states::save,
            loadAcAuxState = auxiliary::get,
            saveAcAuxState = auxiliary::save,
        ))
        private var activity: InfraredRemotesActivity? = null
        private fun callback(created: (InfraredRemotesActivity) -> Unit = {}) = ActivityLifecycleCallback { next, stage ->
            if (next is InfraredRemotesActivity && stage == Stage.CREATED) {
                val fake: (RemoSignal) -> Unit = sender::send
                InfraredRemotesActivity::class.java.getDeclaredField("transmitSignal").apply { isAccessible = true }.set(next, fake)
                created(next)
            }
        }
        fun open(): InfraredRemotesActivity {
            val monitor = ActivityLifecycleMonitorRegistry.getInstance(); val callback = callback()
            monitor.addLifecycleCallback(callback)
            val next = try { instrumentation.startActivitySync(InfraredRemotesActivity.operationIntent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as InfraredRemotesActivity }
                finally { monitor.removeLifecycleCallback(callback) }
            activity = next; instrumentation.waitForIdleSync()
            waitUntil("エアコンの補助操作を表示できません。") { onMain { next.hasWindowFocus() && key(next, "TIMER_SEND").width > 0 } }
            return next
        }
        fun recreate(previous: InfraredRemotesActivity): InfraredRemotesActivity {
            val next = AtomicReference<InfraredRemotesActivity>()
            val callback = callback { if (it !== previous) next.set(it) }
            val monitor = ActivityLifecycleMonitorRegistry.getInstance(); monitor.addLifecycleCallback(callback)
            try {
                onMain { previous.recreate() }
                waitUntil("補助操作画面を再作成できません。") { onMain { next.get()?.hasWindowFocus() == true } }
                instrumentation.waitForIdleSync()
                return checkNotNull(next.get()).also { activity = it }
            } finally { monitor.removeLifecycleCallback(callback) }
        }
        fun finish() { activity?.let { onMain { it.finish() } }; activity = null; instrumentation.waitForIdleSync() }
        fun current() = store.load().single { it.id == device.id }
        fun assertUnrelatedPreserved() {
            assertEquals(device, current())
            assertEquals(second, store.load().single { it.id == second.id })
            assertEquals(light, store.load().single { it.id == light.id })
            assertEquals(baseline, store.load().filterNot { it.id in setOf(device.id, second.id, light.id) })
        }
    }

    private fun withFixture(test: (Fixture) -> Unit) {
        val context = instrumentation.targetContext
        val capabilities = PhoneInfraredSender(context).capabilities()
        assertTrue("この試験端末には38kHzの送信機能が必要です。", capabilities.hasEmitter && capabilities.problem == null && capabilities.carrierRangesHz.any { 38_000 in it })
        val preferences = context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val mainPreferences = context.getSharedPreferences(ToshibaAcStateStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val auxPreferences = context.getSharedPreferences(ToshibaAcAuxStateStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val mainBefore = mainPreferences.all.toMap(); val auxiliaryBefore = auxPreferences.all.toMap()
        val store = InfraredRemoteStore(preferences); val baseline = store.load()
        val hadSelection = preferences.contains(SELECTION_KEY); val selection = preferences.getString(SELECTION_KEY, null)
        val ordinaryBefore = preferences.all - InfraredRemoteStore.STORAGE_KEY - SELECTION_KEY
        val swing = IrRemoteAction(UUID.randomUUID().toString(), "既存の学習スイング", RemoSignal("us", 38,
            listOf(9_000, 4_500, 500, 500, 500, 1_500, 500)), IrPlaybackMode.ORIGINAL)
        val device = bindToshibaAcSwing(IrRemoteDevice(UUID.randomUUID().toString(), "補助操作テストAC", "エアコン",
            appendToshibaAcActions(emptyList()).actions + swing, RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id), swing.id)
        val second = IrRemoteDevice(UUID.randomUUID().toString(), "補助操作テスト別AC", "エアコン",
            appendToshibaAcActions(emptyList()).actions, RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id)
        val light = IrRemoteDevice(UUID.randomUUID().toString(), "補助操作テスト照明", "照明")
        val ids = setOf(device.id, second.id, light.id)
        val f = Fixture(context, baseline, device, second, light)
        var primaryFailure: Throwable? = null
        try {
            store.save(baseline + device + second + light, expected = baseline)
            check(preferences.edit().putString(SELECTION_KEY, device.id).commit())
            val running = ToshibaAcState(power = true, mode = ToshibaAcMode.HEAT, temperatureC = 27.5, fan = ToshibaAcFan.QUIET)
            f.states.save(device.id, ToshibaAcSavedState(running))
            test(f)
            assertEquals(ordinaryBefore, preferences.all - InfraredRemoteStore.STORAGE_KEY - SELECTION_KEY)
            assertEquals(mainBefore, mainPreferences.all.filterKeys { it !in ids })
            assertEquals(auxiliaryBefore, auxPreferences.all.filterKeys { it !in ids })
        } catch (error: Throwable) { primaryFailure = error; throw error }
        finally {
            val cleanup = listOf<() -> Unit>(
                { f.sender.gate.get()?.countDown(); f.finish(); waitUntil("補助操作の模擬送信が終了しません。") { f.sender.active.get() == 0 } },
                { val current = store.load(); val remaining = current.filterNot { it.id in ids }; if (remaining != current) store.save(remaining, expected = current) },
                { if (preferences.getString(SELECTION_KEY, null) in ids) {
                    val editor = preferences.edit(); if (hadSelection) editor.putString(SELECTION_KEY, selection) else editor.remove(SELECTION_KEY)
                    check(editor.commit())
                } },
                { ids.forEach(f.states::remove); check(mainPreferences.edit().apply { ids.forEach(::remove) }.commit()); assertEquals(mainBefore, mainPreferences.all) },
                { ids.forEach(f.auxiliary::remove); check(auxPreferences.edit().apply { ids.forEach(::remove) }.commit()); assertEquals(auxiliaryBefore, auxPreferences.all) },
            )
            var cleanupFailure: Throwable? = null
            cleanup.forEach { action -> runCatching(action).exceptionOrNull()?.let { error ->
                if (cleanupFailure == null) cleanupFailure = error else cleanupFailure?.addSuppressed(error)
            } }
            cleanupFailure?.let { if (primaryFailure == null) throw it else primaryFailure?.addSuppressed(it) }
        }
    }

    private fun pressAndWait(activity: Activity, f: Fixture, operation: String, expected: RemoSignal) {
        val calls = f.sender.calls.get(); val count = f.sender.signals.size
        onMain { assertTrue("補助操作が無効です：$operation", key(activity, operation).isEnabled); key(activity, operation).performClick() }
        waitUntil("補助操作の単発送信が完了しません：$operation") {
            f.sender.signals.size == count + 1 && onMain { key(activity, "DIRECTION").isEnabled }
        }
        assertEquals(expected, f.sender.signals.last())
        SystemClock.sleep(120)
        assertEquals("補助操作を自動で再送しました。", calls + 1, f.sender.calls.get())
    }
    private fun select(activity: Activity, device: IrRemoteDevice) {
        onMain {
            val spinner = views(activity.window.decorView).filterIsInstance<Spinner>().single { it.contentDescription?.toString() == "操作する機器" }
            spinner.setSelection((0 until spinner.count).single { spinner.getItemAtPosition(it).toString() == "${device.name}（${device.category}）" })
        }
        instrumentation.waitForIdleSync()
        waitUntil("補助操作の対象が切り替わりません。") { onMain { views(activity.window.decorView).filterIsInstance<Spinner>().single {
            it.contentDescription?.toString() == "操作する機器"
        }.selectedItem.toString() == "${device.name}（${device.category}）" } }
    }
    private fun screenshot(activity: Activity, target: String = "ac-aux-timer-selection", name: String = "toshiba-ac-aux-timers.png") {
        onMain { views(activity.window.decorView).single { it.tag == target }.let {
            it.requestRectangleOnScreen(Rect(0, 0, it.width, it.height), true)
        } }
        val frames = CountDownLatch(1)
        onMain { activity.window.decorView.postOnAnimation { activity.window.decorView.postOnAnimation { frames.countDown() } } }
        assertTrue(frames.await(2, TimeUnit.SECONDS)); instrumentation.waitForIdleSync()
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try { File(instrumentation.targetContext.getExternalFilesDir(null), name).outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        } } finally { bitmap.recycle() }
    }
    private fun key(activity: Activity, id: String) = views(activity.window.decorView).filterIsInstance<Button>().single { it.tag == "ac-operation:$id" }
    private fun label(activity: Activity, tag: String) = views(activity.window.decorView).filterIsInstance<TextView>().single { it.tag == tag }.text.toString()
    private fun views(root: View): List<View> = listOf(root) + if (root is ViewGroup) (0 until root.childCount).flatMap { views(root.getChildAt(it)) } else emptyList()
    private fun waitUntil(message: String, condition: () -> Boolean) { val end = SystemClock.elapsedRealtime() + 6_000; while (!condition()) { if (SystemClock.elapsedRealtime() >= end) fail(message); SystemClock.sleep(15) } }
    private fun <T> onMain(block: () -> T): T { if (Looper.myLooper() == Looper.getMainLooper()) return block(); var result: Result<T>? = null; instrumentation.runOnMainSync { result = runCatching(block) }; return checkNotNull(result).getOrThrow() }
    private companion object {
        const val SELECTION_KEY = "selected_device_id"
        val AUX_KEYS = listOf("DIRECTION", "TIMER_ON", "TIMER_OFF", "TIMER_SEND", "TIMER_CANCEL", "TIMER_CLEAR")
    }
}
