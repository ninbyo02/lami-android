package io.github.ninbyo02.remotest

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.Button
import android.widget.Spinner
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.InfraredRemotesActivity
import io.github.ninbyo02.lami.infrared.IrPlaybackMode
import io.github.ninbyo02.lami.infrared.IrRemoteAction
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import io.github.ninbyo02.lami.infrared.IrSignalSource
import io.github.ninbyo02.lami.infrared.PanasonicLightingOperation
import io.github.ninbyo02.lami.infrared.PhoneInfraredSender
import io.github.ninbyo02.lami.infrared.panasonicLightingSignal
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Touch and lifecycle tests with a fake transmitter installed before any control is operated.
 * Both normal clicks and held repeats use the same private transmitter seam. No infrared is emitted.
 */
@RunWith(AndroidJUnit4::class)
class InfraredHoldInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun heldBrightnessRepeatsAndReleaseDoesNotGenerateAnotherClick() = withFixture { fixture ->
        val activity = fixture.open()
        val bright = onMain { sendButton(activity, fixture.bright) }
        val dim = onMain { sendButton(activity, fixture.dim) }
        val full = onMain { sendButton(activity, fixture.full) }
        val learned = onMain { sendButton(activity, fixture.learnedLookalike) }
        onMain {
            assertTrue("生成した明るいボタンに長押し操作がありません。", bright.isLongClickable)
            assertTrue("生成した暗いボタンに長押し操作がありません。", dim.isLongClickable)
            assertFalse("全灯へ連続送信が追加されています。", full.isLongClickable)
            assertFalse("学習波形に推測で連続操作が追加されています。", learned.isLongClickable)
        }

        val gesture = startHold(activity, bright, fixture, requiredFrames = 3)
        onMain {
            assertTrue("押しているボタンが無効になり、指を離しても停止できなくなります。", bright.isEnabled)
            assertFalse("連続操作中に別の送信ボタンを操作できます。", full.isEnabled)
            assertFalse("連続操作中に機器を切り替えられます。", deviceSpinner(activity).isEnabled)
            // performClick bypasses the framework enabled check; the request guard must still
            // prevent a second command entering the transmitter while another control is held.
            full.performClick()
        }
        assertTrue(fixture.transmitter.snapshot().all { it.signal == fixture.bright.signal })
        val holdThread = fixture.transmitter.snapshot().first().threadId
        release(bright, gesture)
        assertStops(fixture)
        assertTrue("長押し解除が通常クリックの余分な送信を起こしました。",
            fixture.transmitter.snapshot().all { it.threadId == holdThread })
        assertCadenceAndSerialization(fixture.transmitter.snapshot())

        waitUntil("連続操作停止後も通常操作が無効です。") { onMain { dim.isEnabled && deviceSpinner(activity).isEnabled } }
        val beforeTap = fixture.transmitter.snapshot().size
        shortTap(dim)
        waitUntil("暗いの短押しが1回送信されませんでした。") { fixture.transmitter.snapshot().size > beforeTap }
        SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 150)
        assertEquals("短押しで連続送信、または余分な送信が起きました。", beforeTap + 1,
            fixture.transmitter.snapshot().size)
        assertEquals(fixture.dim.signal, fixture.transmitter.snapshot().last().signal)
        assertEquals("通常送信と連続送信が同時に実行されました。", 1, fixture.transmitter.maxConcurrent.get())

        waitUntil("通常操作の終了を待てませんでした。") { onMain { full.isEnabled } }
        val beforeFull = fixture.transmitter.snapshot().size
        val down = touchDown(full)
        SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 150)
        assertEquals("全灯が指を離す前に反復送信されました。", beforeFull, fixture.transmitter.snapshot().size)
        release(full, down)
        waitUntil("全灯の操作が送信されませんでした。") { fixture.transmitter.snapshot().size > beforeFull }
        SystemClock.sleep(250)
        assertEquals("全灯が連続送信されました。", beforeFull + 1, fixture.transmitter.snapshot().size)
        assertEquals(fixture.full.signal, fixture.transmitter.snapshot().last().signal)
        fixture.assertSavedDataUnchanged()
    }

    @Test
    fun cancellationLeavingBoundsExtraPointerAndFocusLossStopRepeats() = withFixture { fixture ->
        val activity = fixture.open()
        var bright = onMain { sendButton(activity, fixture.bright) }
        var down = startHold(activity, bright, fixture, requiredFrames = 2)
        dispatch(bright, down, MotionEvent.ACTION_CANCEL)
        assertStops(fixture)

        val dim = onMain { sendButton(activity, fixture.dim) }
        waitUntil("キャンセル後の操作が有効になりません。") { onMain { dim.isEnabled } }
        down = startHold(activity, dim, fixture, requiredFrames = 2)
        dispatch(dim, down, MotionEvent.ACTION_MOVE, x = -100f, y = -100f)
        dispatch(dim, down, MotionEvent.ACTION_UP, x = -100f, y = -100f)
        assertStops(fixture)

        bright = onMain { sendButton(activity, fixture.bright) }
        waitUntil("範囲外への移動後の操作が有効になりません。") { onMain { bright.isEnabled } }
        down = startHold(activity, bright, fixture, requiredFrames = 2)
        secondPointer(bright, down)
        dispatch(bright, down, MotionEvent.ACTION_CANCEL)
        assertStops(fixture)

        waitUntil("複数指キャンセル後の操作が有効になりません。") { onMain { bright.isEnabled } }
        down = startHold(activity, bright, fixture, requiredFrames = 2)
        onMain { activity.onWindowFocusChanged(false) }
        dispatch(bright, down, MotionEvent.ACTION_CANCEL)
        assertStops(fixture)
        onMain { activity.onWindowFocusChanged(true) }
        val afterFocus = fixture.transmitter.snapshot().size
        SystemClock.sleep(250)
        assertEquals("フォーカス復帰だけで送信が再開しました。", afterFocus, fixture.transmitter.snapshot().size)
        assertEquals(1, fixture.transmitter.maxConcurrent.get())
        fixture.assertSavedDataUnchanged()
    }

    @Test
    fun changingDeviceOrLeavingActivityStopsHeldTransmission() = withFixture { fixture ->
        val activity = fixture.open()
        var bright = onMain { sendButton(activity, fixture.bright) }
        startHold(activity, bright, fixture, requiredFrames = 2)
        onMain {
            // Simulate a programmatic selection callback even while the UI spinner is disabled.
            val spinner = deviceSpinner(activity)
            spinner.setSelection((0 until spinner.count).single {
                spinner.getItemAtPosition(it).toString() == "${fixture.television.name}（テレビ）"
            })
        }
        instrumentation.waitForIdleSync()
        assertStops(fixture)
        onMain {
            assertFalse("選択変更後に前の照明のボタンが残っています。", sendButtons(activity).any {
                it.text.toString() == fixture.bright.name || it.text.toString() == fixture.dim.name
            })
            assertFalse("TV電源へ推測で連続送信が追加されています。", sendButton(activity, fixture.tvPower).isLongClickable)
            val spinner = deviceSpinner(activity)
            spinner.setSelection((0 until spinner.count).single {
                spinner.getItemAtPosition(it).toString() == "${fixture.lighting.name}（照明）"
            })
        }
        instrumentation.waitForIdleSync()
        bright = onMain { sendButton(activity, fixture.bright) }
        waitUntil("機器を戻しても操作が有効になりません。") { onMain { bright.isEnabled } }
        startHold(activity, bright, fixture, requiredFrames = 2)
        fixture.finish()
        assertStops(fixture)
        assertEquals(1, fixture.transmitter.maxConcurrent.get())
        fixture.assertSavedDataUnchanged()
    }

    @Test
    fun failedHeldFrameReleasesBusyStateAndNeverRetriesAutomatically() = withFixture { fixture ->
        val activity = fixture.open()
        val bright = onMain { sendButton(activity, fixture.bright) }
        val dim = onMain { sendButton(activity, fixture.dim) }
        val failureMessage = "テスト用の連続送信失敗 ${UUID.randomUUID()}"
        fixture.transmitter.failNext.set(java.io.IOException(failureMessage))
        val down = touchDown(bright)
        waitUntil("連続送信の失敗が操作画面に表示されませんでした。") {
            onMain {
                views(activity.window.decorView).filterIsInstance<TextView>().any {
                    it.text.toString().contains(failureMessage)
                } && deviceSpinner(activity).isEnabled && dim.isEnabled
            }
        }
        assertEquals("失敗したフレームを自動再送しています。", 1, fixture.transmitter.snapshot().size)
        assertEquals(fixture.bright.signal, fixture.transmitter.snapshot().single().signal)
        release(bright, down)
        assertStops(fixture)
        assertEquals("失敗後の指離しで余分な送信が起きました。", 1, fixture.transmitter.snapshot().size)

        // The failed hold must not leave the global busy flag or held-button identity behind.
        shortTap(dim)
        waitUntil("失敗後に通常の送信操作へ戻れませんでした。") { fixture.transmitter.snapshot().size == 2 }
        SystemClock.sleep(250)
        assertEquals(2, fixture.transmitter.snapshot().size)
        assertEquals(fixture.dim.signal, fixture.transmitter.snapshot().last().signal)
        assertEquals("失敗後の送信が重なりました。", 1, fixture.transmitter.maxConcurrent.get())
        fixture.assertSavedDataUnchanged()
    }

    private inner class Fixture(
        val store: InfraredRemoteStore,
        val baseline: List<IrRemoteDevice>,
        val lighting: IrRemoteDevice,
        val television: IrRemoteDevice,
        val bright: IrRemoteAction,
        val dim: IrRemoteAction,
        val full: IrRemoteAction,
        val learnedLookalike: IrRemoteAction,
        val tvPower: IrRemoteAction,
    ) {
        val transmitter = FakeTransmitter()
        var activity: InfraredRemotesActivity? = null
        fun open(): InfraredRemotesActivity {
            val opened = instrumentation.startActivitySync(
                InfraredRemotesActivity.operationIntent(instrumentation.targetContext)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            ) as InfraredRemotesActivity
            activity = opened
            // A shared private I/O function keeps the complete UI path testable without a public
            // production hook, and also intercepts any erroneous click following a long press.
            onMain {
                val field = InfraredRemotesActivity::class.java.getDeclaredField("transmitSignal")
                field.isAccessible = true
                val fake: (RemoSignal) -> Unit = { transmitter.send(it) }
                field.set(opened, fake)
            }
            instrumentation.waitForIdleSync()
            waitUntil("操作画面のフォーカスが得られませんでした。") { onMain { opened.hasWindowFocus() } }
            return opened
        }
        fun finish() {
            activity?.let { current -> onMain { current.finish() } }
            activity = null
            instrumentation.waitForIdleSync()
        }
        fun assertSavedDataUnchanged() {
            val current = store.load()
            (baseline + listOf(lighting, television)).forEach { prior ->
                assertEquals("操作だけで登録データが変更されました。", prior, current.single { it.id == prior.id })
            }
        }
    }

    private class Emission(val signal: RemoSignal, val startedAt: Long, val threadId: Long) {
        val completedAt = AtomicLong(0)
    }

    private class FakeTransmitter {
        private val emissions = mutableListOf<Emission>()
        private val concurrent = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val failNext = AtomicReference<Throwable?>(null)
        fun send(signal: RemoSignal) {
            val simultaneous = concurrent.incrementAndGet()
            maxConcurrent.updateAndGet { maxOf(it, simultaneous) }
            val emission = Emission(signal.copy(data = signal.data.toList()), SystemClock.elapsedRealtime(),
                Thread.currentThread().id)
            synchronized(emissions) { emissions.add(emission) }
            try {
                // Model a synchronous emitter that takes time to finish a frame.
                SystemClock.sleep(30)
                failNext.getAndSet(null)?.let { throw it }
            } finally {
                emission.completedAt.set(SystemClock.elapsedRealtime())
                concurrent.decrementAndGet()
            }
        }
        fun snapshot(): List<Emission> = synchronized(emissions) { emissions.toList() }
    }

    private fun withFixture(test: (Fixture) -> Unit) {
        val target = instrumentation.targetContext
        val preferences = target.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val store = InfraredRemoteStore(preferences)
        val hadSelection = preferences.contains(SELECTION_KEY)
        val originalSelection = preferences.getString(SELECTION_KEY, null)
        val marker = UUID.randomUUID().toString()
        fun compatible(name: String, operation: PanasonicLightingOperation) = IrRemoteAction(
            UUID.randomUUID().toString(), "$name $marker", panasonicLightingSignal(operation, 1, 38),
            IrPlaybackMode.ORIGINAL, signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE,
        )
        val bright = compatible("明るい", PanasonicLightingOperation.BRIGHTER)
        val dim = compatible("暗い", PanasonicLightingOperation.DIMMER)
        val full = compatible("全灯", PanasonicLightingOperation.FULL_ON)
        val learnedLookalike = bright.copy(id = UUID.randomUUID().toString(), name = "学習した明るい $marker",
            signalSource = IrSignalSource.LEARNED)
        val tvPower = IrRemoteAction(UUID.randomUUID().toString(), "TV電源 $marker",
            RemoSignal("us", 38, listOf(9000, 4500, 560, 560, 560, 1690, 560)))
        val lighting = IrRemoteDevice(UUID.randomUUID().toString(), "長押しテスト照明 $marker", "照明",
            listOf(bright, dim, full, learnedLookalike))
        val television = IrRemoteDevice(UUID.randomUUID().toString(), "長押しテストTV $marker", "テレビ", listOf(tvPower))
        val fixtures = listOf(lighting, television)
        val fixtureIds = fixtures.mapTo(HashSet()) { it.id }
        val baseline = store.load()
        val capabilities = PhoneInfraredSender(target).capabilities()
        assertTrue("この端末で38 kHzのUI入力を検証できません。", capabilities.hasEmitter &&
            capabilities.problem == null && capabilities.carrierRangesHz.any { 38_000 in it })
        val fixture = Fixture(store, baseline, lighting, television, bright, dim, full, learnedLookalike, tvPower)
        var primaryFailure: Throwable? = null
        try {
            store.save(baseline + fixtures, expected = baseline)
            check(preferences.edit().putString(SELECTION_KEY, lighting.id).commit())
            test(fixture)
        } catch (error: Throwable) {
            primaryFailure = error
            throw error
        } finally {
            val cleanup = listOf<() -> Unit>(
                { fixture.finish() },
                {
                    val current = store.load()
                    val remaining = current.filterNot { it.id in fixtureIds }
                    if (remaining.size != current.size) store.save(remaining, expected = current)
                },
                {
                    if (preferences.getString(SELECTION_KEY, null) in fixtureIds) {
                        val editor = preferences.edit()
                        if (hadSelection) editor.putString(SELECTION_KEY, originalSelection) else editor.remove(SELECTION_KEY)
                        check(editor.commit()) { "機器の選択を復元できませんでした。" }
                    }
                },
            )
            var cleanupFailure: Throwable? = null
            cleanup.forEach { action ->
                runCatching(action).exceptionOrNull()?.let { error ->
                    if (cleanupFailure == null) cleanupFailure = error else cleanupFailure!!.addSuppressed(error)
                }
            }
            cleanupFailure?.let { error -> if (primaryFailure == null) throw error else primaryFailure!!.addSuppressed(error) }
        }
    }

    private fun startHold(activity: Activity, button: Button, fixture: Fixture, requiredFrames: Int): Long {
        waitUntil("前の操作が終了しませんでした。") { onMain { button.isEnabled && deviceSpinner(activity).isEnabled } }
        val before = fixture.transmitter.snapshot().size
        val down = touchDown(button)
        waitUntil("長押ししても連続送信が始まりませんでした。") {
            fixture.transmitter.snapshot().size >= before + requiredFrames
        }
        return down
    }

    private fun touchDown(button: Button): Long = onMain {
        assertTrue(button.isEnabled)
        button.requestRectangleOnScreen(Rect(0, 0, button.width, button.height), true)
        val down = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, button.width / 2f, button.height / 2f, 0)
        try { assertTrue("ボタンがタッチ開始を処理しませんでした。", button.dispatchTouchEvent(event)) }
        finally { event.recycle() }
        down
    }

    private fun shortTap(button: Button) {
        onMain {
            val down = touchDown(button)
            dispatch(button, down, MotionEvent.ACTION_UP)
        }
        instrumentation.waitForIdleSync()
    }

    private fun release(button: Button, down: Long) {
        dispatch(button, down, MotionEvent.ACTION_UP)
        instrumentation.waitForIdleSync()
    }

    private fun dispatch(button: Button, down: Long, action: Int, x: Float? = null, y: Float? = null) = onMain {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
            x ?: button.width / 2f, y ?: button.height / 2f, 0)
        try { button.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    private fun secondPointer(button: Button, down: Long) = onMain {
        val properties = Array(2) { index -> MotionEvent.PointerProperties().apply {
            id = index
            toolType = MotionEvent.TOOL_TYPE_FINGER
        } }
        val coordinates = Array(2) { index -> MotionEvent.PointerCoords().apply {
            x = button.width / 2f + index
            y = button.height / 2f + index
            pressure = 1f
            size = 1f
        } }
        val action = MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, 2, properties, coordinates,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        try { button.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    private fun assertStops(fixture: Fixture) {
        // An already accepted synchronous frame may finish, but no future repeat may be queued.
        SystemClock.sleep(180)
        instrumentation.waitForIdleSync()
        val settled = fixture.transmitter.snapshot().size
        SystemClock.sleep(300)
        instrumentation.waitForIdleSync()
        assertEquals("停止後も連続送信が続いています。", settled, fixture.transmitter.snapshot().size)
    }

    private fun assertCadenceAndSerialization(emissions: List<Emission>) {
        emissions.zipWithNext().forEach { (previous, next) ->
            val end = previous.completedAt.get()
            assertTrue("送信フレームが終了していません。", end > 0)
            assertTrue("送信完了からのOFF間隔が短すぎます。", next.startedAt - end >= 90)
        }
    }

    private fun sendButton(activity: Activity, action: IrRemoteAction) = sendButtons(activity)
        .single { it.text.toString() == action.name }

    private fun sendButtons(activity: Activity) = views(activity.window.decorView)
        .filterIsInstance<Button>().filter { it.contentDescription?.toString()?.endsWith("をスマホから送信") == true }

    private fun deviceSpinner(activity: Activity) = views(activity.window.decorView)
        .filterIsInstance<Spinner>().single { it.contentDescription?.toString() == "操作する機器" }

    private fun waitUntil(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 6_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            SystemClock.sleep(20)
        }
        error(message)
    }

    private fun views(root: View): List<View> = buildList {
        add(root)
        if (root is ViewGroup) repeat(root.childCount) { addAll(views(root.getChildAt(it))) }
    }

    private fun <T> onMain(action: () -> T): T {
        // Helpers are also used inside one combined DOWN/UP dispatch to keep short taps short.
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return action()
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(action) }
        return checkNotNull(result).getOrThrow()
    }

    private companion object { const val SELECTION_KEY = "selected_device_id" }
}
