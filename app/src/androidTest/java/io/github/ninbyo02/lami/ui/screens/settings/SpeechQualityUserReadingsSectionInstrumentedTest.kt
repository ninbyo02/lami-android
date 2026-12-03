package io.github.ninbyo02.lami.ui.screens.settings

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.tts.SpeechQualityUserCase
import io.github.ninbyo02.lami.tts.SpeechQualityUserCheck
import io.github.ninbyo02.lami.tts.SpeechQualityUserProgress
import io.github.ninbyo02.lami.tts.SpeechQualityUserEvidence
import io.github.ninbyo02.lami.tts.SpeechQualityPhones
import io.github.ninbyo02.lami.tts.SpeechQualityWave
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SpeechQualityUserReadingsSectionInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val checks = listOf(
        SpeechQualityUserCheck("one", "signature1", "Nature Remo", "ねいちゃーりも", listOf(SpeechQualityUserCase("単語", "Nature Remo", "", "")),
            status = "verified", detail = "保存した読みを確認しました。"),
        SpeechQualityUserCheck("two", "signature2", "17日", "じゅうしちにち", listOf(SpeechQualityUserCase("単語", "17日", "", "")),
            status = "deferred", detail = "読みを確実に判定できないため、保存した読みを保持します。"),
        SpeechQualityUserCheck("three", "signature3", "描写", "びょうしゃ", listOf(
            SpeechQualityUserCase("単語", "描写", "", ""), SpeechQualityUserCase("例文1", "「描写」です。", "「", "」です。"),
            SpeechQualityUserCase("例文2", "「描写」についておはなしします。", "「", "」についておはなしします。"))),
    )

    @Test fun showsEveryImportedWordAndExplainsThatARecheckKeepsSavedReadings() {
        var requests = 0
        compose.setContent { MaterialTheme { Surface(Modifier.fillMaxSize()) {
            Column(Modifier.systemBarsPadding().padding(16.dp).verticalScroll(rememberScrollState())) {
                SpeechQualityUserChecksSection(checks, 3, true) { requests++ }
            }
        } } }
        compose.onNodeWithTag("speech-quality-user-counts").assertTextEquals("保存済み 3 語 ／ 取り込み 3 語 ／ 未検査 1 語")
        compose.onNodeWithTag("speech-quality-user-list-toggle").performClick()
        for (check in checks) compose.onNodeWithTag("speech-quality-user-item-${check.ruleId}").performScrollTo()
        compose.onNodeWithText("17日 → じゅうしちにち").performScrollTo()
        compose.onNodeWithTag("speech-quality-user-recheck-all").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, requests) }
        compose.onNodeWithText("登録語の検査").performScrollTo()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val file = instrumentation.targetContext.getExternalFilesDir(null)!!.resolve("speech-quality-user-checks.png")
        instrumentation.uiAutomation.takeScreenshot().let { bitmap ->
            checkNotNull(bitmap)
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }

    @Test fun recheckIsDisabledWhenSpeechIsBusyOrTheDictionaryIsEmpty() {
        val registered = mutableStateOf(3)
        val canRecheck = mutableStateOf(false)
        compose.setContent { MaterialTheme { SpeechQualityUserChecksSection(checks, registered.value, canRecheck.value) {} } }
        compose.onNodeWithTag("speech-quality-user-recheck-all").assertIsNotEnabled()
        compose.runOnIdle { registered.value = 0; canRecheck.value = true }
        compose.onNodeWithTag("speech-quality-user-recheck-all").assertIsNotEnabled()
    }

    @Test fun distinguishesResumingFromUninspectedAndShowsTheActualFailureDetails() {
        val evidence = SpeechQualityUserEvidence(0, 0, "物語", "モ|ノ|ガ|タ|リ", "m o n o g a t a r i",
            SpeechQualityPhones("m o n o g a r i", .94f, .8f), SpeechQualityWave(24_000, .4f, .15f, 0, 40, 360f, 0),
            140, 130, listOf("reading_missing"))
        val resumed = checks[2].copy(ruleId = "resume", word = "物語", reading = "ものがたり",
            detail = "単語で音の抜けの疑いがあります。別の候補を検査します。",
            progress = SpeechQualityUserProgress(baseline = listOf(evidence), last = evidence,
                failures = mapOf("reading_missing" to 1), rendered = 1))
        compose.setContent { MaterialTheme { Surface(Modifier.fillMaxSize()) {
            Column(Modifier.systemBarsPadding().padding(16.dp).verticalScroll(rememberScrollState())) {
                SpeechQualityUserChecksSection(listOf(resumed), 1, true) {}
            }
        } } }
        compose.onNodeWithTag("speech-quality-user-counts").assertTextEquals("保存済み 1 語 ／ 取り込み 1 語 ／ 未検査 0 語")
        compose.onNodeWithTag("speech-quality-user-resuming").assertExists()
        compose.onNodeWithTag("speech-quality-user-list-toggle").performClick()
        compose.onNodeWithText("再検査待ち ／ 3条件").performScrollTo().assertExists()
        compose.onNodeWithTag("speech-quality-user-detail-resume").performScrollTo().performClick()
        compose.onNodeWithText("文字起こし：物語").performScrollTo().assertExists()
        compose.onNodeWithText("音素認識の確信度：94％").performScrollTo().assertExists()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val file = instrumentation.targetContext.getExternalFilesDir(null)!!.resolve("speech-quality-user-details.png")
        instrumentation.uiAutomation.takeScreenshot().let { bitmap ->
            checkNotNull(bitmap); file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
        }
    }
}
