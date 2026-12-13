package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import io.github.ninbyo02.lami.MainActivity
import io.github.ninbyo02.lami.R
import org.junit.Rule
import org.junit.Test

class DriveLiteVerificationInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun chatToolsVerifiesAndCorrectsDecimalClaimsThenRejectsMalformedInput() {
        openFromChatTools()
        replace("drive_lite_left", "0.1")
        replace("drive_lite_right", "0.2")
        replace("drive_lite_claimed", "0.3")
        verify()
        assertStatus(R.string.drive_lite_verified)
        assertExpected("0.3")

        replace("drive_lite_claimed", "0.31")
        compose.onNodeWithTag("drive_lite_status").assertDoesNotExist()
        verify()
        assertStatus(R.string.drive_lite_corrected)
        assertExpected("0.3")

        replace("drive_lite_claimed", "?")
        verify()
        assertStatus(R.string.drive_lite_could_not_verify)
        compose.onNodeWithTag("drive_lite_expected").assertDoesNotExist()

        replace("drive_lite_claimed", "0.3" + " ".repeat(126))
        verify()
        assertStatus(R.string.drive_lite_could_not_verify)
        compose.onNodeWithTag("drive_lite_expected").assertDoesNotExist()
    }

    @Test
    fun chatToolsVerifiesUnitConversionAndThreshold() {
        openFromChatTools()
        selectKind("drive_lite_kind_conversion")
        replace("drive_lite_value", "150")
        replace("drive_lite_claimed", "1.5")
        verify()
        assertStatus(R.string.drive_lite_verified)
        assertExpected("1.5")

        selectKind("drive_lite_kind_threshold")
        replace("drive_lite_value", "1.49")
        replace("drive_lite_limit", "1.50")
        verify()
        assertStatus(R.string.drive_lite_verified)

        replace("drive_lite_value", "1.50")
        verify()
        assertStatus(R.string.drive_lite_corrected)
        assertExpected(compose.activity.getString(R.string.drive_lite_false))
    }

    private fun openFromChatTools() {
        val tools = compose.onNodeWithContentDescription("Tools")
        compose.waitUntil(timeoutMillis = 15_000) { tools.isDisplayed() }
        tools.performClick()
        visibleNode("drive_lite_open").performClick()
        visibleNode("drive_lite_dialog")
    }

    private fun replace(tag: String, value: String) {
        visibleNode(tag).performTextReplacement(value)
    }

    private fun selectKind(tag: String) {
        visibleNode("drive_lite_kind").performClick()
        visibleNode(tag).performClick()
    }

    private fun verify() {
        visibleNode("drive_lite_verify").performClick()
    }

    private fun assertStatus(resource: Int) {
        visibleNode("drive_lite_status").assertTextEquals(compose.activity.getString(resource))
    }

    private fun assertExpected(value: String) {
        visibleNode("drive_lite_expected")
            .assertTextEquals(compose.activity.getString(R.string.drive_lite_expected, value))
    }

    private fun visibleNode(tag: String) = compose.onNodeWithTag(tag).let { node ->
        if (!node.isDisplayed()) node.performScrollTo()
        node.assertIsDisplayed()
    }
}
