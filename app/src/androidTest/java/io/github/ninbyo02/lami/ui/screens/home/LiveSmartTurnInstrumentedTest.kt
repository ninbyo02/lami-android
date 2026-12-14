package io.github.ninbyo02.lami.ui.screens.home

import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.tts.LamiSupertonicNpuBundle
import io.github.ninbyo02.lami.tts.SpeechQualityAudio
import io.github.ninbyo02.lami.tts.supertonicAuditionModels
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class LiveSmartTurnInstrumentedTest {
    @Test fun packagedCpuModelMatchesTheReference() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val pcm = pcmBuffer(17_920)
        repeat(16_000) { sample ->
            val phase = sample % 64
            pcm.putShort((120 * (minOf(phase, 64 - phase) - 16)).toShort())
        }
        val openAt = SystemClock.elapsedRealtime()
        LiveSmartTurnModel(instrumentation.targetContext.assets).use { model ->
            val openMs = SystemClock.elapsedRealtime() - openAt
            val start = SystemClock.elapsedRealtime()
            val probability = model.predict(pcm.array())
            val scoreMs = SystemClock.elapsedRealtime() - start
            assertEquals(0.985435f, probability, 0.005f)
            pcm.rewind()
            repeat(16_000) { sample ->
                pcm.putShort((8_192 * sin(2 * PI * 440 * sample / 16_000)).toInt().toShort())
            }
            // Quantized CPU kernels can vary by architecture and runtime version.
            val continuedProbability = model.predict(pcm.array())
            assertTrue("Unexpected probability for continuation: $continuedProbability", continuedProbability in 0.05f..0.25f)
            val endpoint = LiveConversationEndpointTracker().apply {
                onSpeechActivity(true, 100L)
                onTranscript("駅の近くがいい", 800L)
                onSpeechActivity(false, 1_000L)
            }
            assertEquals(0L, endpoint.remainingSmartTurnWaitMs(1_650L, LiveTurnPrediction(probability, 1_100L)))
            assertEquals(850L, endpoint.remainingSmartTurnWaitMs(1_650L, LiveTurnPrediction(continuedProbability, 1_100L)))
            endpoint.onTranscript("これはどういう意味ですか？", 1_100)
            assertEquals(1_500L, endpoint.smartTurnEarlyEndAtMs(LiveTurnPrediction(probability, 1_100L)))
            assertNull(endpoint.smartTurnEarlyEndAtMs(LiveTurnPrediction(continuedProbability, 1_100L)))
            instrumentation.sendStatus(2, Bundle().apply {
                putLong("smartTurnOpenMs", openMs)
                putLong("smartTurnScoreMs", scoreMs)
                putFloat("smartTurnReferenceProbability", probability)
                putFloat("smartTurnContinuationProbability", continuedProbability)
            })
        }
    }

    @Test(timeout = 180_000) fun measuresJapaneseSynthesisFixtures() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("smartTurnJapaneseFixtures") == "true")
        val context = instrumentation.targetContext
        val voice = supertonicAuditionModels(context, preparedPhraseCacheEnabled = false)
            .first { it.id == LamiSupertonicNpuBundle.MODEL_ID }
        assertTrue(voice.unavailableReason, voice.unavailableReason == null)
        val fixtures = listOf(
            Fixture("weather", "明日の天気を教えてください。"),
            Fixture("afternoon", "午後ならどうですか？"),
            Fixture("brief", "もう少し短く説明してください。"),
            Fixture("connector", "それで", resumeAfterMs = 900L),
            Fixture("unfinished", "京都に行くんだけど", resumeAfterMs = 900L),
            Fixture("longerRequest", "朝の支度を早めたい", resumeAfterMs = 900L),
        )
        val speech = voice.open()
        try {
            LiveSmartTurnModel(context.assets).use { model ->
                for ((id, text, resumeAfterMs) in fixtures) {
                    val pcm = nearPause(speech.synthesize(text))
                    val start = SystemClock.elapsedRealtime()
                    val probability = model.predict(pcm)
                    val elapsed = SystemClock.elapsedRealtime() - start
                    val legacyWait = LiveConversationEndpointPolicy.silenceMs(text)
                    val ends = probability > 0.5f
                    instrumentation.sendStatus(2, Bundle().apply {
                        putString("smartTurnFixture", id)
                        putLong("smartTurnDecisionMs", elapsed)
                        putFloat("smartTurnProbability", probability)
                        putBoolean("smartTurnEnds", ends)
                        putLong("legacyWaitMs", legacyWait)
                        if (resumeAfterMs != null) {
                            putLong("resumeAfterMs", resumeAfterMs)
                            putBoolean("smartTurnWouldCutOff", ends && elapsed < resumeAfterMs)
                            putBoolean("legacyWouldCutOff", legacyWait < resumeAfterMs)
                        }
                    })
                }
            }
        } finally {
            speech.close()
        }
    }

    private data class Fixture(val id: String, val text: String, val resumeAfterMs: Long? = null)

    private fun nearPause(pcm24k: FloatArray): ByteArray {
        val audio = SpeechQualityAudio.forRecognition(pcm24k)
        val lastVoiced = audio.indexOfLast { abs(it) > 0.01f }
        require(lastVoiced >= 0)
        val end = minOf(audio.size, lastVoiced + 1_601)
        val start = (end - 128_000).coerceAtLeast(0)
        val pcm = pcmBuffer(end - start)
        for (i in start until end) pcm.putShort((audio[i].coerceIn(-1f, 1f) * 32767).toInt().toShort())
        return pcm.array()
    }

    private fun pcmBuffer(samples: Int) = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
}
