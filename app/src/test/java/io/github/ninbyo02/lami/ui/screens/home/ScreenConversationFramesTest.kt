package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenConversationFramesTest {
    @Test
    fun staticScreenRemainsAvailableWithoutRepeatedFrames() {
        val buffer = ScreenConversationFrames()
        buffer.offer(frame(1_000, 1))
        buffer.offer(frame(1_500, 1))
        buffer.offer(frame(2_000, 1))

        assertEquals(listOf(1_000L), times(buffer.snapshot(40_000, 42_000, 5)))
    }

    @Test
    fun recentChangesAreOrderedAndSingleImageModelsUseTheNewestView() {
        val buffer = ScreenConversationFrames()
        buffer.offer(frame(1_000, 1))
        buffer.offer(frame(2_000, 2))
        buffer.offer(frame(2_500, 2))
        buffer.offer(frame(3_000, 3))
        buffer.offer(frame(4_000, 4))

        assertEquals(listOf(1_000L, 2_000L, 3_000L), times(buffer.snapshot(1_900, 3_500, 5)))
        assertEquals(listOf(3_000L), times(buffer.snapshot(1_900, 3_500, 1)))
        assertEquals(listOf(4_000L), times(buffer.snapshot(10_000, 12_000, 1)))
    }

    @Test
    fun historyIsBoundedAndClearedWhenSharingStopsOrResizes() {
        val buffer = ScreenConversationFrames()
        for (i in 1..10) buffer.offer(frame(i * 500L, i.toByte()))
        buffer.offer(frame(300, 99))

        assertEquals(listOf(3_000L, 3_500L, 4_000L, 4_500L, 5_000L), times(buffer.snapshot(2_000, 5_000, 10)))
        buffer.offer(frame(20_000, 11))
        assertEquals(listOf(20_000L), times(buffer.snapshot(19_000, 20_000, 5)))
        buffer.clear()
        assertTrue(buffer.snapshot(19_000, 20_000, 5).isEmpty())
        buffer.offer(frame(21_000, 11))
        assertEquals(listOf(21_000L), times(buffer.snapshot(21_000, 21_000, 5)))
    }

    @Test
    fun screenPromptIdentifiesCurrentImagesAndMissingImages() {
        val seen = screenConversationPrompt("これは何ですか？", true)
        val missing = screenConversationPrompt("これは何ですか？", false)
        assertTrue(seen.contains("最後の画像"))
        assertTrue(seen.contains("観察対象"))
        assertTrue(missing.contains("取得できていません"))
        assertTrue(seen.endsWith("これは何ですか？"))
        assertTrue(missing.endsWith("これは何ですか？"))
    }

    @Test
    fun remoteScreenQuestionsSendTheCurrentViewAndComparisonsKeepAnEarlierView() {
        val frames = (1..5).map { frame(it * 500L, it.toByte()) }
        assertEquals(listOf(2_500L), times(screenConversationRequestFrames(frames, "今の画面を説明して")))
        assertEquals(listOf(500L, 2_500L), times(screenConversationRequestFrames(frames, "何が変わった？")))
        assertEquals(listOf(500L, 2_500L), times(screenConversationRequestFrames(frames, "Compare the current screen to before.")))
        assertEquals(frames.takeLast(1), screenConversationRequestFrames(frames.takeLast(1), "画面の違いは？"))
        assertTrue(screenConversationRequestFrames(emptyList(), "今は何？").isEmpty())
    }

    @Test
    fun liveTextIsPrimaryForReadingAndImagesComplementVisualQuestions() {
        val frames = (1..3).map { frame(it * 500L, it.toByte()) }
        val text = "Display\nBrightness level"
        assertTrue(screenConversationRequestFrames(frames, "画面の文字を読み上げて", text).isEmpty())
        assertEquals(listOf(1_500L), times(screenConversationRequestFrames(frames, "画面の文字の色を教えて", text)))
        assertEquals(listOf(500L, 1_500L), times(screenConversationRequestFrames(frames, "前の画面との違いは？", text)))
        assertEquals(listOf(1_500L), times(screenConversationRequestFrames(frames, "画面を読んで", null)))
        assertTrue(screenConversationPrompt("画面を読んで", false, text).contains("Brightness level"))
    }

    @Test
    fun textObservationsFollowTheSpeechBoundaryAndClearOnUnavailableContent() {
        val texts = ScreenConversationTexts()
        texts.offer(1_000, "Settings")
        texts.offer(1_500, "Settings")
        assertEquals("Settings", texts.at(30_000))
        texts.offer(31_000, "Display")
        assertEquals("Settings", texts.at(30_900))
        assertEquals("Display", texts.at(31_000))
        texts.offer(31_500, null)
        assertNull(texts.at(32_000))
        texts.clear()
        assertNull(texts.at(31_000))
    }

    private fun frame(time: Long, content: Byte) = ChatLiveCameraFrame(byteArrayOf(content), time)
    private fun times(frames: List<ChatLiveCameraFrame>) = frames.map(ChatLiveCameraFrame::elapsedRealtimeMs)
}
