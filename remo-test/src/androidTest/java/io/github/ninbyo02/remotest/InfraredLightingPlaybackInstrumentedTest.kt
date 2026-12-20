package io.github.ninbyo02.remotest

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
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
import io.github.ninbyo02.lami.infrared.phonePlaybackSignal
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Configures and validates a playback copy only; never clicks a send button or emits infrared. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class InfraredLightingPlaybackInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun manualCarrierSettingPreservesLearnedLightingSignalAndEnablesItsPlaybackCopy() {
        val target = instrumentation.targetContext
        val preferences = target.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val store = InfraredRemoteStore(preferences)
        val hadSelection = preferences.contains(SELECTION_KEY)
        val originalSelection = preferences.getString(SELECTION_KEY, null)
        val raw = instrumentation.context.assets.open("panasonic-hk9488-full-capture.json")
            .bufferedReader().use { RemoSignal.parse(it.readText()) }
        val action = IrRemoteAction(UUID.randomUUID().toString(), "全灯", raw)
        val fixture = IrRemoteDevice(UUID.randomUUID().toString(), "照明の送信設定 ${UUID.randomUUID()}",
            "照明", listOf(action))
        val baseline = store.load()
        var activity: InfraredRemotesActivity? = null
        var primaryFailure: Throwable? = null

        try {
            assertEquals(35, raw.frequencyKhz)
            assertEquals(171, raw.data.size)
            assertEquals(247_043L, raw.data.sumOf { it.toLong() })
            assertTrue("元の学習波形の 0 区間がありません。", raw.data.contains(0))
            val capabilities = PhoneInfraredSender(target).capabilities()
            assertTrue("この端末で 36 kHz の設定を検証できません。", capabilities.hasEmitter &&
                capabilities.problem == null && capabilities.carrierRangesHz.any { 36_000 in it })

            // Add independently named fixture data without replacing any existing device or action.
            store.save(baseline + fixture, expected = baseline)
            check(preferences.edit().putString(SELECTION_KEY, fixture.id).commit())
            val learning = openActivity(learning = true).also { activity = it }
            instrumentation.waitForIdleSync()
            assertSelectedDevice(learning, fixture)
            onMain {
                val menu = views(learning.window.decorView).filterIsInstance<Button>()
                    .single { it.tag == "remote-action-menu:${action.id}" }
                assertTrue(menu.isEnabled)
                menu.requestRectangleOnScreen(Rect(0, 0, menu.width, menu.height), true)
            }
            instrumentation.waitForIdleSync()
            onMain { views(learning.window.decorView).filterIsInstance<Button>()
                .single { it.tag == "remote-action-menu:${action.id}" }.performClick() }
            instrumentation.waitForIdleSync()
            clickNativePopupItem(learning, "送信設定")
            waitUntil("管理メニューから送信設定を開けませんでした。") { onMain {
                popupViews(learning).filterIsInstance<Spinner>().any { it.contentDescription?.toString() == "送信周波数" }
            } }
            onMain {
                val frequency = popupViews(learning).filterIsInstance<Spinner>()
                    .single { it.contentDescription?.toString() == "送信周波数" }
                val index = (0 until frequency.count).single {
                    frequency.getItemAtPosition(it).toString().startsWith("36 kHz")
                }
                frequency.setSelection(index)
            }
            instrumentation.waitForIdleSync()
            onMain {
                popupViews(learning).filterIsInstance<Button>()
                    .single { it.text.toString() == "保存" }.performClick()
            }
            instrumentation.waitForIdleSync()
            val expected = action.copy(transmitFrequencyKhz = 36)
            waitUntil("照明ボタンの送信周波数が保存されませんでした。") {
                store.load().single { it.id == fixture.id }.actions.single() == expected
            }
            val saved = store.load().single { it.id == fixture.id }.actions.single()
            assertEquals(IrPlaybackMode.SHORT_PRESS, saved.playbackMode)
            assertEquals(36, saved.transmitFrequencyKhz)
            assertEquals("送信設定の変更で学習値または元の波形が変更されました。", raw, saved.signal)
            assertEquals(171, saved.signal.data.size)
            val current = store.load()
            baseline.forEach { prior -> assertEquals(prior, current.single { it.id == prior.id }) }

            // This pure preparation path validates Android's inputs without calling transmit().
            val playback = phonePlaybackSignal(saved, capabilities)
            assertEquals(36, playback.frequencyKhz)
            assertEquals(169, playback.data.size)
            assertTrue("送信コピーに 0 以下の区間があります。", playback.data.all { it > 0 })
            assertEquals("0 区間の結合で総時間が変わりました。", 247_043L,
                playback.data.sumOf { it.toLong() })
            assertTrue("元波形にある長い ON 区間を削除しています。", playback.data.contains(65_535))
            assertEquals(raw, saved.signal)

            onMain { learning.finish() }
            activity = null
            instrumentation.waitForIdleSync()
            val operation = openActivity(learning = false).also { activity = it }
            instrumentation.waitForIdleSync()
            assertSelectedDevice(operation, fixture)
            onMain {
                val send = views(operation.window.decorView).filterIsInstance<Button>().filter {
                    it.contentDescription?.toString()?.endsWith("をスマホから送信") == true
                }
                assertEquals("選択した機器以外の操作が表示されています。", 1, send.size)
                assertEquals("${fixture.name}の全灯をスマホから送信", send.single().contentDescription.toString())
                assertTrue(send.single().isEnabled)
                // Do not click this control: its presence is the final outcome under test.
                val labels = views(operation.window.decorView).filterIsInstance<TextView>()
                    .map { it.text.toString() }
                assertFalse("手動設定後も周波数の非対応エラーが表示されています。", labels.any {
                    it.contains("学習した信号の周波数") && it.contains("対応していません")
                })
                assertFalse("0 区間を正規化しても送信拒否の表示が残っています。", labels.any {
                    it.contains("0 以下の時間区間") || it.contains("0以下の時間区間")
                })
            }
        } catch (error: Throwable) {
            primaryFailure = error
            throw error
        } finally {
            val cleanup = listOf<() -> Unit>(
                {
                    activity?.let { current -> onMain { current.finish() } }
                    instrumentation.waitForIdleSync()
                },
                {
                    // Retain any concurrent user additions and remove only this test's UUID.
                    val current = store.load()
                    val remaining = current.filterNot { it.id == fixture.id }
                    if (remaining.size != current.size) store.save(remaining, expected = current)
                },
                {
                    if (preferences.getString(SELECTION_KEY, null) == fixture.id) {
                        val editor = preferences.edit()
                        if (hadSelection) editor.putString(SELECTION_KEY, originalSelection)
                        else editor.remove(SELECTION_KEY)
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
            cleanupFailure?.let { error ->
                if (primaryFailure == null) throw error else primaryFailure!!.addSuppressed(error)
            }
        }
    }

    private fun openActivity(learning: Boolean): InfraredRemotesActivity {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (activity is InfraredRemotesActivity && stage == Stage.CREATED) {
                val forbidden: (RemoSignal) -> Unit = { error("Playback settings tests must never transmit infrared") }
                InfraredRemotesActivity::class.java.getDeclaredField("transmitSignal").apply { isAccessible = true }.set(activity, forbidden)
            }
        }
        monitor.addLifecycleCallback(callback)
        return try { instrumentation.startActivitySync(
            (if (learning) InfraredRemotesActivity.learningIntent(instrumentation.targetContext)
            else InfraredRemotesActivity.operationIntent(instrumentation.targetContext)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as InfraredRemotesActivity } finally { monitor.removeLifecycleCallback(callback) }
    }

    /** PopupMenu dispatches through its adapter; tap the visible native row on the test thread. */
    private fun clickNativePopupItem(activity: Activity, text: String) {
        val visible = onMain {
            val item = popupViews(activity).filterIsInstance<TextView>().single { it.text.toString() == text && it.isShown }
            assertTrue("メニュー項目が画面外です。", item.getGlobalVisibleRect(Rect()))
            val location = IntArray(2).also(item::getLocationOnScreen)
            Rect(location[0], location[1], location[0] + item.width, location[1] + item.height)
        }
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, visible.exactCenterX(), visible.exactCenterY(), 0)
        val up = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, visible.exactCenterX(), visible.exactCenterY(), 0)
        try {
            down.source = InputDevice.SOURCE_TOUCHSCREEN; up.source = InputDevice.SOURCE_TOUCHSCREEN
            instrumentation.sendPointerSync(down)
            SystemClock.sleep(50)
            instrumentation.sendPointerSync(up)
        } finally { down.recycle(); up.recycle() }
        instrumentation.waitForIdleSync()
    }

    private fun assertSelectedDevice(activity: Activity, fixture: IrRemoteDevice) = onMain {
        val selected = views(activity.window.decorView).filterIsInstance<Spinner>()
            .single { it.contentDescription?.toString() == "操作する機器" }
        assertEquals("${fixture.name}（${fixture.category}）", selected.selectedItem.toString())
    }

    private fun popupViews(activity: Activity): List<View> = WindowInspector.getGlobalWindowViews()
        .filterNot { it === activity.window.decorView }.flatMap(::views)

    private fun waitUntil(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            SystemClock.sleep(25)
        }
        error(message)
    }

    private fun views(root: View): List<View> = buildList {
        add(root)
        if (root is ViewGroup) repeat(root.childCount) { addAll(views(root.getChildAt(it))) }
    }

    private fun <T> onMain(action: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(action) }
        return checkNotNull(result).getOrThrow()
    }

    private companion object {
        const val SELECTION_KEY = "selected_device_id"
    }
}
