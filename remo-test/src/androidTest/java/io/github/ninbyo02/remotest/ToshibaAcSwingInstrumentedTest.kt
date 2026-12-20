package io.github.ninbyo02.remotest

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.InfraredRemotesActivity
import io.github.ninbyo02.lami.infrared.IrPlaybackMode
import io.github.ninbyo02.lami.infrared.IrRemoteAction
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import io.github.ninbyo02.lami.infrared.PhoneInfraredSender
import io.github.ninbyo02.lami.infrared.RemoteModel
import io.github.ninbyo02.lami.infrared.ToshibaAcFan
import io.github.ninbyo02.lami.infrared.ToshibaAcMode
import io.github.ninbyo02.lami.infrared.ToshibaAcSavedState
import io.github.ninbyo02.lami.infrared.ToshibaAcState
import io.github.ninbyo02.lami.infrared.ToshibaAcStateStore
import io.github.ninbyo02.lami.infrared.appendToshibaAcActions
import io.github.ninbyo02.lami.infrared.bindToshibaAcSwing
import io.github.ninbyo02.lami.infrared.boundToshibaAcSwingAction
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit learned bindings on real controls. All IR is replaced before the first gesture. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class ToshibaAcSwingInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun learnedSwingUsesTheSameButtonAndOneUnchangedWaveformWithoutPredictingPowerOrSwing() = withFixture { f ->
        val running = ToshibaAcState(power = true, mode = ToshibaAcMode.COOL, temperatureC = 26.5, fan = ToshibaAcFan.QUIET)
        f.states.save(f.expected.id, ToshibaAcSavedState(running, running))
        val activity = f.open()
        val swing = onMain { key(activity, "SWING") }
        onMain {
            assertTrue(swing.isEnabled)
            assertTrue(swing.text.toString().contains("スイング"))
            assertFalse(swing.isLongClickable)
            assertTrue(key(activity, "DIRECTION").isEnabled)
        }
        screenshot(activity)
        val beforeBounds = bounds(swing)
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(1)
        f.sender.gate.set(gate); f.sender.entered.set(entered)
        onMain { swing.performClick() }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        onMain {
            assertFalse("送信中もスイングが有効です。", swing.isEnabled)
            swing.performClick()
            key(activity, "TEMP_UP").performClick()
        }
        assertEquals(1, f.sender.calls.get())
        gate.countDown()
        waitUntil("学習したスイングの送信が完了しません。") {
            f.sender.signals.size == 1 && !f.states.get(f.expected.id).desired.power && onMain { swing.isEnabled }
        }
        f.sender.gate.set(null); f.sender.entered.set(null)
        assertEquals("波形や周波数を書き換えました。", f.swing.signal, f.sender.signals.single())
        assertSame(swing, onMain { key(activity, "SWING") })
        assertEquals(beforeBounds, bounds(swing))
        assertEquals(ToshibaAcSavedState(running.copy(power = false), null), f.states.get(f.expected.id))
        onMain { key(activity, "TEMP_UP").performClick() }
        assertEquals(running.copy(power = false, temperatureC = 27.0), f.states.get(f.expected.id).desired)
        assertEquals("学習送信後の温度編集で再運転しました。", 1, f.sender.calls.get())

        val down = onMain {
            val now = SystemClock.uptimeMillis()
            dispatch(swing, now, MotionEvent.ACTION_DOWN)
            now
        }
        SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 100)
        assertEquals("スイングを長押し中に連続送信しました。", 1, f.sender.calls.get())
        onMain { dispatch(swing, down, MotionEvent.ACTION_UP) }
        waitUntil("指を離した通常クリックが届きません。") { f.sender.signals.size == 2 && onMain { swing.isEnabled } }
        SystemClock.sleep(180)
        assertEquals(2, f.sender.calls.get())
        assertTrue(f.sender.signals.all { it == f.swing.signal })
        assertNull(f.states.get(f.expected.id).lastSent)
        f.assertPreserved()
    }

    @Test
    fun unsupportedFrequencyAndChangedOrMissingAssignmentsCannotTransmitFromStaleButtons() = withFixture(frequency = 31) { f ->
        val capabilities = PhoneInfraredSender(f.context).capabilities()
        assertTrue("この試験端末は31kHzを受け付けます。", capabilities.carrierRangesHz.none { 31_000 in it })
        var activity = f.open()
        val saved = f.states.get(f.expected.id)
        openAcDetails(activity)
        onMain {
            assertFalse("非対応周波数の学習スイングが有効です。", key(activity, "SWING").isEnabled)
            val problem = swingProblem(activity)
            assertTrue("非対応の31kHzを説明していません。", problem.isShown && problem.text.toString().contains("31"))
            key(activity, "SWING").performClick()
        }
        assertEquals(0, f.sender.calls.get())
        assertEquals(saved, f.states.get(f.expected.id))
        f.finish()
        val broken = f.swing.copy(signal = f.swing.signal.copy(freq = 38,
            data = f.swing.signal.data.toMutableList().apply { this[0] = 65_535 }))
        f.replace(f.expected.copy(actions = f.expected.actions.map { if (it.id == broken.id) broken else it }))
        activity = f.open()
        openAcDetails(activity)
        onMain {
            assertFalse("長いON区間の不正な38kHz信号が有効です。", key(activity, "SWING").isEnabled)
            assertTrue("再学習が必要な理由を表示しません。", swingProblem(activity).isShown && swingProblem(activity).text.isNotBlank())
            key(activity, "SWING").performClick()
        }
        assertEquals(0, f.sender.calls.get())
        assertEquals("不正な波形を修復して上書きしました。", broken, f.current().actions.single { it.id == broken.id })
        f.finish()
        val supported = f.swing.copy(signal = f.swing.signal.copy(freq = 38))
        f.replace(f.expected.copy(actions = f.expected.actions.map { if (it.id == supported.id) supported else it }))
        activity = f.open()
        val stale = onMain { key(activity, "SWING") }
        assertTrue(onMain { stale.isEnabled })
        select(activity, f.light)
        onMain { stale.performClick() }
        assertEquals("別機器選択後に古いスイングViewが送信しました。", 0, f.sender.calls.get())
        select(activity, f.expected)
        val staleBinding = onMain { key(activity, "SWING") }
        f.replace(bindToshibaAcSwing(f.expected, null))
        onMain { staleBinding.performClick() }
        assertEquals("解除後に古いスイングViewが送信しました。", 0, f.sender.calls.get())
        f.finish()
        activity = f.open()
        onMain { assertFalse(key(activity, "SWING").isEnabled) }
        assertNull(boundToshibaAcSwingAction(f.current()))
        assertEquals(saved, f.states.get(f.expected.id))
        f.assertPreserved()
    }

    @Test
    fun onlyExplicitUiAssignmentPersistsThroughRecreationAndDeletionClearsItWithoutDeletingOtherSignals() = withFixture(bound = false) { f ->
        var activity = f.open()
        onMain { assertFalse("名前だけでスイングに割り当てました。", key(activity, "SWING").isEnabled) }
        assertTrue(f.expected.actions.any { it.name == "スイング" })
        f.finish()
        activity = f.open(learning = true)
        assign(activity, f.swing)
        f.expected = f.current()
        assertEquals(f.swing.id, f.expected.acSwingActionId)
        assertEquals(f.originalActions, f.expected.actions)
        assertEquals(f.swing, boundToshibaAcSwingAction(f.expected))
        f.finish()
        activity = f.open()
        assertTrue(onMain { key(activity, "SWING").isEnabled })
        activity = f.recreate(activity)
        assertTrue(onMain { key(activity, "SWING").isEnabled })
        assertEquals(f.swing.id, f.current().acSwingActionId)
        assertEquals(0, f.sender.calls.get())
        f.finish()
        activity = f.open(learning = true)
        openDeviceSettings(activity)
        onMain { button(activity, "スイングの割り当てを解除").let { assertTrue(it.isShown && it.isEnabled); it.performClick() } }
        instrumentation.waitForIdleSync()
        f.expected = f.current()
        assertNull(f.expected.acSwingActionId)
        assertEquals(f.originalActions, f.expected.actions)
        assign(activity, f.swing)
        f.expected = f.current()
        selectActionMenuItem(activity, f.swing.id, "削除")
        instrumentation.waitForIdleSync()
        onMain { popupViews(activity).filterIsInstance<Button>().single { it.text.toString() == "削除" && it.isShown }.performClick() }
        instrumentation.waitForIdleSync()
        f.expected = f.current()
        assertNull("削除した信号の割り当てが残りました。", f.expected.acSwingActionId)
        assertEquals(f.originalActions.filterNot { it.id == f.swing.id }, f.expected.actions)
        f.finish()
        activity = f.open()
        onMain { assertFalse(key(activity, "SWING").isEnabled) }
        assertEquals(0, f.sender.calls.get())
        f.assertPreserved()
    }

    private class FakeSender {
        val signals = CopyOnWriteArrayList<RemoSignal>()
        val calls = AtomicInteger()
        val running = AtomicInteger()
        val gate = AtomicReference<CountDownLatch?>(null)
        val entered = AtomicReference<CountDownLatch?>(null)
        fun send(signal: RemoSignal) {
            calls.incrementAndGet(); running.incrementAndGet()
            try {
                entered.get()?.countDown()
                check(gate.get()?.await(4, TimeUnit.SECONDS) != false)
                signals.add(signal.copy(data = signal.data.toList()))
            } finally { running.decrementAndGet() }
        }
    }

    private inner class Fixture(
        val context: Context,
        val store: InfraredRemoteStore,
        val baseline: List<IrRemoteDevice>,
        var expected: IrRemoteDevice,
        val light: IrRemoteDevice,
        val swing: IrRemoteAction,
    ) {
        val originalActions = expected.actions
        val sender = FakeSender()
        val states = ToshibaAcStateStore(context)
        private var active: InfraredRemotesActivity? = null
        private fun callback(created: (InfraredRemotesActivity) -> Unit = {}) = ActivityLifecycleCallback { next, stage ->
            if (next is InfraredRemotesActivity && stage == Stage.CREATED) {
                val fake: (RemoSignal) -> Unit = { sender.send(it) }
                InfraredRemotesActivity::class.java.getDeclaredField("transmitSignal").apply { isAccessible = true }.set(next, fake)
                created(next)
            }
        }
        fun open(learning: Boolean = false): InfraredRemotesActivity {
            val callback = callback()
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            monitor.addLifecycleCallback(callback)
            val activity = try { instrumentation.startActivitySync((if (learning) InfraredRemotesActivity.learningIntent(context)
                else InfraredRemotesActivity.operationIntent(context)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as InfraredRemotesActivity }
                finally { monitor.removeLifecycleCallback(callback) }
            active = activity
            instrumentation.waitForIdleSync()
            waitUntil("エアコン画面を表示できません。") { onMain { activity.hasWindowFocus() && (learning || key(activity, "SWING").width > 0) } }
            return activity
        }
        fun recreate(previous: InfraredRemotesActivity): InfraredRemotesActivity {
            val next = AtomicReference<InfraredRemotesActivity>()
            val callback = callback { if (it !== previous) next.set(it) }
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            monitor.addLifecycleCallback(callback)
            try {
                onMain { previous.recreate() }
                waitUntil("エアコン画面を再作成できません。") { onMain { next.get()?.hasWindowFocus() == true } }
                return checkNotNull(next.get()).also { active = it }
            } finally { monitor.removeLifecycleCallback(callback) }
        }
        fun finish() { active?.let { onMain { it.finish() } }; active = null; instrumentation.waitForIdleSync() }
        fun current() = store.load().single { it.id == expected.id }
        fun replace(device: IrRemoteDevice) {
            val current = store.load()
            store.save(current.map { if (it.id == device.id) device else it }, expected = current)
            expected = device
        }
        fun assertPreserved() {
            assertEquals(expected, current())
            assertEquals(light, store.load().single { it.id == light.id })
            assertEquals(baseline, store.load().filterNot { it.id in setOf(expected.id, light.id) })
        }
    }

    private fun withFixture(frequency: Int = 38, bound: Boolean = true, test: (Fixture) -> Unit) {
        val context = instrumentation.targetContext
        val preferences = context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val statePreferences = context.getSharedPreferences(ToshibaAcStateStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val stateBaseline = statePreferences.all
        val store = InfraredRemoteStore(preferences)
        val baseline = store.load()
        val hadSelection = preferences.contains(SELECTION_KEY)
        val selection = preferences.getString(SELECTION_KEY, null)
        val swing = IrRemoteAction(UUID.randomUUID().toString(), "上下の揺れ（学習）",
            RemoSignal("us", frequency, listOf(9_000, 4_500, 500, 500, 500, 1_500, 500)), IrPlaybackMode.ORIGINAL)
        val lookalike = swing.copy(id = UUID.randomUUID().toString(), name = "スイング",
            signal = RemoSignal("us", 38, listOf(8_500, 4_000, 500, 1_500, 500, 500, 500)))
        val unbound = IrRemoteDevice(UUID.randomUUID().toString(), "スイング試験エアコン", "エアコン",
            appendToshibaAcActions(emptyList()).actions + swing + lookalike, RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id)
        val ac = if (bound) bindToshibaAcSwing(unbound, swing.id) else unbound
        val light = IrRemoteDevice(UUID.randomUUID().toString(), "スイング試験の別照明", "照明", listOf(lookalike.copy(id = UUID.randomUUID().toString())))
        val f = Fixture(context, store, baseline, ac, light, swing)
        val capabilities = PhoneInfraredSender(context).capabilities()
        assertTrue("この試験端末は38kHzで送信できません。", capabilities.hasEmitter && capabilities.problem == null && capabilities.carrierRangesHz.any { 38_000 in it })
        val ids = setOf(ac.id, light.id)
        var primaryFailure: Throwable? = null
        try {
            store.save(baseline + ac + light, expected = baseline)
            check(preferences.edit().putString(SELECTION_KEY, ac.id).commit())
            test(f)
            stateBaseline.forEach { (key, value) -> assertEquals(value, statePreferences.all[key]) }
        } catch (error: Throwable) { primaryFailure = error; throw error }
        finally {
            val cleanups = listOf<() -> Unit>(
                { f.sender.gate.get()?.countDown(); f.finish(); waitUntil("模擬送信が止まりません。") { f.sender.running.get() == 0 } },
                { val current = store.load(); val remaining = current.filterNot { it.id in ids }; if (current != remaining) store.save(remaining, expected = current) },
                { if (preferences.getString(SELECTION_KEY, null) in ids) {
                    val editor = preferences.edit(); if (hadSelection) editor.putString(SELECTION_KEY, selection) else editor.remove(SELECTION_KEY)
                    check(editor.commit())
                } },
                { val editor = statePreferences.edit(); ids.forEach { editor.remove(it) }; check(editor.commit()); assertEquals(stateBaseline, statePreferences.all) },
            )
            var cleanupFailure: Throwable? = null
            cleanups.forEach { cleanup -> runCatching(cleanup).exceptionOrNull()?.let {
                if (cleanupFailure == null) cleanupFailure = it else cleanupFailure?.addSuppressed(it)
            } }
            cleanupFailure?.let { if (primaryFailure == null) throw it else primaryFailure?.addSuppressed(it) }
        }
    }

    private fun assign(activity: Activity, action: IrRemoteAction) {
        openDeviceSettings(activity)
        onMain {
            val choice = views(activity.window.decorView).filterIsInstance<Spinner>().single { it.contentDescription?.toString() == "学習したスイング" }
            choice.setSelection((0 until choice.count).single { choice.getItemAtPosition(it).toString().contains(action.name) })
        }
        instrumentation.waitForIdleSync()
        onMain { button(activity, "スイングに割り当てる").let { assertTrue(it.isShown && it.isEnabled); it.performClick() } }
        instrumentation.waitForIdleSync()
    }
    private fun openDeviceSettings(activity: Activity) {
        onMain {
            if (!button(activity, "スイングに割り当てる").isShown) {
                val toggle = views(activity.window.decorView).filterIsInstance<Button>()
                    .single { it.tag == "remote-device-settings-toggle" }
                assertTrue(toggle.isShown && toggle.isEnabled)
                assertTrue(toggle.performClick())
            }
        }
        instrumentation.waitForIdleSync()
    }
    private fun selectActionMenuItem(activity: Activity, actionId: String, label: String) {
        onMain {
            val anchor = views(activity.window.decorView).filterIsInstance<Button>()
                .single { it.tag == "remote-action-menu:$actionId" }
            assertTrue(anchor.isShown && anchor.isEnabled)
            anchor.requestRectangleOnScreen(android.graphics.Rect(0, 0, anchor.width, anchor.height), true)
            assertTrue(anchor.performClick())
        }
        instrumentation.waitForIdleSync()
        onMain {
            val menu = popupViews(activity).filterIsInstance<ListView>().single { list ->
                list.isShown && (0 until list.count).any { list.getItemAtPosition(it).toString() == label }
            }
            val position = (0 until menu.count).single { menu.getItemAtPosition(it).toString() == label }
            val child = checkNotNull(menu.getChildAt(position - menu.firstVisiblePosition))
            assertTrue(menu.performItemClick(child, position, menu.adapter.getItemId(position)))
        }
        instrumentation.waitForIdleSync()
    }
    private fun select(activity: Activity, device: IrRemoteDevice) {
        onMain { val choice = views(activity.window.decorView).filterIsInstance<Spinner>().single { it.contentDescription?.toString() == "操作する機器" }
            choice.setSelection((0 until choice.count).single { choice.getItemAtPosition(it).toString() == "${device.name}（${device.category}）" }) }
        instrumentation.waitForIdleSync()
        waitUntil("機器の選択が変わりません。") { onMain { views(activity.window.decorView).filterIsInstance<Spinner>().single {
            it.contentDescription?.toString() == "操作する機器"
        }.selectedItem.toString() == "${device.name}（${device.category}）" } }
    }
    private fun dispatch(control: View, down: Long, action: Int) {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, control.width / 2f, control.height / 2f, 0)
        try { control.dispatchTouchEvent(event) } finally { event.recycle() }
    }
    private fun screenshot(activity: Activity) {
        onMain {
            val lcd = views(activity.window.decorView).single { it.tag == "ac-settings-display" }
            val body = lcd.parent as View
            val scroll = views(activity.window.decorView).filterIsInstance<ScrollView>().single()
            val position = IntArray(2).also(body::getLocationInWindow); val top = IntArray(2).also(scroll::getLocationInWindow)
            scroll.scrollTo(0, (scroll.scrollY + position[1] - top[1] - 8 * activity.resources.displayMetrics.density.toInt()).coerceAtLeast(0))
        }
        instrumentation.waitForIdleSync(); SystemClock.sleep(100)
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try { File(instrumentation.targetContext.getExternalFilesDir(null), "toshiba-ac-swing-layout.png").outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        } } finally { bitmap.recycle() }
    }
    private fun bounds(view: View) = onMain { val position = IntArray(2).also(view::getLocationInWindow); listOf(position[0], position[1], view.width, view.height) }
    private fun key(activity: Activity, id: String) = views(activity.window.decorView).filterIsInstance<Button>().single { it.tag == "ac-operation:$id" }
    private fun openAcDetails(activity: Activity) = onMain {
        assertTrue(views(activity.window.decorView).single { it.tag == "ac-operation-warning" }.isShown)
        val details = views(activity.window.decorView).single { it.tag == "ac-details-panel" }
        if (!details.isShown) views(activity.window.decorView).filterIsInstance<Button>().single { it.tag == "ac-details-toggle" }.performClick()
    }
    private fun swingProblem(activity: Activity) = views(activity.window.decorView).filterIsInstance<TextView>().single { it.tag == "ac-swing-problem" }
    private fun button(activity: Activity, label: String) = views(activity.window.decorView).filterIsInstance<Button>().single { it.text.toString() == label }
    private fun popupViews(activity: Activity) = (WindowInspector.getGlobalWindowViews() + activity.window.decorView).flatMap(::views).distinct()
    private fun views(root: View): List<View> = listOf(root) + if (root is ViewGroup) (0 until root.childCount).flatMap { views(root.getChildAt(it)) } else emptyList()
    private fun waitUntil(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 6_000
        while (!condition()) { if (SystemClock.elapsedRealtime() >= deadline) fail(message); SystemClock.sleep(15) }
    }
    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return checkNotNull(result).getOrThrow()
    }
    private companion object { const val SELECTION_KEY = "selected_device_id" }
}
