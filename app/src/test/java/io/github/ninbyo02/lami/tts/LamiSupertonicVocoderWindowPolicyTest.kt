package io.github.ninbyo02.lami.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LamiSupertonicVocoderWindowPolicyTest {
    @Test fun `configured chunk frames override the adaptive window`() {
        for (text in listOf("こんにちは。", "あ".repeat(110))) {
            assertEquals(0, LamiSupertonicVocoderWindowPolicy.select(text, 0))
            assertEquals(24, LamiSupertonicVocoderWindowPolicy.select(text, 24))
        }
    }

    @Test fun `adaptive playback preserves short onset and uses measured bulk window from forty code points`() {
        assertEquals(8, LamiSupertonicVocoderWindowPolicy.select("あ".repeat(39), null))
        assertEquals(16, LamiSupertonicVocoderWindowPolicy.select("あ".repeat(40), null))
        assertEquals(16, LamiSupertonicVocoderWindowPolicy.select("あ".repeat(110), null))
    }

    @Test fun `supplementary characters count once when selecting the short utterance window`() {
        // Twenty supplementary characters occupy forty UTF-16 code units.
        assertEquals(8, LamiSupertonicVocoderWindowPolicy.select("😀".repeat(20), null))
        assertEquals(8, LamiSupertonicVocoderWindowPolicy.select("😀".repeat(39), null))
        assertEquals(16, LamiSupertonicVocoderWindowPolicy.select("あ".repeat(39) + "😀", null))
    }

    @Test fun `explicit tail frames must cover the configured chunk`() {
        LamiSupertonicVocoderWindowPolicy.validate(32, 32)
        LamiSupertonicVocoderWindowPolicy.validate(32, 33)
        assertThrows(IllegalArgumentException::class.java) {
            LamiSupertonicVocoderWindowPolicy.validate(32, 16)
        }
    }

    @Test fun `explicit tail frames must cover the longest adaptive chunk`() {
        assertThrows(IllegalArgumentException::class.java) {
            LamiSupertonicVocoderWindowPolicy.validate(null, 15)
        }
        LamiSupertonicVocoderWindowPolicy.validate(null, 16)
        LamiSupertonicVocoderWindowPolicy.validate(null, LamiSupertonicVocoderWindowPolicy.ADAPTIVE_TAIL_FRAMES)
    }

    @Test fun `zero and omitted tails allow disabled and automatic chunks`() {
        for (chunk in listOf(null, 0, 256)) {
            LamiSupertonicVocoderWindowPolicy.validate(chunk, null)
            LamiSupertonicVocoderWindowPolicy.validate(chunk, 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LamiSupertonicVocoderWindowPolicy.validate(0, 1)
        }
    }

    @Test fun `chunk and tail frame ranges match native limits`() {
        LamiSupertonicVocoderWindowPolicy.validate(1, 1)
        LamiSupertonicVocoderWindowPolicy.validate(256, 256)
        for (frames in listOf(-1, 257)) {
            assertThrows(IllegalArgumentException::class.java) {
                LamiSupertonicVocoderWindowPolicy.validate(frames, null)
            }
            assertThrows(IllegalArgumentException::class.java) {
                LamiSupertonicVocoderWindowPolicy.validate(1, frames)
            }
        }
    }
}
