package io.github.ninbyo02.lami.tts

import io.github.ninbyo02.lami.data.JapaneseVowel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class JapaneseVowelModelTest {
    private val model: JapaneseVowelModel by lazy {
        val asset = listOf(File("src/main/assets", JapaneseVowelModel.ASSET_PATH),
            File("app/src/main/assets", JapaneseVowelModel.ASSET_PATH)).first { it.isFile }
        JapaneseVowelModel.read(asset.inputStream())
    }

    // Held-out Supertonic Japanese speech, 100 ms of silence and 320 ms of each vowel.
    private val bytes by lazy { requireNotNull(javaClass.getResourceAsStream("/sprite_vowels_24000.pcm")).use { it.readBytes() } }
    private val samples by lazy {
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        FloatArray(bytes.size / 2) { buffer.short / 32768f }
    }

    @Test fun actualJapaneseVowelsAreRecognizedAtThePlayedPcmPositions() {
        val timeline = LivePcmMouthTimeline(vowelEstimator = model.estimator(RATE))
        var offset = 0
        while (offset < samples.size) {
            val count = minOf(240, samples.size - offset)
            timeline.queue(samples, offset, count)
            offset += count
        }
        assertEquals(LiveVoiceMouth.CLOSED, timeline.presented(0, 0))
        assertNull(timeline.vowel)

        for (vowel in JapaneseVowel.entries) {
            val startMs = vowel.ordinal * PART_MS
            val silent = startMs + 90L
            assertEquals(LiveVoiceMouth.CLOSED, timeline.presented(silent * RATE / 1_000, silent))
            assertNull(timeline.vowel)
            var correct = 0
            var wrong = 0
            for (position in startMs + 140L..startMs + 400L step 20) {
                timeline.presented(position * RATE / 1_000, position)
                val selected = timeline.vowel
                if (selected == vowel) correct++ else if (selected != null) wrong++
            }
            assertTrue("$vowel: $correct correct, $wrong wrong", correct >= 7 && correct > wrong)
        }
        val endMs = PART_MS * JapaneseVowel.entries.size
        timeline.presented(samples.size.toLong(), endMs.toLong())
        assertEquals(LiveVoiceMouth.CLOSED, timeline.presented(samples.size.toLong(), endMs + 80L))
        assertNull(timeline.vowel)
    }

    @Test fun androidTtsUsesTheActualPositionAndCanCorrectItsPlaybackAnchor() {
        val analysis = AndroidTtsMouthAnalysis(model)
        assertNull(analysis.atPositionMs(0, 0))
        analysis.begin(RATE, AndroidTtsPcmFormat.PCM_16, 1)
        // Binder callbacks can split a PCM frame between two byte buffers.
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(bytes.size, offset + 1_237)
            analysis.audioAvailable(bytes.copyOfRange(offset, end))
            offset = end
        }
        analysis.start(1_000)
        for (vowel in JapaneseVowel.entries) {
            val startMs = vowel.ordinal * PART_MS
            var correct = 0
            for (position in startMs + 140L..startMs + 400L step 20) {
                if (analysis.atPlaybackTime(1_000 + position)?.vowel == vowel) correct++
            }
            assertTrue("Android TTS $vowel: $correct correct", correct >= 7)
        }
        analysis.anchor(0, 4_000)
        assertEquals(LiveVoiceMouth.CLOSED, analysis.atPlaybackTime(4_010)?.mouth)
        assertNull(analysis.atPlaybackTime(4_010)?.vowel)
    }

    private companion object {
        const val RATE = 24_000
        const val PART_MS = 420
    }
}
