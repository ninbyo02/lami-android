package io.github.ninbyo02.lami.ui.screens.settings

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class CalendarSpeechPreferencesTest {
    @Test fun missingPreferencesDefaultToProtectedReadingAndExplicitChoicesPersist() = runBlocking {
        val preferences = SettingsPreferences(RuntimeEnvironment.getApplication())
        assertFalse(preferences.calendarSpeechTitlesFlow.first())
        assertNull(preferences.calendarSpeechHeadsetFlow.first())
        try {
            preferences.setCalendarSpeechTitles(true)
            preferences.setCalendarSpeechHeadset("bluetooth:12:34:56:78:90:AB")
            val restored = SettingsPreferences(RuntimeEnvironment.getApplication())
            assertTrue(restored.calendarSpeechTitlesFlow.first())
            assertEquals("bluetooth:12:34:56:78:90:AB", restored.calendarSpeechHeadsetFlow.first())
        } finally {
            preferences.setCalendarSpeechTitles(false)
            preferences.setCalendarSpeechHeadset(null)
        }
        assertFalse(preferences.calendarSpeechTitlesFlow.first())
        assertNull(preferences.calendarSpeechHeadsetFlow.first())
    }
}
