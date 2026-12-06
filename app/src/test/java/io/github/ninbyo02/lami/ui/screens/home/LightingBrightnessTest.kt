package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.*
import org.junit.Test

class LightingBrightnessTest {
    @Test fun relativeCountsAndDirectionAreExplicit() {
        for (text in listOf("5つ明るくして", "５回明るくして", "五段階明るくして", "明るさを五つ上げて")) {
            assertEquals(text, LightingBrightnessChange(true, 5), parseLightingBrightnessBody(text))
        }
        for (text in listOf("3つ暗くして", "三段階暗くして", "明るさを3回下げて")) {
            assertEquals(text, LightingBrightnessChange(false, 3), parseLightingBrightnessBody(text))
        }
        assertEquals(LightingBrightnessChange(true, 1), parseLightingBrightnessBody("明るくして"))
        assertEquals(LightingBrightnessChange(false, 1), parseLightingBrightnessBody("明るさを下げて"))
        assertEquals(LightingBrightnessChange(true, 10), parseLightingBrightnessBody("十段階明るくして"))
    }

    @Test fun invalidRangesAndNonCommandsNeverExpandIntoSteps() {
        for (text in listOf("0つ明るくして", "11回暗くして", "百段階明るくして")) {
            assertFalse(text, checkNotNull(parseLightingBrightnessBody(text)).valid)
        }
        for (text in listOf("5つ明るくしないで", "5つ明るくしてもいい？", "5つ明るくしてから暗くして",
            "50%にして", "5回全灯にして", "5回電源を押して", "ずっと明るくして", "5つ明るくして\n消して")) {
            assertNull(text, parseLightingBrightnessBody(text))
        }
    }
}
