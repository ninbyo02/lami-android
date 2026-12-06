package io.github.ninbyo02.lami.ui.components

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.viewmodels.LamiState
import io.github.ninbyo02.lami.viewmodels.LamiStatus
import io.github.ninbyo02.lami.viewmodels.ModelInfo
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import io.github.ninbyo02.lami.viewmodels.StrataConnectionSettings
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class CodexExecutionControlInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun toggleKeepsTheServiceAndModelWhileTheHeaderShowsItsMode() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val settings = SettingsPreferences(context)
        settings.saveRemoteProvider(RemoteProvider.STRATA)
        settings.saveStrataConnectionSettings(StrataConnectionSettings("http://127.0.0.1:9/v1", "source-fixture"))
        settings.saveCodexConnectionSettings(StrataConnectionSettings("http://127.0.0.1:18081/v1", "bridge-fixture"))
        settings.saveCodexEnabled(false)
        val selections = AtomicInteger()
        compose.setContent {
            MaterialTheme {
                Column {
                    HeaderStatusText("chosen-qwen", InferenceTarget.SERVER, null, LamiStatus.READY, LamiState.Idle, {})
                    LamiAvatar(baseUrl = "http://127.0.0.1:9/v1", selectedModel = "chosen-qwen", lastError = null,
                        lamiStatus = LamiStatus.READY, lamiState = LamiState.Idle,
                        availableModels = listOf(ModelInfo("chosen-qwen")),
                        onSelectModel = { selections.incrementAndGet() }, openControlRequestKey = 1)
                }
            }
        }
        compose.onNodeWithTag("codexExecutionToggle").assertIsDisplayed().assertIsOff().performClick()
        compose.waitUntil(5_000) { runBlocking { settings.codexExecutionSettingsFlow.first().enabled } }
        compose.onNodeWithTag("codexExecutionToggle").assertIsOn()
        compose.onNodeWithTag("inferenceServiceStatus").assertTextEquals("Strata · Codex ON")
        assertEquals(RemoteProvider.STRATA, settings.remoteProviderFlow.first())
        assertEquals("source-fixture", settings.remoteConnectionSettingsFlow.first().apiKey)
        assertEquals(0, selections.get())
        compose.onNodeWithTag("codexExecutionToggle").performClick()
        compose.waitUntil(5_000) { runBlocking { !settings.codexExecutionSettingsFlow.first().enabled } }
        compose.onNodeWithTag("inferenceServiceStatus").assertTextEquals("Strata · Codex OFF")
        assertEquals(0, selections.get())
        assertEquals(RemoteProvider.STRATA, settings.remoteProviderFlow.first())
    }
}
