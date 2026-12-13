package io.github.ninbyo02.lami.tts

import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LamiSupertonicGpuInstrumentedTest {
    @Test fun gpuSpeechSurvivesClosingAndReopeningTheVoiceSession() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Pass -e supertonicGpuLifecycle true with the GPU bundle installed",
            InstrumentationRegistry.getArguments().getString("supertonicGpuLifecycle") == "true")
        assertTrue("NX733J GPU runtime required", LamiSupertonicGpuBundle.supportedDevice())
        val context = instrumentation.targetContext
        val voice = supertonicAuditionModels(context, normalChatPlayback = true, preparedPhraseCacheEnabled = false)
            .single { it.id == LamiSupertonicGpuBundle.MODEL_ID }
        assertNull(voice.unavailableReason, voice.unavailableReason)
        withTimeout(120_000) {
            repeat(4) { index ->
                val session = voice.open()
                try {
                    do {
                        session.prewarm()
                        if (session.hasPendingPrewarm) delay(100)
                    } while (session.hasPendingPrewarm)
                    val gpu = session as LamiGpuExperimentSession
                    assertEquals("GPU preparation in session ${index + 1}", 1, gpu.gpuPreparationState)
                    val pcm = session.synthesize("もしもし。聞こえていますか。")
                    assertTrue("Audio from session ${index + 1}", pcm.isNotEmpty() && pcm.all { it.isFinite() })
                    assertEquals(1, gpu.gpuPreparationState)
                    if (index == 1) {
                        gpu.releaseGpuMemory()
                        assertEquals(-2, gpu.gpuPreparationState)
                    }
                } finally {
                    withContext(NonCancellable) { session.close() }
                }
                // The native worker can terminate just after close() returns.
                delay(350)
                val mappedRuntimeLibraries = File("/proc/self/maps").useLines { lines ->
                    lines.filter { "/light5-gpu-fp32/runtime/" in it }
                        .map { it.substringAfterLast('/') }
                        .toSet()
                }
                assertTrue("LiteRT thread cleanup code must remain mapped after closing the session",
                    mappedRuntimeLibraries.containsAll(listOf("libLiteRt.so", "libLiteRtClGlAccelerator.so")))
                instrumentation.sendStatus(0, Bundle().apply { putInt("voice_sessions_closed", index + 1) })
            }
        }
    }

    @Test fun fp32GpuMatchesCpuForVariableJapaneseAndStreamsBeforeCompletion() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e supertonicGpuExperiment true with the GPU bundle installed",
            args.getString("supertonicGpuExperiment") == "true")
        val context = instrumentation.targetContext
        assertTrue("NX733J GPU runtime required", LamiSupertonicGpuBundle.supportedDevice())
        val folder = File(context.filesDir, "diagnostics/light5-gpu").apply { mkdirs() }
        val texts = listOf("はい。", "こんにちは。ラミィです。", "今日は十二月十日、木曜日です。",
            "照明を少し暗くして、エアコンを二十六度にしました。", "GPUで読み上げています。")
        fun model(gpu: Boolean) = supertonicAuditionModels(context, numThreads = 6, vocoderFrames = 8,
            vocoderTailFrames = 32, profileStages = true, normalChatPlayback = true,
            preparedPhraseCacheEnabled = false, generationStepsOverride = 5,
            gpuAccelerationEnabled = gpu).single { it.id == LamiSupertonicGpuBundle.MODEL_ID }
        val references = mutableListOf<FloatArray>()
        val cpu = model(false).open()
        try {
            for ((index, text) in texts.withIndex()) {
                val pcm = cpu.synthesize(text)
                references += pcm
                val bytes = ByteBuffer.allocate(pcm.size * 4).order(ByteOrder.LITTLE_ENDIAN)
                pcm.forEach(bytes::putFloat)
                File(folder, "cpu-case-$index.f32le").writeBytes(bytes.array())
            }
        } finally { withContext(NonCancellable) { cpu.close() } }
        val gpu = model(true).open()
        val report = JSONObject().put("precision", "fp32").put("corpus", JSONArray(texts))
        val cases = JSONArray()
        try {
            val prepare = SystemClock.elapsedRealtime()
            withTimeout(90_000) {
                do { gpu.prewarm(); if (gpu.hasPendingPrewarm) delay(100) } while (gpu.hasPendingPrewarm)
            }
            assertEquals("The experiment must use the GPU, not its CPU fallback", 1,
                (gpu as LamiGpuExperimentSession).gpuPreparationState)
            report.put("prepare_ms", SystemClock.elapsedRealtime() - prepare)
            for ((index, text) in texts.withIndex()) {
                val begin = SystemClock.elapsedRealtime()
                var firstPcm = -1L
                val blocks = mutableListOf<FloatArray>()
                gpu.stream(text) {
                    if (it.isNotEmpty()) {
                        if (firstPcm < 0) firstPcm = SystemClock.elapsedRealtime() - begin
                        blocks += it.copyOf()
                    }
                }
                val total = SystemClock.elapsedRealtime() - begin
                val actual = FloatArray(blocks.sumOf { it.size })
                var offset = 0
                for (block in blocks) { block.copyInto(actual, offset); offset += block.size }
                val expected = references[index]
                assertEquals("$text sample count", expected.size, actual.size)
                var maximum = 0f
                for (i in actual.indices) { assertTrue(actual[i].isFinite()); maximum = maxOf(maximum, abs(actual[i] - expected[i])) }
                val pcm = File(folder, "case-$index.f32le")
                val bytes = ByteBuffer.allocate(actual.size * 4).order(ByteOrder.LITTLE_ENDIAN)
                actual.forEach(bytes::putFloat); pcm.writeBytes(bytes.array())
                val row = JSONObject().put("text", text).put("first_pcm_ms", firstPcm).put("total_ms", total)
                    .put("chunks", blocks.size).put("samples", actual.size).put("max_abs_cpu_gpu", maximum.toDouble())
                cases.put(row)
                instrumentation.sendStatus(0, Bundle().apply { putString("light5_gpu_case", row.toString()) })
                assertTrue("$text CPU/GPU output error $maximum", maximum <= 0.002f)
                assertTrue("PCM must arrive", firstPcm >= 0 && blocks.isNotEmpty())
                assertTrue("A sentence must produce multiple native chunks", blocks.size > 1)
                assertTrue("The first chunk must arrive before synthesis finishes", firstPcm < total)
            }
            report.put("resident_gpu_pss_kib", Debug.MemoryInfo().also(Debug::getMemoryInfo).totalPss)
            val first = CompletableDeferred<Unit>()
            val speech = launch { gpu.stream(texts[3]) { first.complete(Unit); delay(10) } }
            withTimeout(10_000) { first.await() }
            val cancelled = SystemClock.elapsedRealtime()
            gpu.cancel()
            speech.cancelAndJoin()
            report.put("cancel_ms", SystemClock.elapsedRealtime() - cancelled)
            assertTrue("Cancellation must release the caller promptly", SystemClock.elapsedRealtime() - cancelled < 2_000)
            (gpu as LamiGpuExperimentSession).releaseGpuMemory()
            assertEquals(-2, gpu.gpuPreparationState)
            val fallback = gpu.synthesize(texts[0])
            assertEquals(references[0].size, fallback.size)
            assertTrue("Memory-pressure fallback must preserve FP32 output",
                fallback.indices.maxOf { abs(fallback[it] - references[0][it]) } <= 0.002f)
            report.put("memory_pressure_cpu_fp32_fallback", true)
            report.put("cases", cases).put("pss_kib", Debug.MemoryInfo().also(Debug::getMemoryInfo).totalPss)
            File(folder, "parity.json").writeText(report.toString(2))
            instrumentation.sendStatus(0, Bundle().apply { putString("light5_gpu_parity", report.toString()) })
        } finally { withContext(NonCancellable) { gpu.close() } }
    }
}
