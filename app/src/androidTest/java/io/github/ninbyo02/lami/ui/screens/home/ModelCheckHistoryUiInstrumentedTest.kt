package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.content.ContextWrapper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.onChildren
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ModelCheckHistoryUiInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val namespace = "history_ui_${UUID.randomUUID()}_"
    private val subject = ModelCheckSubject.remote(RemoteProvider.LEMONADE,
        "http://history.invalid:13305/api/v1/chat/completions", "Gemma fixture", "current-config")
    private val preferences = mutableSetOf<String>()
    private val context by lazy { object : ContextWrapper(compose.activity) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int) =
            baseContext.getSharedPreferences(namespace + name, mode).also { preferences += namespace + name }
    } }

    @After fun cleanUp() { preferences.forEach { compose.activity.deleteSharedPreferences(it) } }

    @Test
    fun showsSavedFailuresAndKeepsPreviousConfigurationsSeparate() {
        val store = ModelCheckHistoryStore(context)
        store.record(subject, ModelCheckHistoryEntry(id = "old", feature = ModelCheckFeature.IMAGE,
            outcome = ModelCheckOutcome.PASSED, checkedAtMs = 1_000, configurationKey = "old-config"))
        store.record(subject, ModelCheckHistoryEntry(id = "failed", feature = ModelCheckFeature.TOOLS,
            outcome = ModelCheckOutcome.FAILED, checkedAtMs = 2_000, detail = "通信エラー"))
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                MaterialTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) { ModelCheckHistoryPanel(subject) }
                }
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("通信エラー")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("model-check-history-summary-IMAGE").onChildren()[1].assertTextContains("記録なし")
        compose.onNodeWithTag("model-check-history-toggle").performScrollTo().performClick()
        compose.onNodeWithText("以前の実行設定", substring = true).performScrollTo().assertExists()
        compose.onNodeWithTag("model-check-history-entry-old").assertExists()
        assertEquals(2, ModelCheckHistoryStore(context).read(subject).size)
    }
}
