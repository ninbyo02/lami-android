package io.github.ninbyo02.remotest

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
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
import io.github.ninbyo02.lami.infrared.IrRemoteAction
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import io.github.ninbyo02.lami.infrared.IrSignalSource
import io.github.ninbyo02.lami.infrared.PANASONIC_LIGHTING_DAILY_OPERATIONS
import io.github.ninbyo02.lami.infrared.PanasonicLightingOperation
import io.github.ninbyo02.lami.infrared.PhoneInfraredSender
import io.github.ninbyo02.lami.infrared.RemoteModel
import io.github.ninbyo02.lami.infrared.panasonicLightingSignal
import io.github.ninbyo02.lami.infrared.phonePlaybackSignal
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

/** Real HK9488 views and gestures with a CREATED-stage fake sender; no physical IR is emitted. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class LightingRemoteLayoutInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun dailyControlsFollowThePhotographAndChannelSetupStaysClosedUntilExplicitlyOpened() = withFixture { f ->
        val activity = f.open()
        onMain {
            assertNotNull(panel(activity))
            val daily = PANASONIC_LIGHTING_DAILY_OPERATIONS.map { key(activity, it) }
            assertEquals(7, daily.size)
            val minimum = activity.resources.displayMetrics.density * 48 - 1
            daily.forEach {
                assertTrue("HK9488のボタンが48dpより狭いです：${it.tag}", it.width >= minimum && it.height >= minimum)
                assertTrue("登録済みの操作が無効です：${it.tag}", it.isEnabled)
            }
            val preferred = bounds(key(activity, PanasonicLightingOperation.PREFERRED_ON))
            val off = bounds(key(activity, PanasonicLightingOperation.OFF))
            val brighter = bounds(key(activity, PanasonicLightingOperation.BRIGHTER))
            val dimmer = bounds(key(activity, PanasonicLightingOperation.DIMMER))
            val full = bounds(key(activity, PanasonicLightingOperation.FULL_ON))
            val night = bounds(key(activity, PanasonicLightingOperation.NIGHT_LIGHT))
            val sleep = bounds(key(activity, PanasonicLightingOperation.SLEEP_30))
            assertTrue(preferred.centerX < off.centerX)
            assertTrue(preferred.top < brighter.top && off.top < brighter.top)
            assertTrue(brighter.centerY < dimmer.centerY)
            assertTrue(kotlin.math.abs(brighter.centerX - dimmer.centerX) <= 2)
            assertTrue(brighter.centerX > preferred.centerX)
            assertTrue(dimmer.centerY < full.centerY)
            assertTrue(full.centerX < night.centerX && night.centerX < sleep.centerX)
            assertTrue(listOf(full.top, night.top, sleep.top).let { it.maxOrNull()!! - it.minOrNull()!! <= 2 })
            assertFalse("設定用ボタンが日常操作に露出しています。", taggedKeys(activity)
                .any { it.tag == tag(PanasonicLightingOperation.CHANNEL_CONFIRM) && it.isShown })
            assertTrue("追加の学習ボタンを隠しました。", sendButtons(activity).any {
                it.contentDescription.toString() == description(f.expected, f.learned)
            })
            assertFalse("操作画面にチャンネル設定を表示しています。", views(activity.window.decorView)
                .filterIsInstance<Button>().any { it.tag == "lighting-channel-settings-open" || it.text.toString() == "チャンネル設定" })
            val channel = tagged(activity, "lighting-current-channel") as TextView
            assertTrue("日常操作のチャンネルが分かりません。", channel.isShown && channel.text.contains("CH1"))
            assertFalse("使い方が最初から展開されています。", tagged(activity, "remote-help-panel").isShown)
            tagged(activity, "remote-help-toggle").performClick()
        }
        instrumentation.waitForIdleSync()
        onMain {
            val help = tagged(activity, "remote-help-panel")
            assertTrue("必要なときにも明暗の長押し説明を読めません。", help.isShown &&
                views(help).filterIsInstance<TextView>().any { it.text.contains("長押し") })
            tagged(activity, "remote-help-toggle").performClick()
        }
        instrumentation.waitForIdleSync()
        assertTrue("使い方を開閉しただけで赤外線を送信しました。", f.sent.isEmpty())
        screenshot(activity)
        screenshot(activity, "remote-help-toggle", "lighting-hk9488-lower.png")
        f.finish()
        val learning = f.open(learning = true)
        openConfigurationDialog(learning)
        onMain {
            val settings = popupViews(learning).single { it.tag == "lighting-channel-settings" }
            assertTrue(settings.isShown)
            val configuration = views(settings).filterIsInstance<Button>().single {
                it.tag == "lighting-configuration-send:${f.actions.getValue(PanasonicLightingOperation.CHANNEL_CONFIRM).id}"
            }
            assertTrue("明示的な設定信号送信が見つかりません。", configuration.isShown && configuration.isEnabled)
            assertEquals(description(f.expected, f.actions.getValue(PanasonicLightingOperation.CHANNEL_CONFIRM)), configuration.contentDescription.toString())
            popupViews(learning).filterIsInstance<Button>().single { it.text.toString() == "閉じる" && it.isShown }.performClick()
        }
        instrumentation.waitForIdleSync()
        assertTrue("設定ダイアログを開閉しただけで赤外線を送信しました。", f.sent.isEmpty())
        f.assertPreserved()
    }

    @Test
    fun explicitLearningChannelConfigurationSendsOnceButStaleSelectionOrStoredDeviceCannotSend() = withFixture { f ->
        val activity = f.open(learning = true)
        val configuration = f.actions.getValue(PanasonicLightingOperation.CHANNEL_CONFIRM)
        openConfigurationDialog(activity)
        assertTrue("設定を開くだけで送信しました。", f.sent.isEmpty())
        val send = onMain { configurationButton(activity, configuration.id) }
        onMain {
            assertTrue(send.isShown && send.isEnabled)
            assertEquals("CH1の設定信号を送る", send.text.toString())
            assertEquals(description(f.expected, configuration), send.contentDescription.toString())
            send.performClick()
            send.performClick()
        }
        waitUntil("明示したチャンネル確定がmock送信先へ届きません。") {
            f.sent.size == 1 && onMain { spinner(activity).isEnabled }
        }
        assertStopped(f)
        assertEquals("保存した設定信号以外が送信されました。", phonePlaybackSignal(configuration, f.capabilities), f.sent.single())
        assertEquals("設定送信が元のactionを書き換えました。", configuration,
            f.current().actions.single { it.id == configuration.id })
        f.assertPreserved()

        openConfigurationDialog(activity)
        val staleSelection = onMain { configurationButton(activity, configuration.id) }
        select(activity, f.other)
        onMain { staleSelection.performClick() }
        instrumentation.waitForIdleSync()
        assertStopped(f)
        assertEquals("選択機器を変えた後の旧ダイアログから送信しました。", 1, f.sent.size)
        f.assertPreserved()

        select(activity, f.expected)
        openConfigurationDialog(activity)
        val staleDevice = onMain { configurationButton(activity, configuration.id) }
        val externallyRenamed = f.expected.copy(name = f.expected.name + "（別画面で変更）")
        f.replace(externallyRenamed)
        onMain { staleDevice.performClick() }
        waitUntil("変更済みデータを拒否した後に操作できません。") { onMain { spinner(activity).isEnabled } }
        assertStopped(f)
        assertEquals("登録内容が変わった後の旧ダイアログから送信しました。", 1, f.sent.size)
        assertEquals(externallyRenamed, f.current())
        assertEquals("チャンネル設定が保存済みの波形やメタデータを変更しました。", f.original.actions, f.current().actions)
        assertEquals(IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE, f.current().actions.single { it.id == configuration.id }.signalSource)
        f.assertPreserved()
    }

    @Test
    fun dailyTapsUseStoredSignalsAndBrightnessHoldsStopOnReleaseCancelAndDeviceChange() = withFixture { f ->
        val activity = f.open()
        PANASONIC_LIGHTING_DAILY_OPERATIONS.forEach { operation ->
            val before = f.sent.size
            val control = onMain { key(activity, operation) }
            onMain { control.performClick() }
            waitUntil("$operation の短押しが届きません。") { f.sent.size == before + 1 }
            waitUntil("短押し後に操作が戻りません。") { onMain { control.isEnabled && spinner(activity).isEnabled } }
            SystemClock.sleep(130)
            assertEquals("$operation の短押しが複数回送られました。", before + 1, f.sent.size)
            assertEquals(phonePlaybackSignal(f.actions.getValue(operation), f.capabilities), f.sent.last())
        }
        onMain {
            assertTrue(key(activity, PanasonicLightingOperation.BRIGHTER).isLongClickable)
            assertTrue(key(activity, PanasonicLightingOperation.DIMMER).isLongClickable)
            assertFalse(key(activity, PanasonicLightingOperation.OFF).isLongClickable)
        }
        val brighter = onMain { key(activity, PanasonicLightingOperation.BRIGHTER) }
        var down = hold(brighter, f)
        dispatch(brighter, down, MotionEvent.ACTION_UP)
        assertStopped(f)
        val dimmer = onMain { key(activity, PanasonicLightingOperation.DIMMER) }
        down = hold(dimmer, f)
        dispatch(dimmer, down, MotionEvent.ACTION_CANCEL)
        assertStopped(f)
        hold(brighter, f)
        select(activity, f.other)
        assertStopped(f)
        assertTrue(onMain { sendButtons(activity).all { it.contentDescription.toString().startsWith(f.other.name + "の") } })
        assertEquals("IRが並列に送信されました。", 1, f.maxConcurrent.get())
        f.assertPreserved()
    }

    @Test
    fun missingOrUnsupportedSlotsStayDisabledAndUnknownOrMismatchedModelsUseTheGenericView() = withFixture { f ->
        val unsupported = (30..80).first { khz -> f.capabilities.carrierRangesHz.none { khz * 1_000 in it } }
        f.replace(f.expected.copy(actions = f.expected.actions.filterNot { it.id == f.actions.getValue(PanasonicLightingOperation.OFF).id }
            .map { if (it.id == f.actions.getValue(PanasonicLightingOperation.DIMMER).id) it.copy(transmitFrequencyKhz = unsupported) else it }))
        var activity = f.open()
        onMain {
            assertFalse("他チャンネルの信号を消灯の位置へ結びました。", key(activity, PanasonicLightingOperation.OFF).isEnabled)
            assertFalse("送信できない信号の位置が有効です。", key(activity, PanasonicLightingOperation.DIMMER).isEnabled)
            assertTrue("未配置の元信号を消しました。", sendButtons(activity).any {
                it.contentDescription.toString() == description(f.expected, f.expected.actions.single { a -> a.id == f.learned.id })
            })
        }
        assertTrue(f.sent.isEmpty())
        f.finish()
        f.replace(f.expected.copy(remoteModelId = "future-lighting-remote"))
        activity = f.open()
        onMain { assertNull(panel(activity)); assertTrue(taggedKeys(activity).isEmpty()); assertEquals(f.expected.actions.size, sendButtons(activity).size) }
        f.finish()
        f.replace(f.expected.copy(remoteModelId = RemoteModel.PANASONIC_HK9488.id, category = "オーディオ"))
        activity = f.open()
        onMain { assertNull("異なる機器種別へHK9488を表示しました。", panel(activity)); assertTrue(taggedKeys(activity).isEmpty()) }
        assertTrue(f.sent.isEmpty())
        f.assertPreserved()
    }

    @Test
    fun explicitHk9488ModelAssignmentSurvivesRecreationWithoutChangingRegisteredSignals() = withFixture { f ->
        f.replace(f.expected.copy(remoteModelId = null))
        val learning = f.open(learning = true)
        onMain { button(learning, "選択した機器の名前・種類を変更").performClick() }
        instrumentation.waitForIdleSync()
        onMain {
            val models = popupViews(learning).filterIsInstance<Spinner>().single { it.contentDescription?.toString() == "リモコンの型番" }
            models.setSelection((0 until models.count).single { models.getItemAtPosition(it).toString() == "Panasonic HK9488" })
        }
        instrumentation.waitForIdleSync()
        onMain { popupViews(learning).filterIsInstance<Button>().single { it.text.toString() == "保存" && it.isShown }.performClick() }
        waitUntil("HK9488の型番が保存されません。") { f.current().remoteModelId == RemoteModel.PANASONIC_HK9488.id }
        f.expected = f.expected.copy(remoteModelId = RemoteModel.PANASONIC_HK9488.id)
        f.assertPreserved()
        f.finish()
        val activity = f.open()
        assertNotNull(onMain { panel(activity) })
        val recreated = f.recreate(activity)
        assertNotNull(onMain { panel(recreated) })
        assertTrue(f.sent.isEmpty())
        f.assertPreserved()
    }

    private inner class Fixture(
        val store: InfraredRemoteStore,
        val baseline: List<IrRemoteDevice>,
        val original: IrRemoteDevice,
        val other: IrRemoteDevice,
        val actions: Map<PanasonicLightingOperation, IrRemoteAction>,
        val learned: IrRemoteAction,
    ) {
        val sent = CopyOnWriteArrayList<RemoSignal>()
        val concurrent = AtomicInteger()
        val maxConcurrent = AtomicInteger()
        val capabilities = PhoneInfraredSender(instrumentation.targetContext).capabilities()
        var expected = original
        var active: InfraredRemotesActivity? = null
        private fun fake(activity: InfraredRemotesActivity) {
            val transmitter: (RemoSignal) -> Unit = { signal ->
                val count = concurrent.incrementAndGet()
                maxConcurrent.updateAndGet { maxOf(it, count) }
                try { sent.add(signal.copy(data = signal.data.toList())); SystemClock.sleep(20) }
                finally { concurrent.decrementAndGet() }
            }
            InfraredRemotesActivity::class.java.getDeclaredField("transmitSignal").apply { isAccessible = true }.set(activity, transmitter)
        }
        private fun callback(onCreate: (InfraredRemotesActivity) -> Unit = {}) = ActivityLifecycleCallback { next, stage ->
            if (next is InfraredRemotesActivity && stage == Stage.CREATED) { fake(next); onCreate(next) }
        }
        fun open(learning: Boolean = false): InfraredRemotesActivity {
            val callback = callback()
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            monitor.addLifecycleCallback(callback)
            val activity = try {
                instrumentation.startActivitySync((if (learning) InfraredRemotesActivity.learningIntent(instrumentation.targetContext)
                    else InfraredRemotesActivity.operationIntent(instrumentation.targetContext)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as InfraredRemotesActivity
            } finally { monitor.removeLifecycleCallback(callback) }
            active = activity
            instrumentation.waitForIdleSync()
            waitUntil("操作画面を表示できません。") { onMain { activity.hasWindowFocus() && sendButtons(activity).filter { it.isShown }.all { it.width > 0 && it.height > 0 } } }
            return activity
        }
        fun recreate(previous: InfraredRemotesActivity): InfraredRemotesActivity {
            val next = AtomicReference<InfraredRemotesActivity>()
            val callback = callback { if (it !== previous) next.set(it) }
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            monitor.addLifecycleCallback(callback)
            try {
                onMain { previous.recreate() }
                waitUntil("操作画面を再作成できません。") { onMain { next.get()?.hasWindowFocus() == true } }
                return checkNotNull(next.get()).also { active = it }
            } finally { monitor.removeLifecycleCallback(callback) }
        }
        fun finish() {
            active?.let { onMain { it.finish() } }
            active = null
            instrumentation.waitForIdleSync()
        }
        fun current() = store.load().single { it.id == original.id }
        fun replace(device: IrRemoteDevice) {
            val current = store.load()
            store.save(current.map { if (it.id == device.id) device else it }, expected = current)
            expected = device
        }
        fun assertPreserved() {
            assertEquals(expected, current())
            assertEquals(other, store.load().single { it.id == other.id })
            assertEquals(baseline, store.load().filterNot { it.id in setOf(original.id, other.id) })
        }
    }

    private fun withFixture(test: (Fixture) -> Unit) {
        val target = instrumentation.targetContext
        val preferences = target.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val store = InfraredRemoteStore(preferences)
        val hadSelection = preferences.contains(SELECTION_KEY)
        val selection = preferences.getString(SELECTION_KEY, null)
        val baseline = store.load()
        val actions = PanasonicLightingOperation.values().associateWith { operation ->
            IrRemoteAction(UUID.randomUUID().toString(), "登録済み${operation.label}", panasonicLightingSignal(operation, 1, 38),
                signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)
        }
        val learned = actions.getValue(PanasonicLightingOperation.BRIGHTER).copy(id = UUID.randomUUID().toString(),
            name = "追加の学習ボタン", signalSource = IrSignalSource.LEARNED)
        val anotherChannel = actions.getValue(PanasonicLightingOperation.OFF).copy(id = UUID.randomUUID().toString(),
            name = "別チャンネルの消灯", signal = panasonicLightingSignal(PanasonicLightingOperation.OFF, 2, 38))
        val light = IrRemoteDevice(UUID.randomUUID().toString(), "配置テスト照明", "照明",
            actions.values.toList() + learned + anotherChannel, RemoteModel.PANASONIC_HK9488.id)
        val other = IrRemoteDevice(UUID.randomUUID().toString(), "別の照明", "照明", listOf(learned.copy(id = UUID.randomUUID().toString())))
        val f = Fixture(store, baseline, light, other, actions, learned)
        assertTrue("この端末は38kHzの照明操作を検証できません。", f.capabilities.hasEmitter && f.capabilities.problem == null &&
            f.capabilities.carrierRangesHz.any { 38_000 in it })
        val ids = setOf(light.id, other.id)
        var primary: Throwable? = null
        try {
            store.save(baseline + light + other, expected = baseline)
            check(preferences.edit().putString(SELECTION_KEY, light.id).commit())
            test(f)
        } catch (error: Throwable) { primary = error; throw error }
        finally {
            val cleanups = listOf<() -> Unit>(
                { f.finish(); assertStopped(f) },
                { val current = store.load(); val remaining = current.filterNot { it.id in ids }; if (current != remaining) store.save(remaining, expected = current) },
                { if (preferences.getString(SELECTION_KEY, null) in ids) {
                    val editor = preferences.edit()
                    if (hadSelection) editor.putString(SELECTION_KEY, selection) else editor.remove(SELECTION_KEY)
                    check(editor.commit())
                } },
            )
            var failure: Throwable? = null
            cleanups.forEach { cleanup -> runCatching(cleanup).exceptionOrNull()?.let {
                if (failure == null) failure = it else failure?.addSuppressed(it)
            } }
            failure?.let { if (primary == null) throw it else primary?.addSuppressed(it) }
        }
    }

    private fun hold(control: Button, f: Fixture): Long {
        waitUntil("前の操作が終わりません。") { onMain { control.isEnabled } }
        val before = f.sent.size
        val down = onMain {
            control.requestRectangleOnScreen(Rect(0, 0, control.width, control.height), true)
            val now = SystemClock.uptimeMillis()
            dispatch(control, now, MotionEvent.ACTION_DOWN)
            now
        }
        waitUntil("明暗の長押しが始まりません。") { f.sent.size >= before + 3 }
        return down
    }
    private fun dispatch(control: Button, down: Long, action: Int) = onMain {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, control.width / 2f, control.height / 2f, 0)
        try { control.dispatchTouchEvent(event) } finally { event.recycle() }
    }
    private fun assertStopped(f: Fixture) {
        waitUntil("送信が止まりません。") { f.concurrent.get() == 0 }
        val count = f.sent.size
        SystemClock.sleep(240)
        assertEquals("停止後に再送信しました。", count, f.sent.size)
    }
    private fun select(activity: Activity, device: IrRemoteDevice) {
        onMain { val spinner = spinner(activity); spinner.setSelection((0 until spinner.count).single {
            spinner.getItemAtPosition(it).toString() == "${device.name}（${device.category}）"
        }) }
        instrumentation.waitForIdleSync()
        waitUntil("操作する機器が変わりません。") { onMain { spinner(activity).selectedItem.toString() == "${device.name}（${device.category}）" } }
    }
    private fun openConfigurationDialog(activity: Activity) {
        onMain {
            if (!tagged(activity, "lighting-channel-settings-open").isShown) {
                val settings = tagged(activity, "remote-device-settings-toggle")
                assertTrue("接続・割り当て設定を開けません。", settings.isShown && settings.isEnabled)
                settings.performClick()
            }
        }
        instrumentation.waitForIdleSync()
        onMain {
            val open = tagged(activity, "lighting-channel-settings-open")
            assertTrue("学習画面でチャンネル設定を開けません。", open.isShown && open.isEnabled)
            open.performClick()
        }
        instrumentation.waitForIdleSync()
    }
    private fun configurationButton(activity: Activity, actionId: String) = popupViews(activity).filterIsInstance<Button>()
        .single { it.tag == "lighting-configuration-send:$actionId" }
    private fun screenshot(activity: Activity, target: String? = null, name: String = "lighting-hk9488-layout.png") {
        onMain {
            val panel = if (target == null) checkNotNull(panel(activity)) else tagged(activity, target)
            val scroll = views(activity.window.decorView).filterIsInstance<ScrollView>().single()
            val position = IntArray(2).also(panel::getLocationInWindow)
            val top = IntArray(2).also(scroll::getLocationInWindow)
            scroll.scrollTo(0, (scroll.scrollY + position[1] - top[1] - 12 * activity.resources.displayMetrics.density.toInt()).coerceAtLeast(0))
        }
        val frames = CountDownLatch(1)
        onMain { activity.window.decorView.postOnAnimation { activity.window.decorView.postOnAnimation { frames.countDown() } } }
        assertTrue(frames.await(2, TimeUnit.SECONDS)); instrumentation.waitForIdleSync()
        val image = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try { File(instrumentation.targetContext.getExternalFilesDir(null), name).outputStream().use {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        } } finally { image.recycle() }
    }
    private data class Bounds(val left: Int, val top: Int, val width: Int, val height: Int) {
        val centerX get() = left + width / 2
        val centerY get() = top + height / 2
    }
    private fun bounds(view: View) = IntArray(2).also(view::getLocationInWindow).let { Bounds(it[0], it[1], view.width, view.height) }
    private fun description(device: IrRemoteDevice, action: IrRemoteAction) = "${device.name}の${action.name}をスマホから送信"
    private fun tag(operation: PanasonicLightingOperation) = "remote-lighting-operation:" + operation.name
    private fun key(activity: Activity, operation: PanasonicLightingOperation) = taggedKeys(activity).single { it.tag == tag(operation) }
    private fun taggedKeys(activity: Activity) = views(activity.window.decorView).filterIsInstance<Button>().filter { it.tag?.toString()?.startsWith("remote-lighting-operation:") == true }
    private fun panel(activity: Activity) = views(activity.window.decorView).singleOrNull { it.tag == "panasonic-hk9488-layout" }
    private fun tagged(activity: Activity, tag: String) = views(activity.window.decorView).single { it.tag == tag }
    private fun button(activity: Activity, text: String) = views(activity.window.decorView).filterIsInstance<Button>().single { it.text.toString() == text }
    private fun spinner(activity: Activity) = views(activity.window.decorView).filterIsInstance<Spinner>().single { it.contentDescription?.toString() == "操作する機器" }
    private fun sendButtons(activity: Activity) = views(activity.window.decorView).filterIsInstance<Button>().filter { it.contentDescription?.toString()?.endsWith("をスマホから送信") == true }
    private fun popupViews(activity: Activity) = (WindowInspector.getGlobalWindowViews() + activity.window.decorView).flatMap(::views).distinct()
    private fun views(view: View): List<View> = listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList()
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
