package io.github.ninbyo02.lami.ui.util

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class LiveInferenceSummaryTest {
    private val resources get() = RuntimeEnvironment.getApplication().resources

    private fun elapsedSummary(elapsedMs: Long): String =
        buildLiveInferenceSummary(resources, elapsedMs, null, null, null)

    @Test
    @Config(qualifiers = "ja")
    fun `Japanese elapsed time adds minutes and hours at whole second boundaries`() {
        assertEquals("経過 0秒", elapsedSummary(999L))
        assertEquals("経過 21秒", elapsedSummary(21_900L))
        assertEquals("経過 59秒", elapsedSummary(59_999L))
        assertEquals("経過 1分0秒", elapsedSummary(60_000L))
        assertEquals("経過 1分2秒", elapsedSummary(62_999L))
        assertEquals("経過 27分6秒", elapsedSummary(1_626_300L))
        assertEquals("経過 59分59秒", elapsedSummary(3_599_999L))
        assertEquals("経過 1時間0分0秒", elapsedSummary(3_600_000L))
        assertEquals("経過 1時間2分3秒", elapsedSummary(3_723_999L))
    }

    @Test
    @Config(qualifiers = "en")
    fun `English elapsed time uses abbreviated units`() {
        assertEquals("Elapsed 21s", elapsedSummary(21_900L))
        assertEquals("Elapsed 1m 2s", elapsedSummary(62_999L))
        assertEquals("Elapsed 1h 2m 3s", elapsedSummary(3_723_999L))
    }

    @Test
    @Config(qualifiers = "ja")
    fun `the live assistant summary includes speed and first text when available`() {
        assertEquals(
            "⚡24.0 token/s · 経過 5秒 · First text 1.2s",
            buildLiveInferenceSummary(resources, 5200L, 1200L, 24.0, 60.0),
        )
        assertEquals(
            "⚡60.0 chars/s · 経過 5秒",
            buildLiveInferenceSummary(resources, 5200L, null, null, 60.0),
        )
    }
}
