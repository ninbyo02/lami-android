package io.github.ninbyo02.lami.ui.screens.settings

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import io.github.ninbyo02.lami.tts.SpeechQualityPreviewState
import io.github.ninbyo02.lami.tts.SpeechQualityProfile
import io.github.ninbyo02.lami.tts.SpeechQualityRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SpeechQualityReadingEditorInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val rule = SpeechQualityRule("test", "test", "Nature Remo", "Nature Remo",
        SpeechQualityProfile("ねいちゃーりも", 7), "user", 1)

    @Test fun saveAndPreviewAndSavedRulePreviewUseOriginalWord() {
        val saves = mutableListOf<Triple<String, String, Boolean>>()
        val previews = mutableListOf<String>()
        compose.setContent {
            MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
                SpeechQualityReadingEditor(listOf(rule), true, true, false, SpeechQualityPreviewState(), null,
                    onSave = { word, kana, play -> saves += Triple(word, kana, play) },
                    onPreviewDraft = { _, _ -> },
                    onPreview = { previews += it.aliases.first() }, onStop = {}, onUndo = {})
            } }
        }
        compose.onNodeWithTag("speech-quality-save-preview").assertIsNotEnabled()
        compose.onNodeWithTag("speech-quality-source").performTextInput("Nature Remo")
        compose.onNodeWithTag("speech-quality-reading").performTextInput("ねいちゃーりも")
        compose.onNodeWithTag("speech-quality-save-preview").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(Triple("Nature Remo", "ねいちゃーりも", true)), saves) }
        compose.onNodeWithTag("speech-quality-save").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(false, saves.last().third) }
        compose.onNodeWithTag("speech-quality-preview-test").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("Nature Remo"), previews) }
    }

    @Test fun auditioningAnEnglishSuggestionLeavesTheDictionaryAndInputUnchangedUntilSelected() {
        val saves = mutableListOf<Triple<String, String, Boolean>>()
        val trials = mutableListOf<Pair<String, String>>()
        compose.setContent {
            MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
                SpeechQualityReadingEditor(emptyList(), true, true, false, SpeechQualityPreviewState(), null,
                    onSave = { word, kana, play -> saves += Triple(word, kana, play) },
                    onPreviewDraft = { word, kana -> trials += word to kana },
                    onPreview = {}, onStop = {}, onUndo = {})
            } }
        }
        compose.onNodeWithTag("speech-quality-source").performTextInput("NAS")
        compose.onNodeWithTag("speech-quality-suggestion-preview-なす").performScrollTo().assertIsEnabled().performClick()
        compose.onNodeWithTag("speech-quality-save").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(listOf("NAS" to "なす"), trials)
            assertTrue(saves.isEmpty())
        }
        compose.onNodeWithTag("speech-quality-suggestion-なす").performScrollTo().performClick()
        compose.onNodeWithTag("speech-quality-save").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(Triple("NAS", "なす", false)), saves) }
    }

    @Test fun stopIsAvailableAndAnotherPreviewIsDisabledWhileSpeaking() {
        var stopped = false
        val state = mutableStateOf(SpeechQualityPreviewState(busy = true, source = "Nature Remo", audioStarted = true))
        compose.setContent {
            MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
                SpeechQualityReadingEditor(listOf(rule), true, true, false, state.value, null,
                    onSave = { _, _, _ -> }, onPreview = {}, onUndo = {},
                    onStop = { stopped = true; state.value = SpeechQualityPreviewState(stopped = true) }, onPreviewDraft = { _, _ -> })
            } }
        }
        compose.onNodeWithTag("speech-quality-preview-test").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("speech-quality-preview-stop").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertTrue(stopped) }
        compose.onNodeWithTag("speech-quality-preview-test").performScrollTo().assertIsEnabled()
    }
}
