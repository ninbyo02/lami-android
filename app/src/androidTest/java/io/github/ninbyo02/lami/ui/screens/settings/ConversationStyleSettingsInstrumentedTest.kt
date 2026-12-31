package io.github.ninbyo02.lami.ui.screens.settings

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.ninbyo02.lami.conversation.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ConversationStyleSettingsInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun friendlyDraftSeparatesPersonaAndStyleAndPersists() {
        val context = compose.activity.applicationContext
        val prefs = SettingsPreferences(context)
        val original = runBlocking { prefs.conversationStyleFlow.first() }
        try {
            runBlocking { prefs.updateConversationStyle { ConversationStyleSettings() } }
            compose.setContent { MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { ConversationStyleSettingsSection(prefs) }
            } }
            val add = compose.onNodeWithTag("conversation-style-friendly-add")
            compose.waitUntil(5_000) { runCatching { add.assertExists() }.isSuccess }
            add.performScrollTo().performClick()
            compose.onNodeWithTag("conversation-style-editor-persona").performScrollTo().performTextReplacement("穏やかな性格。")
            compose.onNodeWithTag("conversation-style-editor-local-persona").performScrollTo().performTextReplacement("穏やか。")
            compose.onNodeWithTag("conversation-style-editor-save").performClick()
            compose.waitUntil(5_000) { runBlocking { prefs.conversationStyleFlow.first().presets.size == 1 } }
            val saved = runBlocking { SettingsPreferences(context).conversationStyleFlow.first() }.resolve().custom!!
            assertEquals("穏やかな性格。", saved.persona.prompt)
            assertEquals("穏やか。", saved.persona.localPrompt)
            assertTrue(saved.instruction(true).startsWith("穏やか。\n\n"))
            assertTrue(saved.instruction(true).contains(saved.localPrompt))
        } finally {
            runBlocking { prefs.updateConversationStyle { original } }
        }
    }

    @Test fun registeredModelSelectionAndPersistence() {
        val prefs = SettingsPreferences(compose.activity.applicationContext)
        val original = runBlocking { prefs.conversationStyleFlow.first() }
        val model = ConversationStyleModelTarget(
            requireNotNull(ConversationStyleSettings.localIdentity("/registered/model.litertlm")),
            "登録モデル試験", "LiteRT-LM", true,
        )
        try {
            runBlocking { prefs.updateConversationStyle { ConversationStyleSettings() } }
            compose.setContent { MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ConversationStyleSettingsSection(prefs, localTargetsOverride = listOf(model))
                }
            } }
            val add = compose.onNodeWithText("モデル別設定を追加・更新")
            compose.waitUntil(5_000) { runCatching { add.assertExists() }.isSuccess }
            add.performScrollTo().performClick()
            compose.onNodeWithTag("conversation-style-model-picker").performScrollTo().performClick()
            compose.onNodeWithText(model.label).performClick()
            compose.onNodeWithTag("conversation-style-override-model_standard").performScrollTo().performClick()
            compose.onNodeWithTag("conversation-style-override-save").performClick()
            compose.waitUntil(5_000) { runBlocking { prefs.conversationStyleFlow.first().resolveForModel(model.identity).id == MODEL_STANDARD_STYLE } }
            val saved = runBlocking { prefs.conversationStyleFlow.first() }
            assertEquals(model.label, saved.modelLabels[model.identity.key])
            assertEquals(NEUTRAL_STYLE, saved.resolve().id)
        } finally {
            runBlocking { prefs.updateConversationStyle { original } }
        }
    }

    @Test fun selectAndCreateAndPersist() {
        val context = compose.activity.applicationContext
        val prefs = SettingsPreferences(context)
        val original = runBlocking { prefs.conversationStyleFlow.first() }
        try {
            runBlocking { prefs.updateConversationStyle { ConversationStyleSettings() } }
            compose.setContent { MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { ConversationStyleSettingsSection(prefs) }
            } }
            val standard = compose.onNodeWithTag("conversation-style-model_standard")
            compose.waitUntil(5_000) { runCatching { standard.assertExists() }.isSuccess }
            standard.performScrollTo().performClick()
            compose.waitUntil(5_000) { runBlocking { prefs.conversationStyleFlow.first().selected == MODEL_STANDARD_STYLE } }
            compose.onNodeWithTag("conversation-style-custom-add").performScrollTo().performClick()
            compose.onNodeWithTag("conversation-style-editor-name").performTextReplacement("UI試験")
            compose.onNodeWithTag("conversation-style-editor-prompt").performTextReplacement("要点だけ説明する。")
            compose.onNodeWithTag("conversation-style-editor-local").performTextReplacement("要点だけ。")
            compose.onNodeWithTag("conversation-style-editor-save").performClick()
            compose.waitUntil(5_000) {
                runBlocking { SettingsPreferences(context).conversationStyleFlow.first().presets.size == 1 }
            }
            val saved = runBlocking { SettingsPreferences(context).conversationStyleFlow.first() }
            assertEquals("UI試験", saved.presets.single().name)
            assertEquals("要点だけ。", saved.resolve().custom?.instruction(true))
            assertEquals("要点だけ説明する。", saved.resolve().custom?.instruction(false))
            compose.onNodeWithText("ニュートラル（推奨）").performScrollTo().performClick()
            compose.waitUntil(5_000) { runBlocking { prefs.conversationStyleFlow.first().selected == NEUTRAL_STYLE } }
            assertEquals(1, runBlocking { prefs.conversationStyleFlow.first().presets.size })
        } finally {
            runBlocking { prefs.updateConversationStyle { original } }
        }
    }
}
