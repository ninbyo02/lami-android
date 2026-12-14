package io.github.ninbyo02.lami.ui.screens.settings

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class LiveConversationTurnTakingSettingsInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun theReplyPreparationSwitchPersists() {
        val context = compose.activity.applicationContext
        val preferences = SettingsPreferences(context)
        val preparation = LiveReplyPreparationPreference(context)
        val before = runBlocking { preparation.enabled.first() }
        try {
            runBlocking { preparation.setEnabled(false) }
            compose.setContent {
                MaterialTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) { LiveConversationSettingsSection(preferences) }
                }
            }
            val tag = "live-conversation-reply-preparation"
            val row = compose.onNodeWithTag(tag)
            val toggle = compose.onNode(hasAnyAncestor(hasTestTag(tag)) and isToggleable(), useUnmergedTree = true)
            row.performScrollTo().assertIsDisplayed()
            toggle.assertIsOff()
            row.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
            val reopened = LiveReplyPreparationPreference(context)
            compose.waitUntil(5_000) { runBlocking { reopened.enabled.first() } }
            toggle.assertIsOn()
        } finally {
            runBlocking { preparation.setEnabled(before) }
        }
    }

    @Test fun theComparisonSwitchPersists() {
        val context = compose.activity.applicationContext
        val preferences = SettingsPreferences(context)
        val comparison = LiveTurnComparisonPreferences(context)
        val before = runBlocking { comparison.enabled.first() }
        compose.activity.runOnUiThread {
            compose.activity.setShowWhenLocked(true)
            compose.activity.setTurnScreenOn(true)
        }
        try {
            runBlocking { comparison.setEnabled(false) }
            compose.setContent {
                MaterialTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) { LiveConversationSettingsSection(preferences) }
                }
            }
            val row = compose.onNodeWithTag("live-conversation-turn-comparison")
            val toggle = compose.onNode(
                hasAnyAncestor(hasTestTag("live-conversation-turn-comparison")) and isToggleable(),
                useUnmergedTree = true,
            )
            val reopened = LiveTurnComparisonPreferences(context)
            row.performScrollTo().assertIsDisplayed()
            toggle.assertIsOff()
            row.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
            compose.waitUntil(5_000) { runBlocking { reopened.enabled.first() } }
            toggle.assertIsOn()
        } finally {
            runBlocking { comparison.setEnabled(before) }
        }
    }

    @Test fun theSmartTurnWaitingSwitchPersistsIndependentlyOfComparison() {
        val context = compose.activity.applicationContext
        val preferences = SettingsPreferences(context)
        val timing = LiveTurnComparisonPreferences(context)
        val waitingBefore = runBlocking { timing.smartTurnWaiting.first() }
        val comparisonBefore = runBlocking { timing.enabled.first() }
        compose.activity.runOnUiThread {
            compose.activity.setShowWhenLocked(true)
            compose.activity.setTurnScreenOn(true)
        }
        try {
            runBlocking {
                timing.setSmartTurnWaiting(true)
                timing.setEnabled(false)
            }
            compose.setContent {
                MaterialTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) { LiveConversationSettingsSection(preferences) }
                }
            }
            val tag = "live-conversation-smart-turn-waiting"
            val row = compose.onNodeWithTag(tag)
            val toggle = compose.onNode(hasAnyAncestor(hasTestTag(tag)) and isToggleable(), useUnmergedTree = true)
            val reopened = LiveTurnComparisonPreferences(context)
            row.performScrollTo().assertIsDisplayed()
            toggle.assertIsOn()
            row.performSemanticsAction(SemanticsActions.OnClick)
            compose.waitUntil(5_000) { !runBlocking { reopened.smartTurnWaiting.first() } }
            toggle.assertIsOff()
            assertEquals(false, runBlocking { reopened.enabled.first() })
        } finally {
            runBlocking {
                timing.setSmartTurnWaiting(waitingBefore)
                timing.setEnabled(comparisonBefore)
            }
        }
    }

    @Test fun earlySmartTurnCanBeEnabledIndependentlyOfWaitingAndComparison() {
        val context = compose.activity.applicationContext
        val preferences = SettingsPreferences(context)
        val timing = LiveTurnComparisonPreferences(context)
        val earlyBefore = runBlocking { timing.smartTurnEarlyEnd.first() }
        val waitingBefore = runBlocking { timing.smartTurnWaiting.first() }
        val comparisonBefore = runBlocking { timing.enabled.first() }
        compose.activity.runOnUiThread {
            compose.activity.setShowWhenLocked(true)
            compose.activity.setTurnScreenOn(true)
        }
        try {
            runBlocking {
                timing.setSmartTurnEarlyEnd(false)
                timing.setSmartTurnWaiting(false)
                timing.setEnabled(false)
            }
            compose.setContent {
                MaterialTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) { LiveConversationSettingsSection(preferences) }
                }
            }
            val tag = "live-conversation-smart-turn-early-end"
            val row = compose.onNodeWithTag(tag)
            val toggle = compose.onNode(hasAnyAncestor(hasTestTag(tag)) and isToggleable(), useUnmergedTree = true)
            val reopened = LiveTurnComparisonPreferences(context)
            row.performScrollTo().assertIsDisplayed()
            toggle.assertIsOff()
            row.performSemanticsAction(SemanticsActions.OnClick)
            compose.waitUntil(5_000) { runBlocking { reopened.smartTurnEarlyEnd.first() } }
            toggle.assertIsOn()
            assertEquals(false, runBlocking { reopened.enabled.first() })
            assertEquals(false, runBlocking { reopened.smartTurnWaiting.first() })
        } finally {
            runBlocking {
                timing.setSmartTurnEarlyEnd(earlyBefore)
                timing.setSmartTurnWaiting(waitingBefore)
                timing.setEnabled(comparisonBefore)
            }
        }
    }

    @Test fun theFollowUpOptionAppearsUnderAddressedModeAndPersistsIndependently() {
        val preferences = SettingsPreferences(compose.activity.applicationContext)
        val before = runBlocking { preferences.liveConversationRequireAddressFlow.first() }
        val beforeFollowUp = runBlocking { preferences.liveConversationFollowUpFlow.first() }
        val backchannels = runBlocking { preferences.liveConversationBackchannelFlow.first() }
        val readAloud = runBlocking { preferences.liveConversationReadAloudFlow.first() }
        val microphone = runBlocking { preferences.liveConversationMicPreferenceFlow.first() }
        compose.activity.runOnUiThread {
            compose.activity.setShowWhenLocked(true)
            compose.activity.setTurnScreenOn(true)
        }
        try {
            runBlocking {
                preferences.setLiveConversationRequireAddress(false)
                preferences.setLiveConversationFollowUp(false)
            }
            compose.setContent {
                MaterialTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) { LiveConversationSettingsSection(preferences) }
                }
            }
            val row = compose.onNodeWithTag("live-conversation-require-address")
            val followUp = compose.onNodeWithTag("live-conversation-follow-up")
            val toggle = compose.onNode(hasAnyAncestor(hasTestTag("live-conversation-follow-up")) and isToggleable(),
                useUnmergedTree = true)
            followUp.assertDoesNotExist()
            row.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
            val reopened = SettingsPreferences(compose.activity.applicationContext)
            compose.waitUntil(5_000) { runBlocking { reopened.liveConversationRequireAddressFlow.first() } }
            toggle.assertIsOff().performSemanticsAction(SemanticsActions.OnClick)
            compose.waitUntil(5_000) { runBlocking { reopened.liveConversationFollowUpFlow.first() } }
            toggle.assertIsOn()
            File(compose.activity.filesDir, "live-turn-taking-settings.png").outputStream().use {
                compose.onRoot().captureToImage().asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            runBlocking {
                assertEquals(backchannels, reopened.liveConversationBackchannelFlow.first())
                assertEquals(readAloud, reopened.liveConversationReadAloudFlow.first())
                assertEquals(microphone, reopened.liveConversationMicPreferenceFlow.first())
            }
        } finally { runBlocking {
            preferences.setLiveConversationFollowUp(beforeFollowUp)
            preferences.setLiveConversationRequireAddress(before)
        } }
    }
}
