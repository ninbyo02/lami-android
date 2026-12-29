package io.github.ninbyo02.lami.ui.util

import android.app.Application
import io.github.ninbyo02.lami.ui.model.InferenceStats
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class ChatInferenceSummaryTest {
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
            "⚡24.0 token/s · 経過 2分49秒 · 初回表示まで 2分31.8秒",
            buildLiveInferenceSummary(resources, 169_000L, 151_800L, 24.0, 60.0),
        )
        assertEquals(
            "⚡60.0 chars/s · 経過 5秒",
            buildLiveInferenceSummary(resources, 5_200L, null, null, 60.0),
        )
    }

    @Test
    @Config(qualifiers = "ja")
    fun `the completed assistant summary shows speed and total duration`() {
        val stats = InferenceStats(
            tokensPerSecond = 24.0,
            charsPerSecond = 60.0,
            totalDurationMs = 155_500L,
            generationTimeMs = 5_000L,
        )
        assertEquals("⚡24.0 token/s · 応答完了まで 2分35.5秒", buildInferenceSummary(resources, stats))
        assertEquals(
            "⚡60.0 chars/s · 応答完了まで 6.2秒",
            buildInferenceSummary(resources, InferenceStats(charsPerSecond = 60.0, totalDurationMs = 6_200L)),
        )
    }

    @Test
    @Config(qualifiers = "ja")
    fun `response durations round before splitting into minutes and hours`() {
        assertEquals(
            "経過 59秒 · 初回表示まで 59.9秒",
            buildLiveInferenceSummary(resources, 59_949L, 59_949L, null, null),
        )
        assertEquals(
            "経過 59秒 · 初回表示まで 1分0.0秒",
            buildLiveInferenceSummary(resources, 59_950L, 59_950L, null, null),
        )
        assertEquals(
            "応答完了まで 1分0.0秒",
            buildInferenceSummary(resources, InferenceStats(inferenceTimeSec = 59.95)),
        )
        assertEquals(
            "応答完了まで 1時間0分0.0秒",
            buildInferenceSummary(resources, InferenceStats(totalDurationMs = 3_599_950L)),
        )
    }

    @Test
    @Config(qualifiers = "en")
    fun `English response durations use abbreviated units with tenths`() {
        assertEquals(
            "Elapsed 2m 49s · First text 2m 31.8s",
            buildLiveInferenceSummary(resources, 169_000L, 151_800L, null, null),
        )
        assertEquals(
            "Total 2m 35.5s",
            buildInferenceSummary(resources, InferenceStats(totalDurationMs = 155_500L)),
        )
    }

    @Test
    @Config(qualifiers = "ja")
    fun `the completed summary keeps the generation time fallback`() {
        val stats = InferenceStats(outputTokens = 62, generationTimeMs = 3_200L)

        assertEquals("応答完了まで 3.2秒", buildInferenceSummary(resources, stats))
    }

    @Test
    fun `code point speed retains its own unit in the chat summary`() {
        val stats = InferenceStats(tokenCountMode = "estimated_code_points", tokensPerSecond = 23.0)

        assertEquals("⚡23.0 chars/s", buildInferenceSummary(resources, stats))
    }
}
