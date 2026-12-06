package io.github.ninbyo02.lami.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class ChatReplyPhraseCacheTest {
    private fun pcm(frames: Int) = ChatReplyPcm.prepare(listOf(FloatArray(frames) { .2f }))

    @Test fun exactPunctuationAndReadingRemainSeparate() {
        val cache = ChatReplyPhraseCache()
        val prepared = pcm(240)
        cache.put("こんにちは。", prepared, 550)
        assertSame(prepared, cache.get("こんにちは。")?.pcm)
        assertEquals(550L, cache.get("こんにちは。")?.synthesisMillis)
        assertNull(cache.get("こんにちは！"))
        assertNull(cache.get("れきし"))
    }

    @Test fun leastRecentlyUsedAudioIsEvictedAtTheMemoryLimit() {
        val cache = ChatReplyPhraseCache(maxFrames = 480, maxEntries = 8)
        cache.put("a", pcm(240), 1)
        cache.put("b", pcm(240), 1)
        cache.get("a")
        cache.put("c", pcm(240), 1)
        assertNull(cache.get("b"))
        assertEquals(1L, cache.get("a")?.synthesisMillis)
        assertEquals(1L, cache.get("c")?.synthesisMillis)
    }

    @Test fun retainedBackingStorageCountsEvenWhenSilenceWasTrimmed() {
        val samples = FloatArray(24_000)
        for (i in 12_000 until 14_400) samples[i] = .2f
        val prepared = ChatReplyPcm.prepare(listOf(samples))
        val cache = ChatReplyPhraseCache(maxFrames = 10_000)
        cache.put("long quiet source", prepared, 20)
        assertNull(cache.get("long quiet source"))
    }

    @Test fun replacementEntryLimitAndCloseReleaseOldAudio() {
        val cache = ChatReplyPhraseCache(maxFrames = 720, maxEntries = 2)
        cache.put("a", pcm(240), 1)
        cache.put("a", pcm(480), 2)
        cache.put("b", pcm(240), 1)
        assertEquals(2L, cache.get("a")?.synthesisMillis)
        cache.put("c", pcm(240), 1)
        assertNull(cache.get("b"))
        cache.clear()
        assertNull(cache.get("a"))
        assertNull(cache.get("c"))
    }

    @Test fun preparedOpeningsSurviveLongRepliesWithinTheSameMemoryBound() {
        val cache = ChatReplyPhraseCache(maxFrames = 720, maxEntries = 3)
        cache.put("こんにちは。", pcm(240), 500, keepWarm = true)
        repeat(20) { cache.put("phrase-$it", pcm(240), 500) }
        assertEquals(500L, cache.get("こんにちは。")?.synthesisMillis)
        assertNull(cache.get("phrase-17"))
        assertEquals(500L, cache.get("phrase-19")?.synthesisMillis)
        cache.put("large", pcm(720), 1000)
        assertNull(cache.get("large"))
        assertEquals(500L, cache.get("こんにちは。")?.synthesisMillis)
        cache.clear()
        assertNull(cache.get("こんにちは。"))
    }
}
