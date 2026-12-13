package io.github.ninbyo02.lami.ui.screens.home

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.ninbyo02.lami.tts.*
import io.github.ninbyo02.lami.ui.screens.settings.LiveConversationMicPreference
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Actual Compose panel with deterministic timestamps; no recording or audio playback. */
@RunWith(AndroidJUnit4::class)
class LiveConversationLatencyInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun liveControlsFollowTheDiagnosticPreferenceWithoutStartingTheMicrophone() {
        val preferences = SettingsPreferences(compose.activity.applicationContext)
        val latency = LiveConversationLatency { 1_100L }
        val before = runBlocking { preferences.liveConversationLatencyFlow.first() }
        try {
            runBlocking { preferences.setLiveConversationLatency(false) }
            compose.activity.runOnUiThread {
                compose.activity.setShowWhenLocked(true)
                compose.activity.setTurnScreenOn(true)
            }
            compose.setContent {
                MaterialTheme {
                    ChatLiveConversationControls(ChatLiveConversationConfig(
                        enabled = false, busy = false, microphone = LiveConversationMicPreference.AUTO,
                        onQuestion = { _, _, _ -> error("Recognition must remain disabled") },
                        latency = latency,
                    ), cameraReady = false, framesAt = { _, _ -> emptyList() })
                }
            }
            compose.onNodeWithTag("live-conversation-latency-panel").assertDoesNotExist()
            runBlocking { preferences.setLiveConversationLatency(true) }
            compose.waitUntil(5_000) {
                compose.onAllNodesWithTag("live-conversation-latency-panel").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("live-conversation-latency-panel").assertIsDisplayed()
            compose.runOnIdle {
                val turn = latency.begin(1_000, true)
                turn.mark("question_accepted", 1_100)
                turn.mark("audio_presented", 1_250)
            }
            compose.onNodeWithTag("live-conversation-latency-summary").assertTextContains("出力開始 250 ms", substring = true)
            runBlocking { preferences.setLiveConversationLatency(false) }
            compose.waitUntil(5_000) {
                compose.onAllNodesWithTag("live-conversation-latency-panel").fetchSemanticsNodes().isEmpty()
            }
        } finally { runBlocking { preferences.setLiveConversationLatency(before) } }
    }

    @Test fun measuredOutputHasAnExpandableBreakdownAndInterruptedTurnsKeepTheirStatus() {
        val latency = LiveConversationLatency { 1_100L }
        val turn = latency.begin(1_000L, true)
        turn.mark("question_accepted", 1_100)
        turn.beginPhase(LiveLatencyPhase.ANSWERING, 1_200)
        turn.mark("audio_presented", 2_500)
        turn.mark("cancelled", 2_600)
        compose.activity.runOnUiThread {
            compose.activity.setShowWhenLocked(true)
            compose.activity.setTurnScreenOn(true)
        }
        val report = latency.snapshot.value
        compose.setContent { MaterialTheme { LiveConversationLatencyPanel(report) } }
        compose.onNodeWithTag("live-conversation-latency-summary").assertTextContains("出力開始 1.50 秒／中断", substring = true)
        compose.onNodeWithTag("live-conversation-latency-breakdown").assertDoesNotExist()
        compose.onNodeWithTag("live-conversation-latency-details").performClick()
        compose.onNodeWithText("区切りから出力開始：1.50 秒").assertIsDisplayed()
        File(compose.activity.filesDir, "live-conversation-latency.png").outputStream().use {
            compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        compose.onNodeWithTag("live-conversation-latency-details").performClick()
        compose.onNodeWithTag("live-conversation-latency-breakdown").assertDoesNotExist()
    }

    @Test fun unknownOutputAndClearedMeasurementsAreShownWithoutFakeZeroes() {
        var report by mutableStateOf<LiveLatencySnapshot?>(LiveLatencySnapshot(
            LiveLatencyStatus.NO_AUDIO, null, emptyMap(), 0, 1, false, null, false,
        ))
        compose.activity.runOnUiThread {
            compose.activity.setShowWhenLocked(true)
            compose.activity.setTurnScreenOn(true)
        }
        compose.setContent { MaterialTheme { LiveConversationLatencyPanel(report) } }
        compose.onNodeWithTag("live-conversation-latency-summary").assertTextContains("読み上げなし", substring = true)
        compose.onNodeWithTag("live-conversation-latency-details").performClick()
        compose.onNodeWithText("出力開始：未計測").assertIsDisplayed()
        compose.onNodeWithText("区切りから出力開始：0 ms").assertDoesNotExist()
        compose.runOnIdle { report = null }
        compose.onNodeWithText("応答時間：次の発話から計測します。").assertIsDisplayed()
        compose.onNodeWithTag("live-conversation-latency-summary").assertDoesNotExist()
    }
}
