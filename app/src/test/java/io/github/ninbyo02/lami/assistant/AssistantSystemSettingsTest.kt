package io.github.ninbyo02.lami.assistant

import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AssistantSystemSettingsTest {
    @Test
    fun voiceInputSettingsLaunchInTheCallerTask() {
        val launched = mutableListOf<Intent>()

        assertTrue(AssistantSystemSettings.openSettings { launched += it })

        assertEquals(Settings.ACTION_VOICE_INPUT_SETTINGS, launched.single().action)
        assertEquals(0, launched.single().flags and Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    @Test
    fun defaultAppsFallbackKeepsTheCallerTask() {
        val launched = mutableListOf<Intent>()

        assertTrue(AssistantSystemSettings.openSettings { intent ->
            launched += intent
            if (intent.action == Settings.ACTION_VOICE_INPUT_SETTINGS) throw ActivityNotFoundException()
        })

        assertEquals(
            listOf(Settings.ACTION_VOICE_INPUT_SETTINGS, Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
            launched.map { it.action },
        )
        assertTrue(launched.all { it.flags and Intent.FLAG_ACTIVITY_NEW_TASK == 0 })
    }

    @Test
    fun reportsWhenBothSettingsActivitiesAreUnavailable() {
        assertFalse(AssistantSystemSettings.openSettings { throw ActivityNotFoundException() })
    }
}
