package io.github.ninbyo02.lami.ui.screens.settings

import androidx.activity.ComponentActivity
import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performScrollToIndex
import androidx.test.platform.app.InstrumentationRegistry
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.ninbyo02.lami.data.SpriteMouthCrop
import io.github.ninbyo02.lami.data.SpriteMouthFrames
import io.github.ninbyo02.lami.data.SpriteSheetConfig
import io.github.ninbyo02.lami.data.SpriteMouthMode
import io.github.ninbyo02.lami.data.SpriteMuteMaskColor
import io.github.ninbyo02.lami.data.SpriteMuteMaskConfig
import io.github.ninbyo02.lami.data.JapaneseVowel
import io.github.ninbyo02.lami.data.SpriteVowelFrames
import io.github.ninbyo02.lami.sprite.LamiSpriteSheetRepository
import io.github.ninbyo02.lami.ui.components.DEFAULT_MOUTH_REPLACEMENT_STATUSES
import io.github.ninbyo02.lami.ui.components.LamiSpriteStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SpriteMouthSettingsInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun allThreeTabsCanBeConfiguredWithoutScrollingAndRestoredAfterSaving() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = SettingsPreferences(context)
        val savedMask = SpriteMuteMaskConfig(color = SpriteMuteMaskColor.BLACK, scalePercent = 120, offsetX = 2)
        runBlocking {
            preferences.clearAllPreferencesForTest()
            LamiSpriteSheetRepository.resetOverride(context, preferences.spriteSheetSelection.first()).getOrThrow()
            preferences.saveSpriteSheetConfig(preferences.spriteSheetSelection.first().config.copy(muteMask = savedMask))
            LamiSpriteSheetRepository.reload(context)
        }
        try {
            compose.setSpriteSettingsContentForTest()
            compose.onNodeWithTag("spriteTabAdjust").performClick()
            compose.awaitNodeWithTag("spriteAdjustMouthFrames")
            compose.onNodeWithTag("spriteAdjustFaceMode").assertDoesNotExist()
            compose.onNodeWithText("制作ガイド OFF").performScrollTo().assertIsDisplayed().performClick()
            compose.onNodeWithText("制作ガイド ON").assertIsDisplayed().performClick()
            compose.onNodeWithText("制作ガイド OFF").assertIsDisplayed()
            compose.onNodeWithTag("spriteAdjustMouthFrames").performScrollTo().performClick()
            compose.onNodeWithTag("spriteMouthTab_CROP").assertIsDisplayed()
            compose.onNodeWithTag("spriteMouthCropReset").assertIsDisplayed()
            compose.onNodeWithTag("spriteMouthCropCoordinates").assertTextEquals("X 37   Y 51   W 12   H 15 px")
            compose.onNodeWithTag("spriteMouthCropXPlus").assertIsDisplayed().performClick()
            compose.onNodeWithTag("spriteMouthCropWPlus").assertIsDisplayed().performClick()
            compose.onNodeWithTag("spriteMouthCropHPlus").assertIsDisplayed().performClick()
            compose.onNodeWithTag("spriteMouthCropCoordinates").assertTextEquals("X 38   Y 51   W 13   H 16 px")
            compose.onNodeWithTag("spriteMouthTab_SHAPES").performClick()
            (0 until 9).forEach { donor ->
                compose.onNodeWithTag("spriteMouthDonor_$donor").assertIsDisplayed()
            }
            JapaneseVowel.entries.forEachIndexed { index, vowel ->
                compose.onNodeWithTag("spriteMouthVowel_${vowel.name}").assertIsDisplayed().performClick()
                compose.onNodeWithTag("spriteMouthDonor_${index + 3}").performClick()
            }
            compose.onNodeWithTag("spriteMouthTab_REVIEW").performClick()
            (0 until 9).forEach { index ->
                val node = compose.onNodeWithTag("spriteMouthPermit_$index").assertIsDisplayed()
                if (index in listOf(1, 2, 3, 6)) node.assertIsOn() else node.assertIsOff()
            }
            compose.onNodeWithTag("spriteMouthPermit_1").performClick().assertIsOff()
            compose.onNodeWithTag("spriteMouthPermit_7").performClick().assertIsOn()
            compose.onNodeWithTag("spriteMouthReviewMode_ALL").assertIsDisplayed().performClick()
            JapaneseVowel.entries.forEach { vowel ->
                compose.onNodeWithTag("spriteMouthReviewVowel_${vowel.name}").assertIsDisplayed().performClick()
            }
            compose.onNodeWithTag("spriteMouthReviewMode_APPLIED").assertIsDisplayed().performClick()
            compose.onNodeWithTag("spriteMouthConfirm").assertIsDisplayed().performClick()
            compose.onNodeWithContentDescription("保存").performClick()
            val configured = runBlocking {
                withTimeout(10_000) {
                    preferences.spriteSheetSelection.first { it.config.mouthFrames?.vowelSyncEnabled == true }.config
                }
            }
            assertEquals(SpriteMouthMode.REGION, configured.mouthMode)
            assertEquals(13, configured.mouthCrop?.widthPx)
            assertEquals(16, configured.mouthCrop?.heightPx)
            assertEquals(List(9) { SpriteMouthCrop.BUNDLED.offsets.first().copy(x = 38) }, configured.mouthCrop?.offsets)
            assertEquals(SpriteVowelFrames(3, 4, 5, 6, 7), configured.mouthFrames?.activeVowels)
            assertEquals(listOf(2, 3, 6, 7), configured.mouthFrames?.permittedFrames)
            assertEquals(savedMask, configured.muteMask)
            compose.recreateAndAwaitTag("spriteAdjustMouthFrames")
            compose.onNodeWithTag("spriteAdjustMouthFrames").performScrollTo().performClick()
            compose.onNodeWithTag("spriteMouthCropCoordinates").assertTextEquals("X 38   Y 51   W 13   H 16 px")
            compose.onNodeWithTag("spriteMouthTab_REVIEW").performClick()
            compose.onNodeWithTag("spriteMouthPermit_1").assertIsOff()
            compose.onNodeWithTag("spriteMouthPermit_7").assertIsOn()
            assertEquals(DEFAULT_MOUTH_REPLACEMENT_STATUSES, runBlocking { preferences.spriteMouthReplacementAnimations.first() })
        } finally {
            runBlocking {
                LamiSpriteSheetRepository.resetOverride(context, preferences.spriteSheetSelection.first()).getOrThrow()
                preferences.clearAllPreferencesForTest()
                LamiSpriteSheetRepository.reload(context)
            }
        }
    }

    @Test
    fun cancelDiscardsChangesInAllTabs() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = SettingsPreferences(context)
        runBlocking {
            preferences.clearAllPreferencesForTest()
            LamiSpriteSheetRepository.resetOverride(context, preferences.spriteSheetSelection.first()).getOrThrow()
        }
        try {
            compose.setSpriteSettingsContentForTest()
            compose.onNodeWithTag("spriteTabAdjust").performClick()
            compose.awaitNodeWithTag("spriteAdjustMouthFrames")
            compose.onNodeWithTag("spriteAdjustMouthFrames").performScrollTo().performClick()
            compose.onNodeWithTag("spriteMouthCropYPlus").performClick()
            compose.onNodeWithTag("spriteMouthTab_SHAPES").performClick()
            compose.onNodeWithTag("spriteMouthDonor_8").performClick()
            compose.onNodeWithTag("spriteMouthTab_REVIEW").performClick()
            compose.onNodeWithTag("spriteMouthPermit_1").performClick()
            compose.onNodeWithTag("spriteMouthCancel").performClick()
            compose.onNodeWithTag("spriteAdjustMouthFrames").performScrollTo().performClick()
            compose.onNodeWithTag("spriteMouthCropCoordinates").assertTextEquals("X 37   Y 51   W 12   H 15 px")
            compose.onNodeWithTag("spriteMouthTab_SHAPES").performClick()
            compose.onNodeWithTag("spriteMouthDonor_2").assertIsSelected()
            compose.onNodeWithTag("spriteMouthTab_REVIEW").performClick()
            compose.onNodeWithTag("spriteMouthPermit_1").assertIsOn()
        } finally {
            runBlocking {
                LamiSpriteSheetRepository.resetOverride(context, preferences.spriteSheetSelection.first()).getOrThrow()
                preferences.clearAllPreferencesForTest()
                LamiSpriteSheetRepository.reload(context)
            }
        }
    }

    @Test
    fun animationPermissionsAreIndividuallySavedAndRestored() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = SettingsPreferences(context)
        runBlocking {
            preferences.clearAllPreferencesForTest()
            LamiSpriteSheetRepository.resetOverride(context, preferences.spriteSheetSelection.first()).getOrThrow()
        }
        try {
            compose.setSpriteSettingsContentForTest()
            compose.onNodeWithTag("spriteTabAnim").performClick()
            compose.awaitNodeWithTag("spriteAnimList")
            fun selectAnimation(label: String) {
                compose.onNodeWithTag("spriteAnimList").performScrollToIndex(0)
                compose.selectAnimationTypeByAnchor(
                    label = label,
                    ensureAnimTabSelected = { compose.onNodeWithTag("spriteTabAnim").performClick() },
                    waitForNodeWithTag = { tag, timeout -> compose.awaitNodeWithTag(tag, timeout) },
                    scrollToAnimationDropdownAnchor = { tag ->
                        compose.onNodeWithTag("spriteAnimList").performScrollToNode(hasTestTag(tag))
                    },
                )
            }
            fun permissionToggle() = compose.onNodeWithTag("spriteAnimList")
                .performScrollToNode(hasTestTag("spriteAnimationMouthReplacement"))
                .let { compose.onNodeWithTag("spriteAnimationMouthReplacement").assertIsDisplayed() }

            selectAnimation("Speaking")
            permissionToggle().assertIsOn().performClick().assertIsOff()
            assertEquals(DEFAULT_MOUTH_REPLACEMENT_STATUSES, runBlocking { preferences.spriteMouthReplacementAnimations.first() })

            selectAnimation("Listening")
            permissionToggle().assertIsOff().performClick().assertIsOn()
            compose.onNodeWithContentDescription("保存").performClick()
            val listeningEnabled = DEFAULT_MOUTH_REPLACEMENT_STATUSES + LamiSpriteStatus.Listening
            runBlocking {
                withTimeout(10_000) { preferences.spriteMouthReplacementAnimations.first { it == listeningEnabled } }
            }

            selectAnimation("Speaking")
            permissionToggle().assertIsOff()
            compose.onNodeWithContentDescription("保存").performClick()
            val expected = listeningEnabled - LamiSpriteStatus.Speaking
            runBlocking {
                withTimeout(10_000) { preferences.spriteMouthReplacementAnimations.first { it == expected } }
            }
            compose.recreateAndAwaitTag("spriteTabAnim")
            selectAnimation("Speaking")
            permissionToggle().assertIsOff()
            selectAnimation("TalkShort")
            permissionToggle().assertIsOn()
            selectAnimation("Listening")
            permissionToggle().assertIsOn()
        } finally {
            runBlocking {
                LamiSpriteSheetRepository.resetOverride(context, preferences.spriteSheetSelection.first()).getOrThrow()
                preferences.clearAllPreferencesForTest()
                LamiSpriteSheetRepository.reload(context)
            }
        }
    }

    @Test
    fun previousMasterOffIsPreservedWhenTheSheetIsSavedAgain() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = SettingsPreferences(context)
        preferences.clearAllPreferencesForTest()
        try {
            val previous = SpriteSheetConfig.default3x3().withBundledMouthDefaults().copy(
                mouthFrames = SpriteMouthFrames(0, 1, 2, SpriteVowelFrames(2, 1, 1, 2, 2),
                    permittedFrames = listOf(1, 2, 3, 6)),
            )
            // Seed the JSON from the old version, before the animation permission preference existed.
            val getter = Class.forName("io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferencesKt")
                .getDeclaredMethod("getDataStore", Context::class.java).apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val dataStore = getter.invoke(null, context) as DataStore<Preferences>
            dataStore.edit { it[stringPreferencesKey("sprite_sheet_config")] = previous.toJson() }
            assertEquals(emptySet<LamiSpriteStatus>(), preferences.spriteMouthReplacementAnimations.first())
            preferences.saveSpriteSheetConfig(previous.copy(
                mouthFrames = previous.mouthFrames?.copy(vowelSyncEnabled = true),
            ))
            assertEquals(emptySet<LamiSpriteStatus>(), preferences.spriteMouthReplacementAnimations.first())

            val json = """{"animationKey":"ErrorLight","base":{"frames":[0],"intervalMs":1000},"insertion":{"enabled":false,"patterns":[]}}"""
            preferences.saveSpriteAnimationJson(SpriteState.ERROR, json, LamiSpriteStatus.ErrorLight to true)
            preferences.saveSpriteAnimationJson(SpriteState.ERROR, json, LamiSpriteStatus.ErrorHeavy to false)
            assertEquals(setOf(LamiSpriteStatus.ErrorLight), preferences.spriteMouthReplacementAnimations.first())
        } finally {
            preferences.clearAllPreferencesForTest()
            LamiSpriteSheetRepository.reload(context)
        }
    }
}
