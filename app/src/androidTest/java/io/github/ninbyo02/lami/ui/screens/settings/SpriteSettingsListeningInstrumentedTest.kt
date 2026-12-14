package io.github.ninbyo02.lami.ui.screens.settings

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SpriteSettingsListeningInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun listeningUsesTheBundledAnimationAndRestoresEdits() {
        val context = compose.activity.applicationContext
        val preferences = SettingsPreferences(context)
        fun runtimeConfig() = runBlocking {
            val json = requireNotNull(preferences.resolvedSpriteAnimationJsonFlow(SpriteState.LISTENING).first())
            preferences.parseAndValidatePerStateAnimationJson(json, SpriteState.LISTENING).getOrThrow()
        }

        val bundled = runtimeConfig()
        assertEquals(listOf(7, 7, 7), bundled.baseFrames)
        assertEquals(120, bundled.baseIntervalMs)
        assertTrue(bundled.insertion.enabled)
        assertEquals(listOf(InsertionPatternConfig(frames = listOf(5), weight = 1, intervalMs = 120)), bundled.insertion.patterns)
        assertEquals(3, bundled.insertion.everyNLoops)
        assertEquals(40, bundled.insertion.probabilityPercent)
        assertEquals(0, bundled.insertion.cooldownLoops)
        assertFalse(bundled.insertion.exclusive)

        runBlocking {
            preferences.saveSpriteAnimationJson(
                SpriteState.LISTENING,
                """{
                    "animationKey":"Listening",
                    "base":{"frames":[4],"intervalMs":1000},
                    "insertion":{"enabled":false,"patterns":[]},
                    "meta":{"defaultVersion":4,"userModified":false}
                }""".trimIndent(),
            )
        }
        assertEquals(bundled, runtimeConfig())

        runBlocking { preferences.saveSpriteCurrentSheetOverrideEnabled(true) }
        val customSheet = runtimeConfig()
        assertEquals(listOf(0), customSheet.baseFrames)
        assertFalse(customSheet.insertion.enabled)
        runBlocking { preferences.saveSpriteCurrentSheetOverrideEnabled(false) }

        compose.setSpriteSettingsContentForTest()
        compose.selectAnimationTypeByAnchor(
            label = "Listening",
            ensureAnimTabSelected = {},
            waitForNodeWithTag = compose::awaitNodeWithTag,
            scrollToAnimationDropdownAnchor = { tag ->
                compose.onNodeWithTag("spriteAnimList").performScrollToNode(hasTestTag(tag))
            },
        )
        compose.onNodeWithTag("spriteBaseFramesInput").assertTextContains("8,8,8").performTextReplacement("5")
        compose.onNodeWithTag("spriteBaseIntervalInput").assertTextContains("120")
        compose.onNodeWithContentDescription("保存").performClick()
        compose.waitUntilPerStateAnimationSnapshot(
            context,
            SpriteState.LISTENING,
            PerStateAnimationSnapshot("Listening", 120, listOf(4)),
        )

        compose.recreateAndAwaitTag("spriteTabAnim")
        compose.onNodeWithTag("spriteBaseFramesInput").assertTextContains("5")
        assertEquals(listOf(4), runtimeConfig().baseFrames)
    }
}
