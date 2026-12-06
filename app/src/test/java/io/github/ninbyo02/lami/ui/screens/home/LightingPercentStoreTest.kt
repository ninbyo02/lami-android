package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LightingPercentStoreTest {
    @Test fun measuredRangesLargerThanOneHundredAreSavedWithoutClampingOrChangingTheSchema() {
        val store = AndroidLightingPercentStore(RuntimeEnvironment.getApplication())
        val profile = LightingPercentProfile("large-range", 1, 192)
        assertTrue(store.compareAndSet("large-light", null, profile))
        assertEquals(profile, AndroidLightingPercentStore(RuntimeEnvironment.getApplication()).read("large-light"))
    }
    @Test fun confirmedProfilesAndPendingStepsSurviveRecreationWithoutTouchingOtherPreferences() {
        val context = RuntimeEnvironment.getApplication()
        val unrelated = context.getSharedPreferences("lami_infrared", Context.MODE_PRIVATE)
        unrelated.edit().putString("preserve", "registered signals").commit()
        val store = AndroidLightingPercentStore(context)
        assertNull(store.read("light"))
        val profile = LightingPercentProfile("rev", 1, 19, 3, true)
        assertTrue(store.compareAndSet("light", null, profile))
        val recreated = AndroidLightingPercentStore(context)
        assertEquals(profile, recreated.read("light"))
        assertFalse(recreated.compareAndSet("light", profile.copy(pending = false), null))
        assertEquals(profile, recreated.read("light"))
        assertTrue(recreated.compareAndSet("light", profile, profile.withoutCalibration()))
        assertEquals(19, store.read("light")!!.calibratedSteps)
        assertNull(store.read("light")!!.calibrationPresses)
        assertEquals(mapOf("preserve" to "registered signals"), unrelated.all)
    }

    @Test fun corruptedProfilesAreKeptAndNeverOverwrittenWithMadeUpDefaults() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("lami_lighting_percent", Context.MODE_PRIVATE)
        val invalid = "{\"version\":1,\"revision\":\"rev\",\"channel\":1,\"calibratedSteps\":0,\"calibrationPresses\":null,\"pending\":false}"
        prefs.edit().putString("invalid", invalid).commit()
        val store = AndroidLightingPercentStore(context)
        assertThrows(IllegalArgumentException::class.java) { store.read("invalid") }
        assertThrows(IllegalArgumentException::class.java) { store.compareAndSet("invalid", null, LightingPercentProfile("rev", 1, 19)) }
        assertEquals(invalid, prefs.getString("invalid", null))
    }
}
