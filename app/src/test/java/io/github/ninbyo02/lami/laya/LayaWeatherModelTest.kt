package io.github.ninbyo02.lami.laya

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LayaWeatherModelTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun `router uses model-specific markers and abstains around the calibrated boundary`() {
        val model = load()
        assertArrayEquals(intArrayOf(2, 4, 6, 4, 8, 4, 6, 4, 8, 4, 8), model.prompt.ids)
        assertArrayEquals(intArrayOf(1, 3, 5, 7, 9), model.prompt.markerPositions)
        assertEquals(true, model.classify(floatArrayOf(1f, -1f, 0f, 0.25f, 0f)))
        assertEquals(false, model.classify(floatArrayOf(0.25f, 0f, 0f, 0f, 1f)))
        assertNull(model.classify(floatArrayOf(1f, -1f, 0f, 0.5f, 0f)))
        assertNull(model.classify(floatArrayOf(0.5f, 0f, 0f, 0f, 1f)))
    }

    @Test
    fun `router rejects invalid model output`() {
        val model = load()
        assertNull(model.classify(floatArrayOf(2f, 0f)))
        assertNull(model.classify(floatArrayOf(Float.NaN, 0f, 0f, 0f, 0f)))
        assertNull(model.classify(floatArrayOf(2f, 0f, Float.POSITIVE_INFINITY, 0f, 0f)))
    }

    @Test
    fun `router rejects unsupported configs and ambiguous thresholds`() {
        assertThrows(IllegalArgumentException::class.java) { load(version = 2) }
        assertThrows(IllegalArgumentException::class.java) { load(markers = "1, 3, 4, 7, 9") }
        assertThrows(IllegalArgumentException::class.java) { load(markers = "1, 3, 3, 7, 9") }
        assertThrows(IllegalArgumentException::class.java) { load(minimumWeatherMargin = -0.75) }
    }

    private fun load(
        version: Int = 1,
        markers: String = "1, 3, 5, 7, 9",
        minimumWeatherMargin: Double = 0.75,
    ): LayaWeatherModel = LayaWeatherModel.load(folder.newFile().apply {
        writeText(
            """
            {
                "version": $version,
                "input_ids": [2, 4, 6, 4, 8, 4, 6, 4, 8, 4, 8],
                "marker_positions": [$markers],
                "minimum_weather_margin": $minimumWeatherMargin,
                "maximum_other_margin": -0.75
            }
            """.trimIndent(),
        )
    })
}
