package io.github.ninbyo02.lami.ui.screens.settings

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.ninbyo02.lami.tts.ANDROID_VOICE_MODEL_ID
import io.github.ninbyo02.lami.tts.LamiSupertonicNpuBundle
import io.github.ninbyo02.lami.tts.QWEN_LAMI_GPU_VOICE_MODEL_ID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LiveConversationSettingsInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun earlyPlaybackIsOptInAndOnlyEditableForSupportedReadAloud() {
        val context = compose.activity.applicationContext
        val preferences = SettingsPreferences(context)
        val originalReadAloud = runBlocking { preferences.liveConversationReadAloudFlow.first() }
        val originalVoice = runBlocking { preferences.ttsVoiceModelIdFlow.first() }
        val originalEarlyPlayback = runBlocking { preferences.liveConversationEarlyPlaybackFlow.first() }
        try {
            assertFalse(originalEarlyPlayback)
            runBlocking {
                preferences.setLiveConversationReadAloud(true)
                preferences.setTtsVoiceModelId(ANDROID_VOICE_MODEL_ID)
            }
            compose.setContent { MaterialTheme { LiveConversationSettingsSection(preferences) } }
            val row = compose.onNodeWithTag("live-conversation-early-playback")
            row.assertIsNotEnabled()

            runBlocking { preferences.setTtsVoiceModelId(QWEN_LAMI_GPU_VOICE_MODEL_ID) }
            compose.waitUntil(5_000) { runCatching { row.assertIsEnabled() }.isSuccess }
            row.performSemanticsAction(SemanticsActions.OnClick)
            val reopenedPreferences = SettingsPreferences(context)
            // Keep the Compose clock advancing while the row's coroutine persists its change.
            compose.waitUntil(5_000) {
                runBlocking { reopenedPreferences.liveConversationEarlyPlaybackFlow.first() }
            }
            runBlocking { preferences.setLiveConversationReadAloud(false) }
            compose.waitUntil(5_000) { runCatching { row.assertIsNotEnabled() }.isSuccess }
            runBlocking {
                preferences.setTtsVoiceModelId(LamiSupertonicNpuBundle.MODEL_ID)
                preferences.setLiveConversationReadAloud(true)
            }
            compose.waitUntil(5_000) { runCatching { row.assertIsEnabled() }.isSuccess }
            row.performSemanticsAction(SemanticsActions.OnClick)
            compose.waitUntil(5_000) {
                !runBlocking { reopenedPreferences.liveConversationEarlyPlaybackFlow.first() }
            }
        } finally {
            runBlocking {
                preferences.setLiveConversationReadAloud(originalReadAloud)
                preferences.setTtsVoiceModelId(originalVoice)
                preferences.setLiveConversationEarlyPlayback(originalEarlyPlayback)
            }
        }
    }
}
