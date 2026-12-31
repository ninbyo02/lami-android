package io.github.ninbyo02.lami.tts

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LamiSupertonicVocoderSettingsInstrumentedTest {
    @Test
    fun invalidWindowsAreRejectedWhenRequestingModels() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertThrows(IllegalArgumentException::class.java) {
            supertonicAuditionModels(context, vocoderFrames = 32, vocoderTailFrames = 16)
        }
        assertThrows(IllegalArgumentException::class.java) {
            supertonicAuditionModels(context, vocoderTailFrames = 15)
        }
    }

    @Test
    fun defaultsAndDisabledWindowsAllowModelDiscovery() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val defaults = supertonicAuditionModels(context).map { it.id }
        val disabled = supertonicAuditionModels(context, vocoderFrames = 0, vocoderTailFrames = 0).map { it.id }
        assertTrue("supertonic3-light5" in defaults)
        assertEquals(defaults, disabled)
    }
}
