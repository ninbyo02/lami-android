package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.lifecycle.Lifecycle
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import io.github.ninbyo02.lami.tts.LiveConversationSpeech
import io.github.ninbyo02.lami.ui.screens.settings.LiveConversationMicPreference
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Actual dialog, input dispatch and listening loop; ASR and camera images are scripted. */
@RunWith(AndroidJUnit4::class)
class LiveConversationTouchLockInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val permissions: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)

    private class Capture(val callbacks: ChatLiveSpeechCallbacks) {
        val result = CompletableDeferred<ChatLiveSpeechResult>()
        @Volatile var closed = false
        fun say(text: String) = runBlocking {
            callbacks.onListening(); callbacks.audioFeedback.onEchoCancellationReady(true)
            callbacks.onSpeechStart(); callbacks.onPartialTranscript(text); callbacks.onSpeechEnd()
            result.complete(ChatLiveSpeechResult.Recognized(text))
        }
    }
    private class Recognition : ChatLiveSpeechRecognition {
        val captures = Channel<Capture>(Channel.UNLIMITED)
        override suspend fun recognize(callbacks: ChatLiveSpeechCallbacks): ChatLiveSpeechResult {
            val capture = Capture(callbacks)
            captures.send(capture)
            return try { capture.result.await() } finally { capture.closed = true }
        }
    }
    private class Voice : LiveConversationSpeech {
        override val isSpeaking = MutableStateFlow(false)
        override val offlineVoiceAvailable = MutableStateFlow<Boolean?>(true)
        var stops = 0
        override fun speak(text: String) = Unit
        override fun stop() { stops++ }
        override fun shutdown() = Unit
    }
    private inner class Fixture {
        val recognition = Recognition()
        val voice = Voice()
        val camera = LiveConversationCamera()
        val questions = mutableListOf<String>()
        var visible by mutableStateOf(true)
        var answer by mutableStateOf<String?>(null)
        var speaking by mutableStateOf(false)
        var dismissals = 0
        var previewStarts = 0
        var previewStops = 0
        lateinit var dialogView: View
        fun show() {
            compose.activity.runOnUiThread { compose.activity.setShowWhenLocked(true); compose.activity.setTurnScreenOn(true) }
            compose.setContent {
                MaterialTheme {
                    if (visible) ChatLiveCameraDialog(
                        onDismiss = { dismissals++; visible = false }, onFramesSelected = {}, maxFrames = 1,
                        recognition = recognition,
                        conversation = ChatLiveConversationConfig(
                            enabled = true, busy = false, microphone = LiveConversationMicPreference.AUTO,
                            onQuestion = { _, text, _ -> questions += text; answer = "${questions.size}件目の回答です。"; true },
                            answer = answer, speaking = speaking, camera = camera, backchannelVoice = voice,
                        ),
                        previewContent = {
                            val view = LocalView.current
                            SideEffect { dialogView = view }
                            DisposableEffect(Unit) {
                                previewStarts++
                                camera.offer(ChatLiveCameraFrame(byteArrayOf(1), SystemClock.elapsedRealtime()), camera.epoch)
                                onDispose { previewStops++ }
                            }
                            Text("テスト用のカメラ映像")
                        },
                    )
                }
            }
            compose.onNodeWithTag(PANEL).assertIsDisplayed()
        }
        fun nextCapture(): Capture {
            var result: Capture? = null
            compose.waitUntil(5_000) {
                while (result == null) {
                    val next = recognition.captures.tryReceive().getOrNull() ?: break
                    if (!next.closed && !next.result.isCompleted) result = next
                }
                result != null
            }
            return requireNotNull(result)
        }
        fun close() {
            compose.mainClock.autoAdvance = true
            compose.runOnIdle { visible = false; camera.close() }
            compose.waitForIdle()
        }
    }

    @Test fun lockedTouchesAndBackCannotEndTheConversationAndSpeechContinues() {
        val f = Fixture(); f.show()
        try {
            val first = f.nextCapture()
            val end = compose.onNodeWithTag("chat-live-conversation-end").fetchSemanticsNode().boundsInRoot.center
            val toggle = compose.onNodeWithTag("live-camera-toggle").fetchSemanticsNode().boundsInRoot.center
            compose.onNodeWithTag("live-conversation-lock").performClick()
            compose.onNodeWithTag(LOCKED).assertIsDisplayed()
            val panel = compose.onNodeWithTag(PANEL)
            val origin = panel.fetchSemanticsNode().boundsInRoot.topLeft
            panel.performTouchInput { click(end - origin); click(toggle - origin); swipe(Offset(50f, 200f), Offset(50f, 400f)) }
            Espresso.pressBackUnconditionally()
            compose.onNodeWithTag(LOCKED).assertIsDisplayed()
            compose.onNodeWithTag("live-conversation-end-confirmation").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(0, f.dismissals); assertFalse(f.camera.enabled); assertFalse(first.closed)
                first.say("明日の天気を教えて")
            }
            compose.waitUntil(5_000) { f.questions.size == 1 }
            val next = f.nextCapture()
            compose.runOnIdle { next.say("ありがとう") }
            compose.waitUntil(5_000) { f.questions.size == 2 }
            compose.onNodeWithTag(LOCKED).assertIsDisplayed()
            compose.runOnIdle { assertEquals(0, f.voice.stops); assertEquals(0, f.dismissals) }
            saveScreenshot()
        } finally { f.close() }
    }

    @Test fun tapsAndSeparateShortHoldsDoNotUnlockButAContinuousTwoSecondHoldDoes() {
        val f = Fixture(); f.show()
        try {
            compose.onNodeWithTag("live-conversation-lock").performClick()
            compose.onNodeWithTag("live-conversation-unlock").performTouchInput { click() }
            compose.onNodeWithTag(LOCKED).assertIsDisplayed()
            compose.mainClock.autoAdvance = false
            pressUnlock()
            elapseHold(1_100)
            releaseUnlock()
            compose.onNodeWithTag(LOCKED).assertIsDisplayed()
            assertEquals(0f, unlockProgress(), 0.01f)
            pressUnlock()
            elapseHold(1_100)
            compose.onNodeWithTag(LOCKED).assertIsDisplayed()
            assertTrue(unlockProgress() in 0.4f..0.8f)
            // A new answer must not recreate the lock or cancel the current hold.
            compose.activity.runOnUiThread { f.answer = "長押し中にも回答を更新します。" }
            compose.mainClock.advanceTimeByFrame()
            elapseHold(1_050)
            releaseUnlock()
            compose.mainClock.autoAdvance = true
            compose.onNodeWithTag(LOCKED).assertDoesNotExist()
            compose.onNodeWithTag("chat-live-conversation-end").assertIsEnabled()
            compose.onNodeWithTag("chat-live-conversation-end").performClick()
            compose.onNodeWithTag("live-conversation-end-confirmation").assertIsDisplayed()
            compose.runOnIdle { assertEquals(0, f.dismissals) }
            compose.onNodeWithText("会話を続ける").performClick()
            compose.onNodeWithTag(PANEL).assertIsDisplayed()
            compose.onNodeWithTag("chat-live-conversation-end").performClick()
            compose.onNodeWithTag("live-conversation-end-confirm").performClick()
            compose.runOnIdle { assertEquals(1, f.dismissals) }
        } finally { f.close() }
    }

    @Test fun cancelledHoldsAndLeavingTheAppCannotProduceALateUnlock() {
        val f = Fixture(); f.show()
        try {
            compose.onNodeWithTag("live-conversation-lock").performClick()
            compose.onNodeWithTag(LOCKED).assertIsDisplayed()
            compose.mainClock.autoAdvance = false
            pressUnlock()
            elapseHold(1_000)
            compose.onNodeWithTag(PANEL).performTouchInput { moveTo(Offset(-100f, -100f)); up() }
            compose.mainClock.advanceTimeByFrame()
            elapseHold(1_100)
            compose.onNodeWithTag(LOCKED).assertIsDisplayed()
            pressUnlock()
            elapseHold(1_000)
            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.mainClock.advanceTimeByFrame()
            elapseHold(1_100)
            compose.onNodeWithTag(LOCKED).assertIsDisplayed()
            assertEquals(0f, unlockProgress(), 0.01f)
            // Clean up the injected pointer only after checking for a late unlock.
            compose.onNodeWithTag(PANEL).performTouchInput { cancel() }
            compose.runOnIdle { assertEquals(0, f.dismissals) }
        } finally { f.close() }
    }

    @Test fun lockingRetainsTheCameraAndReplyAndRestoresScreenTimeoutAfterClosing() {
        val f = Fixture()
        f.camera.request(true); f.speaking = true; f.voice.isSpeaking.value = true
        f.show()
        try {
            compose.runOnIdle { assertEquals(1, f.previewStarts); assertTrue(f.dialogView.keepScreenOn) }
            compose.onNodeWithTag("live-conversation-lock").performClick()
            compose.onNodeWithTag(LOCKED).assertIsDisplayed()
            compose.mainClock.autoAdvance = false
            pressUnlock(); elapseHold(2_100); releaseUnlock()
            compose.mainClock.autoAdvance = true
            compose.onNodeWithTag(LOCKED).assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(1, f.previewStarts); assertEquals(0, f.previewStops)
                assertTrue(f.camera.enabled); assertTrue(f.voice.isSpeaking.value); assertEquals(0, f.voice.stops)
            }
            val view = f.dialogView
            f.close()
            assertFalse(view.keepScreenOn)
        } finally { f.close() }
    }

    @Test fun outsideTapsDoNotDismissAndUnlockedBackRequiresConfirmation() {
        var dismissals = 0
        compose.setContent { MaterialTheme { LiveConversationDialogFrame(true, { dismissals++ }) { Text("会話中") } } }
        compose.onNodeWithTag(PANEL).assertIsDisplayed()
        val metrics = compose.activity.windowManager.currentWindowMetrics
        val insets = metrics.windowInsets.getInsets(WindowInsets.Type.systemBars())
        val x = metrics.bounds.exactCenterX()
        val y = (metrics.bounds.bottom - insets.bottom - 8).toFloat()
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val now = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(now, SystemClock.uptimeMillis(), action, x, y, 0)
            try { assertTrue(automation.injectInputEvent(event, true)) } finally { event.recycle() }
        }
        compose.onNodeWithTag("live-conversation-end-confirmation").assertDoesNotExist()
        Espresso.pressBackUnconditionally()
        compose.onNodeWithTag("live-conversation-end-confirmation").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, dismissals) }
        compose.onNodeWithText("会話を続ける").performClick()
        compose.onNodeWithTag(PANEL).assertIsDisplayed()
    }

    @Test fun cameraOnlyStillClosesImmediatelyWithoutALockButton() {
        var visible by mutableStateOf(true)
        compose.setContent { MaterialTheme { if (visible) LiveConversationDialogFrame(false, { visible = false }) { Text("カメラ") } } }
        compose.onNodeWithTag("live-conversation-lock").assertDoesNotExist()
        compose.onNodeWithTag("chat-live-camera-close").performClick()
        compose.onNodeWithTag("chat-live-camera-panel").assertDoesNotExist()
        compose.onNodeWithTag("live-conversation-end-confirmation").assertDoesNotExist()
    }

    private fun pressUnlock() {
        val panel = compose.onNodeWithTag(PANEL)
        val center = compose.onNodeWithTag("live-conversation-unlock").fetchSemanticsNode().boundsInRoot.center -
            panel.fetchSemanticsNode().boundsInRoot.topLeft
        panel.performTouchInput { down(center) }
        compose.mainClock.advanceTimeByFrame()
    }
    private fun releaseUnlock() {
        compose.onNodeWithTag(PANEL).performTouchInput { up() }
        compose.mainClock.advanceTimeByFrame()
    }
    private fun elapseHold(millis: Long) {
        // Verify physical elapsed time as well as Compose time; animation settings cannot shorten it.
        SystemClock.sleep(millis)
        compose.mainClock.advanceTimeBy(millis)
    }
    private fun unlockProgress(): Float = compose.onNodeWithTag("live-conversation-unlock-progress", useUnmergedTree = true)
        .fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current

    private fun saveScreenshot() {
        compose.waitForIdle()
        SystemClock.sleep(120)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(instrumentation.targetContext.getExternalFilesDir(null), "live-conversation-touch-lock.png")
                .outputStream().use { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }

    companion object {
        private const val PANEL = "chat-live-conversation-panel"
        private const val LOCKED = "live-conversation-touch-lock"
    }
}
