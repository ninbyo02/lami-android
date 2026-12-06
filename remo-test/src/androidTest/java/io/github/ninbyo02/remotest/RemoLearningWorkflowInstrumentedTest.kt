package io.github.ninbyo02.remotest

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Opt in by passing remoHost to instrumentation. This GETs a real Remo and saves a received signal
 * through the UI when an identical named signal is not already saved. It never presses Send.
 */
@RunWith(AndroidJUnit4::class)
class RemoLearningWorkflowInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun receiveSaveAndReloadWithoutTransmitting() {
        val arguments = InstrumentationRegistry.getArguments()
        val host = arguments.getString("remoHost").orEmpty().trim()
        assumeTrue("Real Remo workflow requires an explicit remoHost argument", host.isNotEmpty())
        val name = arguments.getString("remoSignalName")?.trim()?.takeIf { it.isNotEmpty() } ?: "音量アップ"
        val target = instrumentation.targetContext
        val store = RemoSignalStore(target.getSharedPreferences("remo_test", Context.MODE_PRIVATE))
        val originalSignals = store.load()
        var activity: RemoTestActivity? = null

        try {
            val receivingActivity = launchActivity(target)
            activity = receivingActivity
            onMain {
                input(receivingActivity, "RemoのIPアドレス").setText(host)
                button(receivingActivity, "受信データを取得").performClick()
            }

            val deadline = SystemClock.elapsedRealtime() + 8_000
            var received = false
            while (SystemClock.elapsedRealtime() < deadline) {
                received = onMain { button(receivingActivity, "この信号を送信").isEnabled }
                if (received) break
                SystemClock.sleep(50)
            }
            if (!received) {
                val diagnostics = onMain {
                    views(receivingActivity.window.decorView).filterIsInstance<TextView>()
                        .filterNot { it is EditText || it is Button }
                        .map { it.text.toString() }
                        .filterNot { it.trimStart().startsWith("{") }
                        .joinToString(" | ").take(2_000)
                }
                fail("8 秒以内に受信データを取得できませんでした。画面: $diagnostics")
            }

            val json = onMain {
                views(receivingActivity.window.decorView).filterIsInstance<TextView>()
                    .map { it.text.toString() }
                    .firstOrNull { it.trimStart().startsWith("{") && it.contains("\"freq\"") }
                    ?: error("受信した信号の JSON が画面にありません。")
            }
            val actualSignal = RemoSignal.parse(json)
            val beforeSave = store.load()
            val alreadySaved = beforeSave.any { it.name == name && it.signal == actualSignal }
            if (!alreadySaved) {
                onMain {
                    input(receivingActivity, "信号の保存名").setText(name)
                    val saveButton = button(receivingActivity, "名前を付けて保存")
                    assertTrue("受信後の保存ボタンが無効です。", saveButton.isEnabled)
                    saveButton.performClick()
                }
            }

            val saved = store.load()
            assertTrue("指定名と完全に同じ信号が保存されていません。", saved.any { it.name == name && it.signal == actualSignal })
            assertTrue("既存の保存信号が変更されました。", saved.containsAll(originalSignals))
            if (alreadySaved) {
                assertTrue("同じ保存済み信号が重複追加されました。", saved == beforeSave)
            }

            // Finish the activity so the next instance must rebuild its saved rows from storage.
            onMain { receivingActivity.finish() }
            instrumentation.waitForIdleSync()
            val reopenedActivity = launchActivity(target)
            activity = reopenedActivity
            assertTrue("Activity 再作成後に保存名が表示されていません。", onMain {
                views(reopenedActivity.window.decorView).filterIsInstance<TextView>()
                    .any { it !is EditText && it !is Button && it.text.toString() == name }
            })
        } finally {
            activity?.let { closingActivity -> onMain { closingActivity.finish() } }
            instrumentation.waitForIdleSync()
        }
    }

    private fun launchActivity(context: Context): RemoTestActivity =
        instrumentation.startActivitySync(
            Intent(context, RemoTestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as RemoTestActivity

    private fun input(activity: RemoTestActivity, description: String): EditText =
        views(activity.window.decorView).filterIsInstance<EditText>()
            .firstOrNull { it.contentDescription?.toString() == description }
            ?: error("入力欄が見つかりません: $description")

    private fun button(activity: RemoTestActivity, label: String): Button =
        views(activity.window.decorView).filterIsInstance<Button>()
            .firstOrNull { it.text.toString() == label }
            ?: error("ボタンが見つかりません: $label")

    private fun views(root: View): List<View> = buildList {
        add(root)
        if (root is ViewGroup) {
            repeat(root.childCount) { index -> addAll(views(root.getChildAt(index))) }
        }
    }

    /** Propagate view/assertion failures to the test thread instead of crashing the main looper. */
    private fun <T> onMain(action: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(action) }
        return checkNotNull(result).getOrThrow()
    }
}
