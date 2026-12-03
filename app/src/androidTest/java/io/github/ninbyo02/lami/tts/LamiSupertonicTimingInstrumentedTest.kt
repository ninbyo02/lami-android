package io.github.ninbyo02.lami.tts

import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

class LamiSupertonicTimingInstrumentedTest {
    @Test
    @Suppress("DEPRECATION")
    fun comparesWarmThreadCounts() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e supertonicTiming true with Supertonic Light5 installed",
            arguments.getString("supertonicTiming") == "true")
        val candidateThreads = arguments.getString("supertonicTimingThreads")?.toInt() ?: 6
        val vocoderFrames = arguments.getString("supertonicTimingVocoderFrames")?.toInt()
        val compareVocoder = arguments.getString("supertonicTimingCompareVocoder") == "true"
        val models = listOf(4, candidateThreads).mapIndexed { index, threads ->
            supertonicAuditionModels(instrumentation.targetContext, numThreads = threads,
                vocoderFrames = if (compareVocoder && index == 0) null else vocoderFrames)
                .single { it.id == "supertonic3-light5" }
                .also { it.unavailableReason?.let { reason -> error(reason) } }
        }
        check(LamiSupertonicStreamingRuntime.available) { "Supertonic native streaming is unavailable" }

        val power = instrumentation.targetContext.getSystemService(PowerManager::class.java)
        val wake = power.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "LAMI:SupertonicTiming")
        wake.acquire(180_000L)
        try {
            compare(models, candidateThreads, vocoderFrames)
        } finally {
            if (wake.isHeld) wake.release()
        }
    }

    private suspend fun compare(models: List<VoiceAuditionModel>, candidateThreads: Int, vocoderFrames: Int?) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        withTimeout(180_000L) {
            val sessions = mutableListOf<LamiResidentPcmSession>()
            try {
                for (model in models) sessions += model.open()
                for (session in sessions) session.prewarm()
                for ((name, input) in fixtures) {
                    // Measure one native call, independently of chat comma/layout splitting.
                    val text = LamiSupertonicJapaneseText.normalize(input)
                    val reference = measure(sessions[0], text)
                    measure(sessions[1], text)
                    repeat(4) { round ->
                        val order = if (round % 2 == 0) listOf(0, 1) else listOf(1, 0)
                        val results = order.associateWith { mode -> measure(sessions[mode], text) }
                        val control = results.getValue(0)
                        val candidate = results.getValue(1)
                        val report = JSONObject()
                            .put("fixture", name)
                            .put("code_points", text.codePointCount(0, text.length))
                            .put("round", round + 1)
                            .put("order", if (round % 2 == 0) "AB" else "BA")
                            .put("vocoder_frames", vocoderFrames ?: JSONObject.NULL)
                            .put("control", control.report(4))
                            .put("candidate", candidate.report(candidateThreads))
                        instrumentation.sendStatus(0, Bundle().apply { putString("supertonic_timing", report.toString()) })
                        for (result in listOf(control, candidate)) {
                            assertEquals("$name PCM sample count", reference.samples, result.samples)
                            assertEquals("$name PCM16 SHA-256", reference.pcm16Sha256, result.pcm16Sha256)
                        }
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    try {
                        sessions.getOrNull(1)?.close()
                    } finally {
                        sessions.firstOrNull()?.close()
                    }
                }
            }
        }
    }

    private suspend fun measure(session: LamiResidentPcmSession, text: String): Measurement {
        val chunks = mutableListOf<FloatArray>()
        val started = SystemClock.elapsedRealtimeNanos()
        var first = 0L
        var last = 0L
        session.stream(text) { pcm ->
            if (pcm.isNotEmpty()) {
                last = SystemClock.elapsedRealtimeNanos()
                if (first == 0L) first = last
                chunks += pcm
            }
        }
        check(first in started..last) { "Supertonic did not produce PCM" }
        val sampleCount = chunks.sumOf { it.size }
        val bytes = ByteBuffer.allocate(sampleCount * Short.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        for (chunk in chunks) for (sample in chunk) {
            check(sample.isFinite() && sample in -1f..1f)
            bytes.putShort((sample * Short.MAX_VALUE).toInt().toShort())
        }
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes.array()).toHexString()
        return Measurement((first - started) / 1e6, (last - started) / 1e6, chunks.size, sampleCount, hash)
    }

    private data class Measurement(
        val firstPcmMs: Double,
        val fullPcmMs: Double,
        val chunks: Int,
        val samples: Int,
        val pcm16Sha256: String,
    ) {
        fun report(threads: Int): JSONObject = JSONObject()
            .put("threads", threads)
            .put("first_pcm_ms", firstPcmMs)
            .put("full_pcm_ms", fullPcmMs)
            .put("pcm_chunks", chunks)
            .put("samples", samples)
            .put("pcm16_sha256", pcm16Sha256)
    }

    private companion object {
        val fixtures = listOf(
            "short" to "こんにちは。",
            "medium" to "画面の左側には赤い丸が大きく写っていて、右側には青い四角が見えています。",
            "long_clause" to "窓から入るやわらかな光で白い机の上に並んだ赤い丸と青い四角の色がくっきり見えています。",
        )
    }
}
