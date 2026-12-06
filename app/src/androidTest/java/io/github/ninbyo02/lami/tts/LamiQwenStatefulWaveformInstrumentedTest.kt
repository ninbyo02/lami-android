package io.github.ninbyo02.lami.tts

import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

class LamiQwenStatefulWaveformInstrumentedTest {
    @Test
    @Suppress("DEPRECATION")
    fun replaysSelectedGpuVoiceCodesWithStatefulWaveform() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e qwenGpuStatefulWaveform true", args.getString("qwenGpuStatefulWaveform") == "true")
        assumeTrue("Requires SM8750 arm64", Build.SOC_MODEL.equals("SM8750", ignoreCase = true) &&
            "arm64-v8a" in Build.SUPPORTED_ABIS)
        val context = instrumentation.targetContext
        val files = context.filesDir.canonicalFile
        val power = context.getSystemService(PowerManager::class.java)
        val wake = power.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "LAMI:QwenStatefulWaveformTest")
        wake.acquire(5 * 60_000L)
        try {
            withTimeout(240_000) {
                val checkActive: suspend () -> Unit = { currentCoroutineContext().ensureActive() }
                val models = files.resolve("local_models/tts_audition/qwen3")
                val managed = models.resolve("lami-cute")
                val reference = LamiQwenAuditionRuntime.open(
                    directory = if (managed.isDirectory) managed else files.resolve("local_models/lami_tts/prepared_hai"),
                    openTalker = null,
                    openPredictor = null,
                    loadWaveformDecoder = false,
                    gpuBundle = LamiQwenGpuBundle.read(models.resolve(LamiQwenGpuBundle.DIRECTORY_NAME)),
                    checkActive = checkActive,
                )
                try {
                    LamiQwenStatefulWaveform.open(files.resolve(LamiQwenStatefulWaveform.DIAGNOSTIC_RELATIVE_PATH), checkActive)
                        .use { candidate ->
                            for ((text, frames) in listOf("こんにちは。" to 15, "こんにちは。ラミィがお手伝いします。" to 35)) {
                                val codes = reference.generateAudioCodes(text, checkActive = checkActive)
                                assertEquals(frames * CODEBOOKS, codes.size)
                                val started = SystemClock.elapsedRealtimeNanos()
                                val expected = reference.decodeAudioCodes(codes)
                                val gpuMs = (SystemClock.elapsedRealtimeNanos() - started) / 1e6
                                var firstPcm: FloatArray? = null
                                for (width in listOf(4, 8)) {
                                    candidate.reset()
                                    val output = FloatArray(expected.size)
                                    var offset = 0
                                    var firstMs = 0.0
                                    val replayStarted = SystemClock.elapsedRealtimeNanos()
                                    while (offset < frames) {
                                        checkActive()
                                        val count = if (offset == 0) 2 else minOf(width, frames - offset)
                                        val chunk = sliceCodes(codes, frames, offset, count)
                                        val pcm = candidate.append(chunk)
                                        assertEquals(count * LamiQwenBundleContract.SAMPLES_PER_FRAME, pcm.size)
                                        if (offset == 0) {
                                            firstMs = (SystemClock.elapsedRealtimeNanos() - replayStarted) / 1e6
                                            val previous = firstPcm
                                            if (previous == null) firstPcm = pcm else assertArrayEquals(previous, pcm, 0f)
                                        }
                                        pcm.copyInto(output, offset * LamiQwenBundleContract.SAMPLES_PER_FRAME)
                                        offset += count
                                        assertEquals(offset, candidate.decodedFrames)
                                    }
                                    val totalMs = (SystemClock.elapsedRealtimeNanos() - replayStarted) / 1e6
                                    val (maxAbsolute, rms) = difference(expected, output)
                                    val tail = difference(expected, output, expected.size - LamiQwenBundleContract.SAMPLES_PER_FRAME)
                                    val report = JSONObject().put("text", text).put("frames", frames).put("width", width)
                                        .put("gpu_decoder_ms", gpuMs).put("first_pcm_ms", firstMs).put("decoder_ms", totalMs)
                                        .put("max_abs", maxAbsolute).put("rms", rms)
                                        .put("tail_max_abs", tail.first).put("tail_rms", tail.second)
                                    instrumentation.sendStatus(0, Bundle().apply { putString("qwen_stateful_waveform_parity", report.toString()) })
                                    assertTrue("Waveform parity $report", maxAbsolute <= 1e-5 && rms <= 1e-6)
                                    assertTrue("Waveform tail parity $report", tail.first <= 1e-5 && tail.second <= 1e-6)
                                }
                            }
                        }
                } finally {
                    reference.close()
                }
            }
        } finally {
            if (wake.isHeld) wake.release()
        }
    }

    private fun sliceCodes(codes: LongArray, frames: Int, offset: Int, count: Int): LongArray =
        LongArray(CODEBOOKS * count) { index -> codes[(index / count) * frames + offset + index % count] }

    private fun difference(expected: FloatArray, actual: FloatArray, start: Int = 0): Pair<Double, Double> {
        assertEquals(expected.size, actual.size)
        var peak = 0.0
        var sum = 0.0
        for (index in start until expected.size) {
            val delta = abs(expected[index].toDouble() - actual[index])
            peak = maxOf(peak, delta)
            sum += delta * delta
        }
        return peak to sqrt(sum / (expected.size - start))
    }

    private companion object {
        const val CODEBOOKS = 16
    }
}
