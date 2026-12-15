package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import io.github.ninbyo02.lami.MainActivity
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.drive.Ozaki2HtpSession
import io.github.ninbyo02.lami.drive.ThreePhaseYBatchBackend
import io.github.ninbyo02.lami.drive.ThreePhaseYBatchDraft
import io.github.ninbyo02.lami.drive.parseThreePhaseYBatch
import io.github.ninbyo02.lami.drive.verifyThreePhaseYBatch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class ThreePhaseYBatchInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun opensBatchFromVerificationMenuAndShowsCorrections() {
        val tools = compose.onNodeWithContentDescription("Tools")
        compose.waitUntil(15_000) { tools.isDisplayed() }
        tools.performClick()
        compose.onNodeWithTag("drive_lite_open").performClick()
        compose.onNodeWithTag("drive_lite_three_phase_y_batch").performScrollTo().performClick()
        compose.onNodeWithTag("three_phase_y_batch_resistance").performScrollTo().performTextReplacement("6")
        compose.onNodeWithTag("three_phase_y_batch_reactance").performScrollTo().performTextReplacement("8")
        compose.onNodeWithTag("three_phase_y_batch_cases").performScrollTo()
            .performTextReplacement("200 115.47 11.55 7200\n380.5")
        compose.onNodeWithTag("three_phase_y_batch_verify").performClick()
        val summary = compose.onNodeWithText(compose.activity.getString(R.string.three_phase_y_batch_count, 1, 2))
        compose.waitUntil(15_000) { summary.isDisplayed() }
        compose.onNodeWithTag("three_phase_y_batch_backend").assertIsDisplayed()
        compose.onNodeWithTag("three_phase_y_batch_row_1").assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.three_phase_y_batch_answer, "115.47", "11.55", "2400"))
            .assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.three_phase_y_batch_answer, "219.68", "21.97", "8686.82"))
            .assertIsDisplayed()
    }

    @Test
    fun certifiedNpuBatchMatchesCpuOnSupportedHardware() {
        val context = compose.activity.applicationContext
        assumeTrue(Ozaki2HtpSession.isAvailable(context))
        runBlocking(Dispatchers.Default) {
            val input = (parseThreePhaseYBatch("6", "8", "200\n380.5 219.68 21.97 8686.82") as ThreePhaseYBatchDraft.Ready).input
            val result = requireNotNull(Ozaki2HtpSession.open(context)).use { verifyThreePhaseYBatch(input, true, it) }
            assertEquals(ThreePhaseYBatchBackend.NPU, result.backend)
            assertEquals(verifyThreePhaseYBatch(input, npuRequested = false).rows, result.rows)
        }
    }
}
