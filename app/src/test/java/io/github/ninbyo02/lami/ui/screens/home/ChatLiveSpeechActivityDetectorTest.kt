package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class ChatLiveSpeechActivityDetectorTest {
    private fun frame(level: Int) = ByteArray(640) { index ->
        if (index % 2 == 0) level.toByte() else (level shr 8).toByte()
    }

    @Test fun requiresSustainedSpeechAndSilenceAndDoesNotRepeatTransitions() {
        ChatLiveSpeechActivityDetector().use { detector ->
            assertNull(detector.accept(frame(0), 640))
            assertNull(detector.accept(frame(1_000), 640))
            assertEquals(LiveSpeechActivity(speaking = true), detector.accept(frame(1_000), 640))
            assertNull(detector.accept(frame(1_000), 640))
            repeat(4) { assertNull(detector.accept(frame(0), 640)) }
            assertEquals(LiveSpeechActivity(speaking = false), detector.accept(frame(0), 640))
            repeat(20) { assertNull(detector.accept(frame(0), 640)) }
        }
    }

    @Test fun aClickOrQuietBackgroundNoiseDoesNotStartSpeech() {
        ChatLiveSpeechActivityDetector().use { detector ->
            assertNull(detector.accept(frame(2_000), 640))
            repeat(10) { assertNull(detector.accept(frame(200), 640)) }
        }
    }

    @Test fun splitLittleEndianSamplesAndPartialReadsPreserveSpeechBoundaries() {
        val pcm = frame(-1_000) + frame(-1_000) + ByteArray(640 * 5)
        val events = mutableListOf<Boolean>()
        ChatLiveSpeechActivityDetector().use { detector ->
            var offset = 0
            for (size in listOf(1, 319, 117, 640, 203, 640, 640, 640, 640, 640)) {
                val count = minOf(size, pcm.size - offset)
                detector.accept(pcm.copyOfRange(offset, offset + count), count)?.let { events += it.speaking }
                offset += count
            }
            while (offset < pcm.size) {
                val count = minOf(640, pcm.size - offset)
                detector.accept(pcm.copyOfRange(offset, offset + count), count)?.let { events += it.speaking }
                offset += count
            }
        }
        assertEquals(listOf(true, false), events)
    }

    @Test fun aSteadyExtendedVowelKeepsTheFloorButAShortOrFadingOneDoesNot() {
        fun pauseAfter(frames: Int, amplitude: (Int) -> Int): LiveSpeechActivity? {
            return ChatLiveSpeechActivityDetector().use { detector ->
                repeat(frames) { index ->
                    val voice = pcmFrame { sample ->
                        (amplitude(index) * sin(2 * PI * 200 * sample / 16_000)).toInt()
                    }
                    detector.accept(voice, voice.size)
                }
                repeat(4) { assertNull(detector.accept(frame(0), 640)) }
                detector.accept(frame(0), 640)
            }
        }
        assertEquals(LiveSpeechActivity(false, heldVowel = true), pauseAfter(18) { 2_000 })
        assertEquals(LiveSpeechActivity(false), pauseAfter(10) { 2_000 })
        assertEquals(LiveSpeechActivity(false), pauseAfter(19) { if (it < 15) 2_000 else 750 })
    }

    @Test fun noiseAndAStartedNewSegmentCannotCarryAnEarlierHeldVowel() {
        val random = Random(4)
        val voice = pcmFrame { sample -> (2_000 * sin(2 * PI * 200 * sample / 16_000)).toInt() }
        ChatLiveSpeechActivityDetector().use { detector ->
            repeat(18) { detector.accept(voice, 640) }
            repeat(4) { detector.accept(frame(0), 640) }
            assertEquals(LiveSpeechActivity(false, heldVowel = true), detector.accept(frame(0), 640))
            repeat(18) { detector.accept(pcmFrame { random.nextInt(-2_800, 2_801) }, 640) }
            repeat(4) { detector.accept(frame(0), 640) }
            assertEquals(LiveSpeechActivity(false), detector.accept(frame(0), 640))
        }
    }

    private fun pcmFrame(sample: (Int) -> Int): ByteArray = ByteArray(640).also { bytes ->
        repeat(320) { index ->
            val value = sample(index)
            bytes[2 * index] = value.toByte()
            bytes[2 * index + 1] = (value shr 8).toByte()
        }
    }
}
