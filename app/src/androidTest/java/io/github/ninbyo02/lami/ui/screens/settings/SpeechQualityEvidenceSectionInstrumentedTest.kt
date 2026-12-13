package io.github.ninbyo02.lami.ui.screens.settings

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.tts.SpeechQualityReview
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class SpeechQualityEvidenceSectionInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val dark = InstrumentationRegistry.getArguments().getString("speechQualityReviewDark") == "true"
    private val reviews = (0..3).map {
        val (word, source) = if (it == 1) "ozaki2" to "今回はozaki2を使います。" else "人気" to "人気のない道です。"
        SpeechQualityReview("review-$it", word, source, source, emptyList(), 3, "evidence-$it")
    }

    private fun captureReviewExamples() {
        if (InstrumentationRegistry.getArguments().getString("speechQualityReviewCapture") != "true") return
        val directory = File(compose.activity.filesDir, "diagnostics/speech-quality-review-highlight-20261209").apply { mkdirs() }
        for ((index, name) in listOf(0 to "kanji", 1 to "identifier")) {
            val card = compose.onNodeWithTag("speech-quality-review-review-$index").performScrollTo()
            val bitmap = card.captureToImage().asAndroidBitmap()
            File(directory, "$name-${if (dark) "dark" else "light"}.png").outputStream().use {
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        }
    }

    @Test fun readingOnlyConfirmationHasNoScopeChoiceAndTheBatchDoesNotRefill() {
        val answers = mutableListOf<String>()
        val postponed = mutableListOf<String>()
        val remaining = mutableStateOf(reviews)
        var listens = 0
        compose.setContent { MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) { Surface { Column(Modifier.verticalScroll(rememberScrollState())) {
            SpeechQualityEvidenceSection(remaining.value, 9, 2, 1, 0, false, true, setOf("evidence-0"),
                onConfirm = { review, kana -> answers += kana; remaining.value = remaining.value.filterNot { it.id == review.id } },
                onPostpone = { id -> postponed += id; remaining.value = remaining.value.filterNot { it.id == id } }, onListen = { listens++ })
        } } } }
        compose.onNodeWithTag("speech-quality-review-toggle").performScrollTo().performClick()
        captureReviewExamples()
        compose.onNodeWithTag("speech-quality-review-save-review-0").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("speech-quality-review-everywhere-review-0").assertDoesNotExist()
        compose.onNodeWithTag("speech-quality-review-reading-review-0").performScrollTo().performTextInput("ひとけ")
        compose.runOnIdle { assertEquals(0, listens) }
        compose.onNodeWithTag("speech-quality-review-listen-review-0").performScrollTo().performClick()
        compose.onNodeWithTag("speech-quality-review-save-review-0").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf("ひとけ"), answers); assertEquals(1, listens) }
        compose.onNodeWithTag("speech-quality-review-review-3").assertDoesNotExist()
        compose.onNodeWithTag("speech-quality-review-later-review-1").performScrollTo().performClick()
        compose.onNodeWithTag("speech-quality-review-reading-review-2").performScrollTo().performTextInput("ひとけ")
        compose.onNodeWithTag("speech-quality-review-save-review-2").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("review-1"), postponed); assertEquals(2, answers.size) }
        compose.onNodeWithTag("speech-quality-review-review-3").assertDoesNotExist()
        compose.onNodeWithTag("speech-quality-review-listen-review-1").assertDoesNotExist()
    }

    @Test fun savingPreventsDuplicateAnswersAndConcurrentPlayback() {
        compose.setContent { MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) { Surface { Column(Modifier.verticalScroll(rememberScrollState())) {
            SpeechQualityEvidenceSection(reviews.take(1), 1, 0, 0, 1, true, false, setOf("evidence-0"),
                onConfirm = { _, _ -> error("Saving must disable answers") }, onPostpone = { error("Saving must disable postponement") },
                onListen = { error("Busy playback must disable another preview") })
        } } } }
        compose.onNodeWithTag("speech-quality-review-toggle").performScrollTo().performClick()
        compose.onNodeWithTag("speech-quality-review-save-review-0").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("speech-quality-review-later-review-0").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("speech-quality-review-listen-review-0").performScrollTo().assertIsNotEnabled()
    }
}
