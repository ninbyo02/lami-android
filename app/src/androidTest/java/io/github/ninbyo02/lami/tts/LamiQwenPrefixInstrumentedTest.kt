package io.github.ninbyo02.lami.tts

import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class LamiQwenPrefixInstrumentedTest {
    @Test
    fun compareCausalPrefixWithWholeUtterance() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("qwenPrefix") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val directory = instrumentation.targetContext.filesDir.resolve("local_models/tts_audition/qwen3/lami-cute")
            .canonicalFile
        val checkActive: suspend () -> Unit = { currentCoroutineContext().ensureActive() }
        val runtime = LamiQwenAuditionRuntime.open(directory, checkActive)
        try {
            val text = args.getString("qwenText") ?: "こんにちは。ラミィがお手伝いします。"
            val fullStarted = SystemClock.elapsedRealtimeNanos()
            val full = runtime.synthesize(text, checkActive)
            val fullNanos = SystemClock.elapsedRealtimeNanos() - fullStarted
            val chunks = mutableListOf<FloatArray>()
            val started = SystemClock.elapsedRealtimeNanos()
            var firstNanos = 0L
            runtime.streamSpeechPrefix(text, checkActive) { chunk ->
                if (chunks.isEmpty()) firstNanos = SystemClock.elapsedRealtimeNanos() - started
                chunks += chunk
            }
            val totalNanos = SystemClock.elapsedRealtimeNanos() - started
            assertTrue("Expected an early prefix and its remaining PCM", chunks.size == 2)
            assertEquals(full.size, chunks.sumOf { it.size })
            var offset = 0
            var peak = 0.0
            var sumSquared = 0.0
            for (chunk in chunks) for (sample in chunk) {
                val error = sample.toDouble() - full[offset++]
                peak = maxOf(peak, abs(error))
                sumSquared += error * error
            }
            val rms = sqrt(sumSquared / full.size)
            val firstSamples = chunks.first().size
            val report = JSONObject().put("first_pcm_ms", firstNanos / 1e6).put("total_ms", totalNanos / 1e6)
                .put("whole_utterance_ms", fullNanos / 1e6).put("first_audio_duration_ms", firstSamples / 24)
                .put("remaining_ready_after_first_ms", (totalNanos - firstNanos) / 1e6)
                .put("samples", full.size).put("peak_pcm_delta", peak).put("rms_pcm_delta", rms)
            instrumentation.sendStatus(0, Bundle().apply { putString("qwen_prefix_comparison", report.toString()) })
            assertTrue("Early and whole-utterance PCM differ", peak <= 1e-5 && rms <= 1e-6)
        } finally {
            runtime.close()
        }
    }
}
