package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.asr.foundation.audio.Pcm16Frame
import io.github.ninbyo02.lami.asr.foundation.vad.EnergyVadEngine
import io.github.ninbyo02.lami.asr.foundation.vad.VadEngine
import io.github.ninbyo02.lami.asr.foundation.vad.VadEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class HaasLiveVadTest {
    @Test fun aLoudNeuralVadFalseStartDoesNotBecomeAMicrophoneUtterance() {
        val random = Random(52)
        HaasLiveVad(EnergyVadEngine()).use { vad ->
            repeat(100) {
                val noise = ShortArray(320) { random.nextInt(-3_000, 3_001).toShort() }
                assertEquals(VadEvent.Silence, vad.accept(Pcm16Frame(16_000, noise)))
            }
            assertEquals(VadEvent.Silence, vad.accept(Pcm16Frame(16_000, ShortArray(320))))
        }
    }

    @Test fun speechCanStartDuringNoiseAndUnvoicedAudioContinuesTheUtterance() {
        val random = Random(13)
        val voice = ShortArray(320) { (1_600 * sin(2 * PI * 200 * it / 16_000)).toInt().toShort() }
        val noise = ShortArray(320) { random.nextInt(-3_000, 3_001).toShort() }
        val silence = ShortArray(320)
        HaasLiveVad(EnergyVadEngine()).use { vad ->
            repeat(5) { assertEquals(VadEvent.Silence, vad.accept(Pcm16Frame(16_000, noise))) }
            val events = List(5) { vad.accept(Pcm16Frame(16_000, voice)) }
            assertEquals(1, events.count { it == VadEvent.SpeechStarted })
            assertEquals(VadEvent.Speech, events.last())
            assertEquals(VadEvent.Speech, vad.accept(Pcm16Frame(16_000, noise)))
            assertEquals(VadEvent.SpeechEnded, vad.accept(Pcm16Frame(16_000, silence)))
            assertTrue(List(8) { vad.accept(Pcm16Frame(16_000, noise)) }.all { it == VadEvent.Silence })
        }
    }

    @Test fun aDcOffsetCannotQualifyAsSpeech() {
        HaasLiveVad(EnergyVadEngine()).use { vad ->
            val dc = Pcm16Frame(16_000, ShortArray(320) { 2_000 })
            repeat(20) { assertEquals(VadEvent.Silence, vad.accept(dc)) }
        }
    }

    @Test fun sustainedNoiseCannotKeepTheSpeechIntervalOpen() {
        val random = Random(52)
        val voice = ShortArray(320) { (1_600 * sin(2 * PI * 200 * it / 16_000)).toInt().toShort() }
        HaasLiveVad(EnergyVadEngine()).use { vad ->
            assertTrue(List(10) { vad.accept(Pcm16Frame(16_000, voice)) }.contains(VadEvent.SpeechStarted))
            val events = List(35) {
                val noise = ShortArray(320) { random.nextInt(-3_000, 3_001).toShort() }
                vad.accept(Pcm16Frame(16_000, noise))
            }
            assertEquals(1, events.count { it == VadEvent.SpeechEnded })
            assertTrue(events.dropWhile { it != VadEvent.SpeechEnded }.drop(1).all { it == VadEvent.Silence })
        }
    }

    @Test fun aStableMicrophoneNoiseFloorRequiresARealIncreaseInSpeechEnergy() {
        var neuralDetected = false
        val neural = object : VadEngine {
            override fun accept(frame: Pcm16Frame) = if (neuralDetected) VadEvent.Speech else VadEvent.Silence
            override fun reset() = Unit
            override fun close() = Unit
        }
        val background = ShortArray(320) { (350 * sin(2 * PI * 200 * it / 16_000)).toInt().toShort() }
        val voice = ShortArray(320) { (1_600 * sin(2 * PI * 200 * it / 16_000)).toInt().toShort() }
        HaasLiveVad(neural).use { vad ->
            repeat(100) { vad.accept(Pcm16Frame(16_000, background)) }
            neuralDetected = true
            assertTrue(List(20) { vad.accept(Pcm16Frame(16_000, background)) }.all { it == VadEvent.Silence })
            assertTrue(List(10) { vad.accept(Pcm16Frame(16_000, voice)) }.contains(VadEvent.SpeechStarted))
        }
    }

    @Test fun aPhoneScreenTurnRequiresSustainedNearbySpeechPeaks() {
        val weak = ShortArray(320) { (600 * sin(2 * PI * 200 * it / 16_000)).toInt().toShort() }
        val voiced = ShortArray(320) { (900 * sin(2 * PI * 200 * it / 16_000)).toInt().toShort() }
        HaasLiveVad(EnergyVadEngine(startThresholdRms = 200.0, continueThresholdRms = 100.0),
            minimumStartPeakRms = 500.0).use { vad ->
            assertTrue(List(70) { vad.accept(Pcm16Frame(16_000, weak)) }.all { it == VadEvent.Silence })
            assertEquals(1, List(10) { vad.accept(Pcm16Frame(16_000, voiced)) }.count { it == VadEvent.SpeechStarted })
            assertEquals(VadEvent.Speech, vad.accept(Pcm16Frame(16_000, weak)))
        }
    }
}
