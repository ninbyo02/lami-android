package io.github.ninbyo02.lami.ui.screens.home

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.Choreographer
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.lifecycle.Lifecycle
import io.github.ninbyo02.lami.infrared.IrPlaybackMode
import io.github.ninbyo02.lami.infrared.IrRemoteAction
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import io.github.ninbyo02.lami.infrared.PhoneIrCapabilities
import io.github.ninbyo02.lami.infrared.RemoteControlApi
import io.github.ninbyo02.lami.infrared.RemoteControlCoordinator
import io.github.ninbyo02.lami.infrared.RemoteControlPorts
import io.github.ninbyo02.lami.infrared.ToshibaAcAuxSavedState
import io.github.ninbyo02.lami.infrared.ToshibaAcSavedState
import io.github.ninbyo02.lami.infrared.ToshibaAcState
import io.github.ninbyo02.lami.infrared.remoteControlDeviceRevision
import io.github.ninbyo02.remotest.RemoSignal
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Isolated Compose sheet, in-memory catalogs and fake planner/IR ports. No app settings or I/O. */
@RunWith(AndroidJUnit4::class)
class RemoteControlChatSheetInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun scriptedCatalogAndPressDisplayOnlyTheAppExecutionResultAndSendExactlyOnce() {
        val fixture = Fixture()
        show(fixture, fixture.scriptedModel())
        compose.onNodeWithTag(EXECUTION).assertTextEquals("送信なし")
        screenshot("remote-control-chat-ready.png")
        runCommand()
        compose.waitUntil(5_000) { fixture.signals.size == 1 && exists(RUN) }
        compose.onNodeWithTag(EXECUTION).assertTextEquals("送信処理済み（受信未確認）")
        compose.onNodeWithTag(STATUS).assertTextContains("送信処理が完了しました。", substring = true)
        compose.onNodeWithTag(STATUS).assertTextContains("家電の反応は未確認", substring = true)
        assertEquals(listOf(fixture.signal), fixture.signals.toList())
        assertEquals(1, fixture.calls.get())
        assertEquals("書込後にモデルへ再問合せしました。", 3, fixture.modelCalls.get())
        assertEquals(0, fixture.stateWrites.get())
        screenshot("remote-control-chat-result.png")
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        assertEquals("送信結果の表示後に自動で再実行しました。", 1, fixture.calls.get())
        assertEquals(3, fixture.modelCalls.get())
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        compose.onNodeWithTag(RUN).performScrollTo().assertIsEnabled()
        assertEquals("画面復帰だけで操作を再実行しました。", 1, fixture.calls.get())
        assertEquals(3, fixture.modelCalls.get())
    }

    @Test
    fun cancellingAndClosingWhileThePlannerIsWaitingRejectALatePlanWithoutReopening() {
        val fixture = Fixture()
        val entered = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val release = CompletableDeferred<Unit>()
        val model = RemoteControlChatModel {
            fixture.modelCalls.incrementAndGet()
            entered.countDown()
            // A deliberately uncooperative planner proves late results cannot resume a closed UI.
            withContext(NonCancellable) { release.await() }
            finished.countDown()
            fixture.listDevices()
        }
        val dismissed = AtomicInteger()
        try {
            show(fixture, model, dismissed)
            runCommand()
            compose.waitUntil(3_000) { entered.count == 0L }
            compose.onNodeWithTag(CANCEL).performScrollTo().performClick()
            compose.onNodeWithTag(EXECUTION).assertTextEquals("中止・送信なし")
            compose.onNodeWithTag(RUN).assertDoesNotExist()
            assertEquals(0, fixture.calls.get())
            compose.onNodeWithTag(CLOSE).performScrollTo().performClick()
            compose.waitUntil(3_000) { dismissed.get() == 1 && !exists(SHEET) }
            release.complete(Unit)
            compose.waitUntil(3_000) { finished.count == 0L }
            compose.waitForIdle()
            compose.onNodeWithTag("remote-control-chat-closed-fixture").assertTextEquals("家電操作を閉じました")
            compose.onNodeWithTag(SHEET).assertDoesNotExist()
            assertEquals(0, fixture.calls.get())
            assertEquals(1, fixture.modelCalls.get())
            assertEquals(0, fixture.stateWrites.get())
        } finally { release.complete(Unit) }
    }

    @Test
    fun cancellationAfterFakeTransmissionStartsShowsUncertaintyAndBlocksRunUntilItDrains() {
        val fixture = Fixture()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        fixture.onTransmit = {
            entered.countDown()
            check(release.await(6, TimeUnit.SECONDS)) { "fixture transmit gate timed out" }
        }
        try {
            show(fixture, fixture.scriptedModel())
            runCommand()
            compose.waitUntil(4_000) { entered.count == 0L }
            compose.onNodeWithTag(CANCEL).performScrollTo().performClick()
            compose.onNodeWithTag(EXECUTION).assertTextEquals("送信結果未確認")
            compose.onNodeWithTag(STATUS).assertTextContains("既に始まった送信は完了する場合があります", substring = true)
            compose.onNodeWithTag(RUN).assertDoesNotExist()
            assertEquals(1, fixture.calls.get())
            assertEquals(1L, release.count)
            release.countDown()
            compose.waitUntil(5_000) { exists(RUN) && fixture.active.get() == 0 }
            compose.onNodeWithTag(EXECUTION).assertTextEquals("送信結果未確認")
            assertEquals("取消後に別要求を自動開始しました。", 1, fixture.calls.get())
            assertEquals(listOf(fixture.signal), fixture.signals.toList())
            assertEquals(3, fixture.modelCalls.get())
            assertEquals(0, fixture.stateWrites.get())
        } finally { release.countDown() }
    }

    private fun show(fixture: Fixture, model: RemoteControlChatModel, dismissed: AtomicInteger = AtomicInteger()) {
        compose.setContent {
            var visible by remember { mutableStateOf(true) }
            MaterialTheme {
                if (visible) RemoteControlChatSheet(model = model, apiFactory = fixture::api, onDismiss = {
                    dismissed.incrementAndGet(); visible = false
                })
                else Text("家電操作を閉じました", modifier = Modifier.testTag("remote-control-chat-closed-fixture"))
            }
        }
        compose.waitUntil(3_000) { exists(SHEET) }
    }

    private fun runCommand() {
        compose.onNodeWithTag(INPUT).performTextInput("書斎ライトを点灯")
        compose.onNodeWithTag(RUN).performScrollTo().assertIsEnabled().performClick()
    }

    private fun exists(tag: String): Boolean = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun screenshot(name: String) {
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        compose.onNodeWithTag(RUN).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag(EXECUTION).assertIsDisplayed()
        compose.onNodeWithTag(STATUS).assertIsDisplayed()
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val drawn = CountDownLatch(1)
        instrumentation.runOnMainSync {
            Choreographer.getInstance().postFrameCallback {
                Choreographer.getInstance().postFrameCallback { drawn.countDown() }
            }
        }
        assertTrue("家電操作シートの描画が完了しません。", drawn.await(2, TimeUnit.SECONDS))
        SystemClock.sleep(120)
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(instrumentation.targetContext.getExternalFilesDir(null), name).outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }

    private class Fixture {
        val signal = RemoSignal("us", 38, listOf(9000, 4500, 560, 560, 560, 1690, 560))
        val action = IrRemoteAction(UUID.randomUUID().toString(), "点灯", signal, IrPlaybackMode.ORIGINAL)
        val device = IrRemoteDevice(UUID.randomUUID().toString(), "書斎ライト", "照明", listOf(action), "fixture-unknown-model")
        val revision = remoteControlDeviceRevision(device)
        val calls = AtomicInteger(); val active = AtomicInteger(); val stateWrites = AtomicInteger()
        val modelCalls = AtomicInteger()
        val signals = CopyOnWriteArrayList<RemoSignal>()
        private val coordinator = RemoteControlCoordinator()
        @Volatile var onTransmit: (() -> Unit)? = null

        fun api(isActive: () -> Boolean): RemoteControlApi = RemoteControlApi(RemoteControlPorts(
            loadDevices = { listOf(device) }, capabilities = { PhoneIrCapabilities(true, listOf(38_000..38_000)) },
            transmit = { requested ->
                calls.incrementAndGet(); active.incrementAndGet()
                try { onTransmit?.invoke(); signals += requested.copy(data = requested.data.toList()) }
                finally { active.decrementAndGet() }
            },
            loadAcState = { ToshibaAcSavedState(ToshibaAcState()) }, saveAcState = { _, _ -> stateWrites.incrementAndGet(); Unit },
            loadAcAuxState = { ToshibaAcAuxSavedState() }, saveAcAuxState = { _, _ -> stateWrites.incrementAndGet(); Unit },
            isRequestValid = isActive,
        ), coordinator)

        fun scriptedModel(): RemoteControlChatModel = RemoteControlChatModel { prompt ->
            when (modelCalls.incrementAndGet()) {
                1 -> listDevices()
                2 -> plan("list_actions", JSONObject().put("device_id",
                    latestToolResult(prompt).getJSONArray("devices").getJSONObject(0).getString("device_id")))
                3 -> latestToolResult(prompt).let { result ->
                    plan("press", JSONObject().put("device_id", result.getString("device_id"))
                        .put("operation_id", result.getJSONArray("operations").getJSONObject(0).getString("operation_id"))
                        .put("device_revision", result.getString("device_revision")))
                }
                else -> error("A write is terminal; the planner must never fabricate a completion response.")
            }
        }

        private fun latestToolResult(prompt: String): JSONObject {
            val history = JSONArray(prompt.substringAfter("今回の読み取り履歴（実測状態・接続鍵・原波形は含みません）: ")
                .lineSequence().first())
            return history.getJSONObject(history.length() - 1).getJSONObject("result")
        }

        fun listDevices(): String = plan("list_devices", JSONObject())
        private fun plan(tool: String, arguments: JSONObject): String = JSONObject().put("tool", tool).put("arguments", arguments).toString()
    }

    private companion object {
        const val SHEET = "remote-control-chat-sheet"
        const val INPUT = "remote-control-chat-input"
        const val RUN = "remote-control-chat-run"
        const val CANCEL = "remote-control-chat-cancel"
        const val CLOSE = "remote-control-chat-close"
        const val EXECUTION = "remote-control-chat-execution"
        const val STATUS = "remote-control-chat-status"
    }
}
