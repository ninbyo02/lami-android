package io.github.ninbyo02.lami.tts

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalSpeechPlaybackTest {
    @Test
    fun renderedPcmThatHasNotPlayedRemainsInFallback() {
        val playback = LocalSpeechPlayback()
        val first = playback.enqueue("一文目。", fragment = 0)
        playback.enqueue("二文目。", fragment = 1)
        playback.rendered(first, listOf(floatArrayOf(0.1f, 0.2f)))

        val continuation = playback.continuation()
        assertEquals(listOf("一文目。", "二文目。"), continuation.fragments)
        assertEquals(emptyList<FloatArray>(), continuation.localTail)
    }

    @Test
    fun aFailedOutputKeepsOnlyTheUnplayedFramesOfThePartItStarted() {
        val playback = LocalSpeechPlayback()
        val first = playback.enqueue("再生済み。", fragment = 0)
        val second = playback.enqueue("再生中。", fragment = 0)
        val third = playback.enqueue("待機中。", fragment = 1)
        playback.enqueue("合成前。", fragment = 2)
        playback.rendered(first, listOf(floatArrayOf(0.1f, 0.2f)))
        playback.rendered(second, listOf(floatArrayOf(0.3f, 0.4f), floatArrayOf(0.5f, 0.6f)))
        playback.rendered(third, listOf(floatArrayOf(0.7f)))
        playback.presented(5)
        playback.presented(0) // Some tracks reset the head during output teardown.

        val continuation = playback.continuation()
        assertArrayEquals(floatArrayOf(0.6f), continuation.localTail.single(), 0f)
        assertEquals(listOf("待機中。", "合成前。"), continuation.fragments)
    }

    @Test
    fun silenceBeforeTheFirstWordDoesNotCountAsStartingThePart() {
        val playback = LocalSpeechPlayback()
        val first = playback.enqueue("未再生。", fragment = 0)
        playback.rendered(first, listOf(floatArrayOf(0f, 0f, 0.3f)))
        playback.presented(2)

        val continuation = playback.continuation()
        assertEquals(listOf("未再生。"), continuation.fragments)
        assertEquals(emptyList<FloatArray>(), continuation.localTail)
    }
}
