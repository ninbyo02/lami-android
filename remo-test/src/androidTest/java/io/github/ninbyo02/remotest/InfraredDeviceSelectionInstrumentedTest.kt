package io.github.ninbyo02.remotest

import android.app.Activity
import android.content.Context
import android.content.Intent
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
import io.github.ninbyo02.lami.infrared.IrRemoteAction
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Selection and lifecycle coverage only: never learns, opens a network connection, or transmits. */
@RunWith(AndroidJUnit4::class)
class InfraredDeviceSelectionInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun selectedDeviceAloneSuppliesButtonsAndSelectionSurvivesReopening() {
        val target = instrumentation.targetContext
        val preferences = target.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val store = InfraredRemoteStore(preferences)
        val hadSelection = preferences.contains(SELECTION_KEY)
        val originalSelection = preferences.getString(SELECTION_KEY, null)
        val marker = UUID.randomUUID().toString()
        val signal = RemoSignal("us", 38, listOf(9000, 4500, 560, 560, 560, 1690, 560))
        fun fixture(suffix: String, actionName: String?) = IrRemoteDevice(
            UUID.randomUUID().toString(), "機器選択 $marker $suffix", "その他",
            actionName?.let { listOf(IrRemoteAction(UUID.randomUUID().toString(), it, signal)) }.orEmpty(),
        )
        val first = fixture("A", "照明電源 $marker")
        val second = fixture("B", "オーディオ入力 $marker")
        val empty = fixture("空", null)
        val fixtures = listOf(first, second, empty)
        val fixtureIds = fixtures.mapTo(HashSet()) { it.id }
        val baseline = store.load()
        var activity: InfraredRemotesActivity? = null
        var primaryFailure: Throwable? = null

        try {
            // Preserve every existing device; the test adds only its own independently named UUIDs.
            store.save(baseline + fixtures, expected = baseline)
            var opened = openActivity().also { activity = it }
            instrumentation.waitForIdleSync()
            assertOperationScreen(opened)

            selectDevice(opened, first)
            assertOnlyDeviceButtons(opened, first, second)
            assertOperationScreen(opened)
            selectDevice(opened, second)
            assertOnlyDeviceButtons(opened, second, first)
            selectDevice(opened, empty)
            onMain {
                assertTrue("空の機器で前の機器の操作が残っています。", sendButtons(opened).isEmpty())
                assertTrue("空の機器の案内がありません。", views(opened.window.decorView)
                    .filterIsInstance<TextView>().any { it.text.toString().contains("まだボタンがありません") })
            }
            selectDevice(opened, second)
            assertOnlyDeviceButtons(opened, second, first)

            // Exercise framework view-state restoration; generated IDs must not select another device.
            val monitor = instrumentation.addMonitor(InfraredRemotesActivity::class.java.name, null, false)
            try {
                onMain { opened.recreate() }
                opened = requireNotNull(monitor.waitForActivityWithTimeout(5_000)) {
                    "機器選択画面を再作成できませんでした。"
                } as InfraredRemotesActivity
                activity = opened
                instrumentation.waitForIdleSync()
                assertSelectedDevice(opened, second)
                assertOnlyDeviceButtons(opened, second, first)
            } finally {
                instrumentation.removeMonitor(monitor)
            }

            // Also verify a new Activity with no saved instance state uses the persisted selection.
            onMain { opened.finish() }
            instrumentation.waitForIdleSync()
            opened = openActivity().also { activity = it }
            instrumentation.waitForIdleSync()
            assertSelectedDevice(opened, second)
            assertOnlyDeviceButtons(opened, second, first)
            assertEquals("選択を変えるだけで登録データが変更されました。", baseline + fixtures, store.load())
            assertEquals(second.id, preferences.getString(SELECTION_KEY, null))

            // Learning and management have their own view tree and never expose a send control.
            onMain { opened.finish() }
            instrumentation.waitForIdleSync()
            opened = openActivity(learning = true).also { activity = it }
            instrumentation.waitForIdleSync()
            assertLearningScreen(opened)
            assertSelectedDevice(opened, second)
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
                    // Read current state so a different device added during the test is never lost.
                    val current = store.load()
                    val remaining = current.filterNot { it.id in fixtureIds }
                    if (remaining.size != current.size) store.save(remaining, expected = current)
                },
                {
                    // Restore only a selection still owned by this test, leaving any user selection alone.
                    if (preferences.getString(SELECTION_KEY, null) in fixtureIds) {
                        val editor = preferences.edit()
                        if (hadSelection) editor.putString(SELECTION_KEY, originalSelection)
                        else editor.remove(SELECTION_KEY)
                        check(editor.commit()) { "機器選択の設定を復元できませんでした。" }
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

    private fun openActivity(learning: Boolean = false): InfraredRemotesActivity {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (activity is InfraredRemotesActivity && stage == Stage.CREATED) {
                val forbidden: (RemoSignal) -> Unit = { error("Selection tests must never transmit infrared") }
                InfraredRemotesActivity::class.java.getDeclaredField("transmitSignal").apply { isAccessible = true }.set(activity, forbidden)
            }
        }
        monitor.addLifecycleCallback(callback)
        return try { instrumentation.startActivitySync(
            (if (learning) InfraredRemotesActivity.learningIntent(instrumentation.targetContext)
            else InfraredRemotesActivity.operationIntent(instrumentation.targetContext)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as InfraredRemotesActivity } finally { monitor.removeLifecycleCallback(callback) }
    }

    private fun assertOperationScreen(activity: Activity) = onMain {
        val allViews = views(activity.window.decorView)
        val labels = allViews.filterIsInstance<TextView>().map { it.text.toString() }
        assertTrue("操作画面の見出しがありません。", labels.contains("リモコン操作"))
        val source = allViews.single { it.tag == "infrared-transmit-source" } as TextView
        assertTrue("現在の送信元が表示されていません。", source.isShown)
        assertEquals("赤外線の送信元：スマホ", source.text.toString())
        val guidance = allViews.single { it.tag == "infrared-transmit-guidance" } as TextView
        assertTrue("スマホ送信時の向きの案内がありません。", guidance.isShown &&
            guidance.text.contains("スマホの赤外線送信部") && guidance.text.contains("家電へ"))
        assertTrue("操作画面に学習・機器追加の入力欄があります。", allViews.none { it is android.widget.EditText })
        val managementLabels = setOf(
            "新しい機器を追加", "機器を登録", "選択した機器の名前・種類を変更", "選択した機器を削除",
            "信号を取得", "受信待ちを中止", "受信の詳しい状況", "選択した機器にボタンを登録", "送信設定",
            "ファイルに書き出す", "ファイルから取り込む", "互換ボタンを登録", "ボタンの登録方法",
        )
        assertTrue("操作画面に学習・管理の操作が混在しています。$labels", labels.none {
            it in managementLabels || it.contains("書き出す") || it.contains("読み込む") ||
                (it.startsWith("「") && it.endsWith("」を削除"))
        })
    }

    private fun assertLearningScreen(activity: Activity) = onMain {
        val labels = views(activity.window.decorView).filterIsInstance<TextView>().map { it.text.toString() }
        assertTrue("学習画面の見出しがありません。", labels.contains("機器の登録・学習"))
        assertTrue("対応Remoが必要なことが画面にありません。", labels.any {
            it.contains("Local API対応") && it.contains("Nature Remo")
        })
        val method = views(activity.window.decorView).filterIsInstance<Spinner>()
            .single { it.contentDescription?.toString() == "ボタンの登録方法" }
        assertEquals("Remoで学習して登録", method.selectedItem.toString())
        assertTrue("対応機種の公式情報への入口がありません。", labels.contains("対応するRemoの機種を確認（公式）"))
        assertTrue("学習画面に機器の追加がありません。", labels.contains("新しい機器を追加"))
        assertTrue("学習画面に取得ボタンがありません。", labels.contains("信号を取得"))
        assertTrue("登録済みボタンの管理メニューが学習画面にありません。", views(activity.window.decorView)
            .any { it.tag?.toString()?.startsWith("remote-action-menu:") == true })
        assertTrue("準備から取得へ進む操作がありません。", views(activity.window.decorView)
            .filterIsInstance<Button>().any { it.tag == "remote-learning-next" && it.isShown })
        assertTrue("学習画面に実機を操作する送信ボタンがあります。", sendButtons(activity).isEmpty())
    }

    private fun selectDevice(activity: Activity, device: IrRemoteDevice) {
        onMain {
            val choice = deviceSpinner(activity)
            val index = (0 until choice.count).single {
                choice.getItemAtPosition(it).toString() == "${device.name}（${device.category}）"
            }
            choice.setSelection(index)
        }
        instrumentation.waitForIdleSync()
        waitUntil("選択した機器の表示へ切り替わりませんでした。") {
            onMain {
                deviceSpinner(activity).selectedItem.toString() == "${device.name}（${device.category}）" &&
                    sendButtons(activity).map { it.contentDescription.toString() } ==
                    device.actions.map { "${device.name}の${it.name}をスマホから送信" }
            }
        }
    }

    private fun assertSelectedDevice(activity: Activity, expected: IrRemoteDevice) = onMain {
        assertEquals("画面を開き直すと機器の選択が変わりました。",
            "${expected.name}（${expected.category}）", deviceSpinner(activity).selectedItem.toString())
    }

    private fun assertOnlyDeviceButtons(activity: Activity, expected: IrRemoteDevice, other: IrRemoteDevice) = onMain {
        val send = sendButtons(activity)
        assertEquals("選択中の機器以外の操作が表示されています。",
            expected.actions.map { "${expected.name}の${it.name}をスマホから送信" },
            send.map { it.contentDescription.toString() })
        assertEquals(expected.actions.map { it.name }, send.map { it.text.toString() })
        assertFalse("別の機器のボタン名が残っています。", views(activity.window.decorView)
            .filterIsInstance<Button>().any { button -> other.actions.any { it.name == button.text.toString() } })
    }

    private fun deviceSpinner(activity: Activity) = views(activity.window.decorView)
        .filterIsInstance<Spinner>().single { it.contentDescription?.toString() == "操作する機器" }

    private fun sendButtons(activity: Activity) = views(activity.window.decorView)
        .filterIsInstance<Button>().filter { it.contentDescription?.toString()?.endsWith("をスマホから送信") == true }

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
