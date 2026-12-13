package io.github.ninbyo02.lami.ui.screens.settings

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LiveConversationCameraSettingsInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @Test fun cameraStartPreferencePersistsWithoutChangingReadAloudOrDiagnostics() {
        val preferences = SettingsPreferences(compose.activity.applicationContext)
        val before = runBlocking { preferences.liveConversationCameraFlow.first() }
        val readAloud = runBlocking { preferences.liveConversationReadAloudFlow.first() }
        val latency = runBlocking { preferences.liveConversationLatencyFlow.first() }
        compose.activity.runOnUiThread { compose.activity.setShowWhenLocked(true); compose.activity.setTurnScreenOn(true) }
        try {
            compose.setContent { MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { LiveConversationSettingsSection(preferences) }
            } }
            compose.onNodeWithTag("live-conversation-camera").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            val reopened = SettingsPreferences(compose.activity.applicationContext)
            compose.waitUntil(5_000) { runBlocking { reopened.liveConversationCameraFlow.first() } != before }
            runBlocking {
                assertEquals(readAloud, reopened.liveConversationReadAloudFlow.first())
                assertEquals(latency, reopened.liveConversationLatencyFlow.first())
            }
        } finally { runBlocking { preferences.setLiveConversationCamera(before) } }
    }
}
