package io.github.ninbyo02.remotest

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.Button
import android.widget.Spinner
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.InfraredRemotesActivity
import io.github.ninbyo02.lami.infrared.IrPlaybackMode
import io.github.ninbyo02.lami.infrared.IrRemoteAction
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import io.github.ninbyo02.lami.infrared.IrSignalSource
import io.github.ninbyo02.lami.infrared.PhoneInfraredSender
import io.github.ninbyo02.lami.infrared.SONY_TV_OPERATIONS
import io.github.ninbyo02.lami.infrared.SonyTvOperation
import io.github.ninbyo02.lami.infrared.sonyTvSignal
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Model-layout gestures with a blocking fake transmitter; no test emits physical infrared. */
@RunWith(AndroidJUnit4::class)
class SonyRemoteHoldInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun modelVolumeHoldStartsWithThreeFramesThenRepeatsSinglePeriodsWithoutAReleaseClick() = withFixture { fixture ->
        val activity = fixture.open()
        val volume = onMain { sendButton(activity, fixture.television, fixture.action(SonyTvOperation.VOLUME_UP)) }
        val channel = onMain { sendButton(activity, fixture.television, fixture.action(SonyTvOperation.CHANNEL_DOWN)) }
        onMain {
            eligibleOperations.forEach { operation ->
                assertTrue("$operation のモデルボタンを長押しできません。",
                    sendButton(activity, fixture.television, fixture.action(operation)).isLongClickable)
            }
            listOf(SonyTvOperation.POWER, SonyTvOperation.CONFIRM, SonyTvOperation.NETFLIX).forEach { operation ->
                assertFalse("$operation が連続操作になっています。",
                    sendButton(activity, fixture.television, fixture.action(operation)).isLongClickable)
            }
            assertFalse("学習した同じコードに推測で長押しが追加されています。",
                sendButton(activity, fixture.television, fixture.learnedLookalike).isLongClickable)
        }

        val down = startHold(activity, volume, fixture, requiredCalls = 4)
        onMain {
            assertTrue("押しているボタンが途中で無効になりました。", volume.isEnabled)
            assertFalse("長押し中に別キーを送信できます。", channel.isEnabled)
            assertFalse("長押し中に機器を切り替えられます。", deviceSpinner(activity).isEnabled)
            // A direct click bypasses Button's enabled guard; the Activity must still serialize it.
            channel.performClick()
        }
        release(volume, down)
        assertStops(fixture)
        val held = fixture.transmitter.snapshot()
        val initial = sonyTvSignal(SonyTvOperation.VOLUME_UP)
        val singlePeriod = initial.copy(data = initial.data.take(initial.data.size / 3))
        assertTrue(held.size >= 4)
        assertEquals(initial, held.first().signal)
        assertTrue("長押しの後続が3フレームずつ、または別キーで送られました。",
            held.drop(1).all { it.signal == singlePeriod })
        assertEquals("指を離した際に通常クリックが余分に送られました。", 1,
            held.map { it.threadId }.distinct().size)
        assertCadenceAndSerialization(held, fixture.transmitter)

        waitUntil("連続操作後も通常操作が無効です。") { onMain { channel.isEnabled } }
        val count = fixture.transmitter.snapshot().size
        shortTap(channel)
        waitUntil("チャンネルの短押しが送られませんでした。") { fixture.transmitter.snapshot().size > count }
        assertStops(fixture)
        assertEquals("短押しで連続操作が起きました。", count + 1, fixture.transmitter.snapshot().size)
        assertEquals(sonyTvSignal(SonyTvOperation.CHANNEL_DOWN), fixture.transmitter.snapshot().last().signal)
        assertEquals(1, fixture.transmitter.maxConcurrent.get())
        fixture.assertSavedDataUnchanged()
    }

    @Test
    fun directionHoldsStopOnCancellationLeavingBoundsAndWindowFocusLoss() = withFixture { fixture ->
        val activity = fixture.open()
        val up = onMain { sendButton(activity, fixture.television, fixture.action(SonyTvOperation.UP)) }
        var downTime = startHold(activity, up, fixture, requiredCalls = 3)
        dispatch(up, downTime, MotionEvent.ACTION_CANCEL)
        assertStops(fixture)

        val down = onMain { sendButton(activity, fixture.television, fixture.action(SonyTvOperation.DOWN)) }
        downTime = startHold(activity, down, fixture, requiredCalls = 3)
        dispatch(down, downTime, MotionEvent.ACTION_MOVE, -100f, -100f)
        dispatch(down, downTime, MotionEvent.ACTION_UP, -100f, -100f)
        assertStops(fixture)

        val left = onMain { sendButton(activity, fixture.television, fixture.action(SonyTvOperation.LEFT)) }
        downTime = startHold(activity, left, fixture, requiredCalls = 3)
        onMain { activity.onWindowFocusChanged(false) }
        dispatch(left, downTime, MotionEvent.ACTION_CANCEL)
        assertStops(fixture)
        val stoppedCount = fixture.transmitter.snapshot().size
        onMain { activity.onWindowFocusChanged(true) }
        SystemClock.sleep(250)
        assertEquals("フォーカス復帰だけで送信が再開しました。", stoppedCount, fixture.transmitter.snapshot().size)
        assertEquals(1, fixture.transmitter.maxConcurrent.get())
        fixture.assertSavedDataUnchanged()
    }

    @Test
    fun selectingAnotherDeviceAndFinishingStopHoldsWhileLearnedAndPowerStaySingleSend() = withFixture { fixture ->
        val activity = fixture.open()
        val power = onMain { sendButton(activity, fixture.television, fixture.action(SonyTvOperation.POWER)) }
        val beforePower = fixture.transmitter.snapshot().size
        var down = touchDown(power)
        SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 150)
        assertEquals("電源が指を離す前に反復送信されました。", beforePower, fixture.transmitter.snapshot().size)
        release(power, down)
        waitUntil("電源の通常送信がありません。") { fixture.transmitter.snapshot().size > beforePower }
        assertStops(fixture)
        assertEquals(beforePower + 1, fixture.transmitter.snapshot().size)

        val learned = onMain { sendButton(activity, fixture.television, fixture.learnedLookalike) }
        val beforeLearned = fixture.transmitter.snapshot().size
        down = touchDown(learned)
        SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 150)
        assertEquals("学習キーが指を離す前に反復送信されました。", beforeLearned, fixture.transmitter.snapshot().size)
        release(learned, down)
        waitUntil("学習キーの通常送信がありません。") { fixture.transmitter.snapshot().size > beforeLearned }
        assertStops(fixture)
        assertEquals(beforeLearned + 1, fixture.transmitter.snapshot().size)

        var right = onMain { sendButton(activity, fixture.television, fixture.action(SonyTvOperation.RIGHT)) }
        startHold(activity, right, fixture, requiredCalls = 3)
        selectDevice(activity, fixture.lighting)
        assertStops(fixture)
        onMain {
            assertTrue("機器変更後にTVのボタンが残っています。", sendButtons(activity).all {
                it.contentDescription.toString().startsWith(fixture.lighting.name + "の")
            })
        }
        selectDevice(activity, fixture.television)
        right = onMain { sendButton(activity, fixture.television, fixture.action(SonyTvOperation.RIGHT)) }
        startHold(activity, right, fixture, requiredCalls = 3)
        fixture.finish()
        assertStops(fixture)
        assertEquals(1, fixture.transmitter.maxConcurrent.get())
        fixture.assertSavedDataUnchanged()
    }

    private inner class Fixture(
        val store: InfraredRemoteStore,
        val baseline: List<IrRemoteDevice>,
        val television: IrRemoteDevice,
        val lighting: IrRemoteDevice,
        val actions: Map<SonyTvOperation, IrRemoteAction>,
        val learnedLookalike: IrRemoteAction,
    ) {
        val transmitter = FakeTransmitter()
        private var activity: InfraredRemotesActivity? = null
        fun action(operation: SonyTvOperation) = checkNotNull(actions[operation])
        fun open(): InfraredRemotesActivity {
            val opened = instrumentation.startActivitySync(
                InfraredRemotesActivity.operationIntent(instrumentation.targetContext)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            ) as InfraredRemotesActivity
            activity = opened
            onMain {
                InfraredRemotesActivity::class.java.getDeclaredField("transmitSignal").apply {
                    isAccessible = true
                    val fake: (RemoSignal) -> Unit = { transmitter.send(it) }
                    set(opened, fake)
                }
            }
            instrumentation.waitForIdleSync()
            waitUntil("TV操作画面のフォーカスが得られませんでした。") { onMain { opened.hasWindowFocus() } }
            return opened
        }
        fun finish() {
            activity?.let { current -> onMain { current.finish() } }
            activity = null
            instrumentation.waitForIdleSync()
        }
        fun assertSavedDataUnchanged() {
            val current = store.load()
            (baseline + television + lighting).forEach { prior ->
                assertEquals("操作だけで保存データが変わりました。", prior, current.single { it.id == prior.id })
            }
        }
    }

    private class Emission(val signal: RemoSignal, val startedAt: Long, val threadId: Long) {
        val completedAt = AtomicLong(0L)
    }

    private class FakeTransmitter {
        private val emissions = mutableListOf<Emission>()
        val concurrent = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        fun send(signal: RemoSignal) {
            val simultaneous = concurrent.incrementAndGet()
            maxConcurrent.updateAndGet { maxOf(it, simultaneous) }
            val emission = Emission(signal.copy(data = signal.data.toList()), SystemClock.elapsedRealtime(),
                Thread.currentThread().id)
            synchronized(emissions) { emissions.add(emission) }
            try {
                // The real API blocks for the supplied pattern. Model its entire trailing OFF gap.
                SystemClock.sleep(signal.data.sumOf { it.toLong() } / 1_000)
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
        val actions = SONY_TV_OPERATIONS.associateWith { operation ->
            IrRemoteAction(UUID.randomUUID().toString(), "${operation.displayName} $marker",
                sonyTvSignal(operation).let { if (operation == SonyTvOperation.POWER) it.copy(freq = 39) else it },
                if (operation == SonyTvOperation.POWER) IrPlaybackMode.SHORT_PRESS else IrPlaybackMode.ORIGINAL,
                signalSource = if (operation == SonyTvOperation.POWER) IrSignalSource.LEARNED else IrSignalSource.SONY_TV_COMPATIBLE)
        }
        val learnedLookalike = checkNotNull(actions[SonyTvOperation.VOLUME_UP]).copy(
            id = UUID.randomUUID().toString(), name = "追加の学習音量 $marker", signalSource = IrSignalSource.LEARNED,
            playbackMode = IrPlaybackMode.SHORT_PRESS)
        val television = IrRemoteDevice(UUID.randomUUID().toString(), "長押しモデルTV $marker", "テレビ",
            actions.values.toList() + learnedLookalike, remoteModelId = "sony-rmf-tx400j")
        val lighting = IrRemoteDevice(UUID.randomUUID().toString(), "別の照明 $marker", "照明",
            listOf(IrRemoteAction(UUID.randomUUID().toString(), "照明だけのボタン $marker",
                RemoSignal("us", 38, listOf(9000, 4500, 560, 560, 560, 1690, 560)))))
        val fixtureIds = setOf(television.id, lighting.id)
        val baseline = store.load()
        val capabilities = PhoneInfraredSender(target).capabilities()
        assertTrue("この端末で40 kHzのTV操作を検証できません。", capabilities.hasEmitter &&
            capabilities.problem == null && capabilities.carrierRangesHz.any { 40_000 in it })
        val fixture = Fixture(store, baseline, television, lighting, actions, learnedLookalike)
        var primaryFailure: Throwable? = null
        try {
            store.save(baseline + listOf(television, lighting), expected = baseline)
            check(preferences.edit().putString(SELECTION_KEY, television.id).commit())
            test(fixture)
        } catch (error: Throwable) {
            primaryFailure = error
            throw error
        } finally {
            val cleanup = listOf<() -> Unit>(
                { fixture.finish() },
                { assertStops(fixture) },
                {
                    // Delete only this test's UUID fixtures from the latest document.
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
            cleanup.forEach { action -> runCatching(action).exceptionOrNull()?.let { error ->
                if (cleanupFailure == null) cleanupFailure = error else cleanupFailure!!.addSuppressed(error)
            } }
            cleanupFailure?.let { error -> if (primaryFailure == null) throw error else primaryFailure!!.addSuppressed(error) }
        }
    }

    private fun startHold(activity: Activity, button: Button, fixture: Fixture, requiredCalls: Int): Long {
        waitUntil("前のTV操作が終わりませんでした。") { onMain { button.isEnabled && deviceSpinner(activity).isEnabled } }
        val before = fixture.transmitter.snapshot().size
        val down = touchDown(button)
        waitUntil("TVの長押しで連続送信が始まりませんでした。") {
            fixture.transmitter.snapshot().size >= before + requiredCalls
        }
        return down
    }

    private fun touchDown(button: Button): Long = onMain {
        assertTrue(button.isEnabled)
        assertTrue("モデルボタンのタッチ領域がありません。", button.width > 0 && button.height > 0)
        button.requestRectangleOnScreen(Rect(0, 0, button.width, button.height), true)
        val down = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, button.width / 2f, button.height / 2f, 0)
        try { assertTrue("モデルボタンがタッチ開始を処理しませんでした。", button.dispatchTouchEvent(event)) }
        finally { event.recycle() }
        down
    }

    private fun shortTap(button: Button) = onMain {
        val down = touchDown(button)
        dispatch(button, down, MotionEvent.ACTION_UP)
    }

    private fun release(button: Button, down: Long) {
        dispatch(button, down, MotionEvent.ACTION_UP)
        instrumentation.waitForIdleSync()
    }

    private fun dispatch(button: Button, down: Long, action: Int, x: Float = button.width / 2f,
        y: Float = button.height / 2f) = onMain {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
        try { button.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    private fun selectDevice(activity: Activity, device: IrRemoteDevice) {
        onMain {
            val choice = deviceSpinner(activity)
            choice.setSelection((0 until choice.count).single {
                choice.getItemAtPosition(it).toString() == "${device.name}（${device.category}）"
            })
        }
        instrumentation.waitForIdleSync()
        waitUntil("機器選択が切り替わりませんでした。") {
            onMain { deviceSpinner(activity).selectedItem.toString() == "${device.name}（${device.category}）" }
        }
    }

    private fun assertStops(fixture: Fixture) {
        waitUntil("停止後も送信中のままです。") { fixture.transmitter.concurrent.get() == 0 }
        val count = fixture.transmitter.snapshot().size
        SystemClock.sleep(350)
        assertEquals("停止・画面離脱の後も送信が続いています。", count, fixture.transmitter.snapshot().size)
        assertEquals(0, fixture.transmitter.concurrent.get())
    }

    private fun assertCadenceAndSerialization(emissions: List<Emission>, transmitter: FakeTransmitter) {
        assertEquals("TVの送信が同時に実行されました。", 1, transmitter.maxConcurrent.get())
        emissions.forEach { assertTrue(it.completedAt.get() >= it.startedAt) }
        val gaps = emissions.zipWithNext { prior, next ->
            assertTrue("前の信号が完了する前に次の信号が始まりました。", next.startedAt >= prior.completedAt.get())
            next.startedAt - prior.completedAt.get()
        }
        // Do not demand exact optical cadence from Android scheduling. At least one transition
        // must omit the old lighting-specific 100 ms pause even if another transition was delayed.
        assertTrue("Sonyの反復にも照明用100 ms休止が追加されています。", gaps.any { it < 90L })
    }

    private fun sendButton(activity: Activity, device: IrRemoteDevice, action: IrRemoteAction) = sendButtons(activity)
        .single { it.contentDescription?.toString() == "${device.name}の${action.name}をスマホから送信" }

    private fun sendButtons(activity: Activity) = views(activity.window.decorView).filterIsInstance<Button>()
        .filter { it.contentDescription?.toString()?.endsWith("をスマホから送信") == true }

    private fun deviceSpinner(activity: Activity) = views(activity.window.decorView).filterIsInstance<Spinner>()
        .single { it.contentDescription?.toString() == "操作する機器" }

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
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return action()
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(action) }
        return checkNotNull(result).getOrThrow()
    }

    private companion object {
        const val SELECTION_KEY = "selected_device_id"
        val eligibleOperations = listOf(SonyTvOperation.VOLUME_UP, SonyTvOperation.VOLUME_DOWN,
            SonyTvOperation.CHANNEL_UP, SonyTvOperation.CHANNEL_DOWN,
            SonyTvOperation.UP, SonyTvOperation.DOWN, SonyTvOperation.LEFT, SonyTvOperation.RIGHT)
    }
}
