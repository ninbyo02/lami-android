package io.github.ninbyo02.lami.tts

import android.media.AudioTrack
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

class LamiSupertonicTimingInstrumentedTest {
    @Test
    fun selectedSarahAndLight5SynthesizeTheSameJapaneseText() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Pass -e supertonicSarah true with the Sarah and Light5 profiles installed",
            InstrumentationRegistry.getArguments().getString("supertonicSarah") == "true")
        check(LamiSupertonicStreamingRuntime.autoLanguageAvailable) { "The Sarah comparison requires the auto-language runtime" }
        val context = instrumentation.targetContext
        val available = supertonicAuditionModels(context, generationStepsOverride = 5)
        val sarah = available.single { it.id == SUPERTONIC_SARAH_MODEL_ID }
        val light5 = available.single { it.id == "supertonic3-light5" }
        val sarahCpu = supertonicAuditionModels(context, gpuAccelerationEnabled = false)
            .single { it.id == SUPERTONIC_SARAH_MODEL_ID }
        assertEquals("Supertonic 3 Sarah（F1）", sarah.label)
        val text = "こんにちは。今日はゆっくりお話ししましょう。"
        val mixed = "Oh, hello there! 今日はゆっくり話しましょう。"
        val report = JSONObject()
        val hasGpu = LamiSupertonicGpuBundle.supportedDevice()
        withTimeout(90_000L) {
            for ((name, model) in listOf("light5" to light5, "sarah_cpu" to sarahCpu, "sarah" to sarah)) {
                check(model.unavailableReason == null) { "${model.label}: ${model.unavailableReason}" }
                val voice = model.open()
                try {
                    val started = SystemClock.elapsedRealtime()
                    voice.prewarm()
                    val preparationMs = SystemClock.elapsedRealtime() - started
                    var preparingAudioMs: Long? = null
                    if (name == "sarah") {
                        assertEquals(listOf(text), model.splitText(text))
                        assertEquals(listOf(mixed), model.splitText(mixed))
                        if (hasGpu) {
                            val gpu = voice as LamiGpuExperimentSession
                            if (gpu.gpuPreparationState == 0) preparingAudioMs = measurePlayback(voice, text)
                            while (gpu.gpuPreparationState == 0) {
                                delay(50)
                                gpu.refreshGpuPreparation()
                            }
                            assertEquals("Sarah GPU preparation", 1, gpu.gpuPreparationState)
                        }
                    }
                    val first = measure(voice, text)
                    val result = first.report(if (hasGpu && name != "light5") 6 else 4)
                        .put("preparation_ms", preparationMs)
                    if (name == "sarah") {
                        result.put("audio_start_while_preparing_ms", preparingAudioMs ?: JSONObject.NULL)
                        result.put("audio_start_ready_ms", measurePlayback(voice, text))
                        result.put("repeat", measure(voice, text).report(if (hasGpu) 6 else 4))
                        result.put("mixed_language", measure(voice, mixed).report(if (hasGpu) 6 else 4))
                    }
                    report.put(name, result)
                } finally {
                    withContext(NonCancellable) { voice.close() }
                }
            }
        }
        instrumentation.sendStatus(0, Bundle().apply { putString("supertonic_sarah", report.toString()) })
        val candidate = report.getJSONObject("sarah")
        check(report.getJSONObject("light5").getString("pcm16_sha256") != candidate.getString("pcm16_sha256"))
        assertEquals("Sarah GPU and CPU duration", report.getJSONObject("sarah_cpu").getInt("samples"),
            candidate.getInt("samples"))
        // Published F1 with the same input, auto language and the reference speed divisor.
        assertEquals(3.284664, candidate.getInt("samples") / 24_000.0, 0.001)
        assertEquals(3.882661, candidate.getJSONObject("mixed_language").getInt("samples") / 24_000.0, 0.001)
    }

    private suspend fun measurePlayback(voice: LamiResidentPcmSession, text: String): Long = coroutineScope {
        val start = SystemClock.elapsedRealtime()
        val began = CompletableDeferred<Long>()
        val chunks = Channel<FloatArray>(2)
        launch(Dispatchers.Default) {
            try {
                voice.stream(text) { chunks.send(it) }
            } finally {
                chunks.close()
            }
        }
        withContext(Dispatchers.IO) {
            playVoicePcm(chunks, began, output = null,
                onTrackReady = { check(it.setVolume(0f) == AudioTrack.SUCCESS) }, onTrackDrained = {})
        }
        began.await() - start
    }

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
