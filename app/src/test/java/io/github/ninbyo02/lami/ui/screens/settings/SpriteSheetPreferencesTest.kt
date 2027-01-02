package io.github.ninbyo02.lami.ui.screens.settings

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import io.github.ninbyo02.lami.data.BoxPosition
import io.github.ninbyo02.lami.data.SpriteSheetConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class SpriteSheetPreferencesTest {
    @Test fun incompleteSavedSheetFallsBackAndCanBeReplaced() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val file = context.preferencesDataStoreFile(resolvedSettingsDataStoreNameForTesting())
        val seedScope = CoroutineScope(Dispatchers.IO)
        val seedStore = PreferenceDataStoreFactory.create(scope = seedScope) { file }
        try {
            val key = stringPreferencesKey("sprite_sheet_config")
            seedStore.edit { settings ->
                settings[key] = """{"rows":1,"cols":1,"frameWidth":8,"frameHeight":12,"boxes":[null]}"""
            }
        } finally {
            seedScope.coroutineContext.job.cancelAndJoin()
        }

        val preferences = SettingsPreferences(context)
        assertEquals(SpriteSheetConfig.default3x3(), preferences.spriteSheetConfig.first())

        val replacement = SpriteSheetConfig(1, 1, 8, 12, listOf(BoxPosition(0, 0, 0, 8, 12)))
        try {
            preferences.saveSpriteSheetConfig(replacement)
            assertEquals(replacement, preferences.spriteSheetConfig.first())
        } finally {
            preferences.clearAllPreferencesForTest()
        }
    }
}
