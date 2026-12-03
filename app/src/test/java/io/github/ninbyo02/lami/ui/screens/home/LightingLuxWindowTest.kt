package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.*
import org.junit.Test

class LightingLuxWindowTest {
    @Test fun theObservedFullOnSettlingRangeIsNotAcceptedAsStableNoise() {
        // The reported run had a 9.18 lx window range near 485 lx, accepted by the old 2% gate.
        val events = (0..12).map { it * 100L to (475.8075256347656 + 9.17999267578125 * it / 12) }
        val window = checkNotNull(lightingLuxWindow(events, 1_200, 0.5400000214576721))
        assertTrue(window.spread < window.reading.lux * 0.02)
        assertFalse(window.stable)
        assertTrue(window.drift > 3)
    }

    @Test fun lateTransitionsAreRejectedEvenWhenTheMedianAndMadStillLookConstant() {
        val window = checkNotNull(lightingLuxWindow(listOf(0L to 486.0, 1_900L to 482.0), 2_000, 0.54))
        assertEquals(486.0, window.reading.lux, 0.001)
        assertEquals(0.0, window.reading.noise, 0.001)
        assertFalse(window.stable)
    }

    @Test fun aQuietHighLuxPlateauAndAnUnchangedOnChangeSensorRemainValid() {
        val events = (0..12).map { it * 100L to (486.0 + (it % 3) * 0.0675) }
        val window = checkNotNull(lightingLuxWindow(events, 1_200, 0.54))
        assertTrue(window.stable)
        assertTrue(window.reading.noise < 0.15)
        val held = checkNotNull(lightingLuxWindow(listOf(0L to 25.0), 5_000, 0.54))
        assertTrue(held.stable)
        assertEquals(25.0, held.reading.lux, 0.001)
    }

    @Test fun eventBurstsAreTimeWeightedAndIncompleteWindowsAreNotInvented() {
        assertNull(lightingLuxWindow(listOf(1_000L to 480.0), 1_500, 0.54))
        val burst = listOf(0L to 480.0) + (1_950L..2_000L).map { it to 484.0 }
        val window = checkNotNull(lightingLuxWindow(burst, 2_000, 0.54))
        assertEquals(480.0, window.reading.lux, 0.001)
        assertFalse(window.stable)
    }

    @Test fun aSlowDimmingTailMustConvergeBeforeItCanCountAsAPlateau() {
        val events = (0L..9_000L step 100).map { at ->
            at to (308.4 - 9.0 * (at / 7_000.0).coerceAtMost(1.0))
        }
        val tail = checkNotNull(lightingLuxWindow(events.filter { it.first <= 6_000 }, 6_000, 0.54))
        assertFalse(tail.stable)
        val settled = checkNotNull(lightingLuxWindow(events, 9_000, 0.54))
        assertTrue(settled.stable)
        assertEquals(299.4, settled.reading.lux, 0.001)
        assertEquals(0.0, settled.drift, 0.001)
    }
}
