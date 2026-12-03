package io.github.ninbyo02.lami.tts

import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.media.AudioTrack
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class LamiQwenPairedSegmentInstrumentedTest {
    @Test
    @Suppress("DEPRECATION")
    fun openingPairUsesPrecedingAudioWithoutChangingPcm() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Pass -e qwenOpeningPairParity true with the BF16 and stateful GPU assets installed",
            InstrumentationRegistry.getArguments().getString("qwenOpeningPairParity") == "true")
        assumeTrue(Build.SOC_MODEL.equals("SM8750", ignoreCase = true))
        val context = instrumentation.targetContext
        val wake = context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "LAMI:QwenOpeningPairParity")
        wake.acquire(240_000L)
        try {
            withTimeout(235_000L) {
                withContext(Dispatchers.IO) {
                    val home = context.filesDir.canonicalFile.resolve("local_models/tts_audition/qwen3")
                    val active: suspend () -> Unit = { currentCoroutineContext().ensureActive() }
                    val runtime = LamiQwenAuditionRuntime.open(
                        directory = home.resolve("lami-cute"),
                        openTalker = null,
                        openPredictor = null,
                        loadWaveformDecoder = false,
                        gpuBundle = LamiQwenGpuBundle.read(home.resolve(LamiQwenGpuBundle.DIRECTORY_NAME)),
                        preferBf16Predictor = true,
                        manageWaveformResidency = true,
                        allowStatefulWaveform = true,
                        checkActive = active,
                    )
                    try {
                        assertTrue(runtime.prepareStatefulWaveform(active))
                        val texts = runtime.split("画面の左側には赤い丸が大きく写っていて、右側には青い四角が見えています。")
                        assertEquals(2, texts.size)
                        suspend fun playPair(useLead: Boolean): FloatArray = coroutineScope {
                            val pcm = Channel<FloatArray>(2)
                            val captured = mutableListOf<FloatArray>()
                            val started = CompletableDeferred<Long>()
                            val requested = SystemClock.elapsedRealtime()
                            var firstPcmMs = -1L
                            var underruns = -1
                            val playback = async {
                                playVoicePcm(pcm, started, output = null, prepareTrackBeforePcm = true,
                                    onTrackReady = { assertEquals(AudioTrack.SUCCESS, it.setVolume(0f)) },
                                    onTrackDrained = { underruns = it.underrunCount })
                            }
                            try {
                                streamQwenOpeningPair(texts[0], texts[1], active,
                                    stream = { text, partial, lead, receive ->
                                        runtime.streamSynthesis(text, active, partial,
                                            playbackLeadSamples = if (useLead) lead else 0, emit = receive)
                                    },
                                    emit = {
                                        if (firstPcmMs < 0) firstPcmMs = SystemClock.elapsedRealtime() - requested
                                        captured += it.copyOf()
                                        pcm.send(it)
                                    })
                            } finally {
                                pcm.close()
                            }
                            playback.await()
                            val result = flatten(captured)
                            val report = JSONObject().put("preceding_audio_headroom", useLead)
                                .put("first_pcm_ms", firstPcmMs)
                                .put("playback_ms", started.await() - requested)
                                .put("complete_ms", SystemClock.elapsedRealtime() - requested)
                                .put("samples", result.size).put("underruns", underruns)
                            instrumentation.sendStatus(0, Bundle().apply {
                                putString("qwen_opening_pair", report.toString())
                            })
                            result
                        }
                        val baseline = playPair(false)
                        val candidate = playPair(true)
                        assertTrue(baseline.isNotEmpty())
                        assertArrayEquals("Earlier playback must preserve every sample", baseline, candidate, 0f)
                    } finally {
                        runtime.close()
                    }
                }
            }
        } finally {
            if (wake.isHeld) wake.release()
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun laneDeliveryDoesNotReplayCommittedPcmWhenFollowingLaneFails() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Pass -e qwenLaneDeliveryParity true with the BF16 and stateful GPU assets installed",
            InstrumentationRegistry.getArguments().getString("qwenLaneDeliveryParity") == "true")
        assumeTrue(Build.SOC_MODEL.equals("SM8750", ignoreCase = true))
        val context = instrumentation.targetContext
        val wake = context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "LAMI:QwenLaneDeliveryParity")
        wake.acquire(150_000L)
        try {
            withTimeout(145_000L) {
                withContext(Dispatchers.IO) {
                    val home = context.filesDir.canonicalFile.resolve("local_models/tts_audition/qwen3")
                    val active: suspend () -> Unit = { currentCoroutineContext().ensureActive() }
                    val runtime = LamiQwenAuditionRuntime.open(
                        directory = home.resolve("lami-cute"),
                        openTalker = null,
                        openPredictor = null,
                        loadWaveformDecoder = false,
                        gpuBundle = LamiQwenGpuBundle.read(home.resolve(LamiQwenGpuBundle.DIRECTORY_NAME)),
                        preferBf16Predictor = true,
                        manageWaveformResidency = true,
                        allowStatefulWaveform = true,
                        checkActive = active,
                    )
                    try {
                        assertTrue(runtime.supportsStageOverlap)
                        assertTrue("Lane delivery requires the stateful GPU waveform", runtime.prepareStatefulWaveform(active))
                        val text = "こんにちは。"
                        suspend fun serialPcm(): FloatArray {
                            val chunks = mutableListOf<FloatArray>()
                            runtime.streamSynthesis(text, active, allowPartialPlayback = false) { chunks += it }
                            return flatten(chunks)
                        }
                        val reference = serialPcm()
                        assertTrue(reference.isNotEmpty())
                        val interrupted = runCatching {
                            runtime.tryStreamOverlappedSynthesis(listOf(text, text), active, releaseEachLane = true) {
                                throw CancellationException("Stop while sending PCM")
                            }
                        }.exceptionOrNull()
                        assertTrue("Cancellation must reach the caller", interrupted is CancellationException)
                        val received = mutableListOf<FloatArray>()
                        val failed = runCatching {
                            runtime.tryStreamOverlappedSynthesis(listOf(text, "<|"), active, releaseEachLane = true) {
                                received += it
                            }
                        }.exceptionOrNull()
                        assertTrue("An invalid uncommitted lane must fail its serial retry", failed is IllegalArgumentException)
                        assertArrayEquals("Only the first lane may be delivered", reference, flatten(received), 0f)
                        assertArrayEquals("A following request must still work", reference, serialPcm(), 0f)
                        instrumentation.sendStatus(0, Bundle().apply {
                            putString("qwen_lane_delivery", "pcm_exact=true no_duplicate=true cancellation_propagates=true")
                        })
                    } finally {
                        runtime.close()
                    }
                }
            }
        } finally {
            if (wake.isHeld) wake.release()
        }
    }

    private fun flatten(chunks: List<FloatArray>): FloatArray {
        val all = FloatArray(chunks.sumOf { it.size })
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(all, offset)
            offset += chunk.size
        }
        return all
    }

    @Test
    @Suppress("DEPRECATION")
    fun overlappedCodeStagesPreserveOutputAfterCancellation() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Pass -e qwenStageOverlapParity true with the BF16 assets installed",
            InstrumentationRegistry.getArguments().getString("qwenStageOverlapParity") == "true")
        assumeTrue(Build.SOC_MODEL.equals("SM8750", ignoreCase = true))
        val context = instrumentation.targetContext
        val wake = context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "LAMI:QwenStageOverlapParity")
        wake.acquire(180_000L)
        try {
            withTimeout(175_000L) {
                withContext(Dispatchers.IO) {
                    val home = context.filesDir.canonicalFile.resolve("local_models/tts_audition/qwen3")
                    val active: suspend () -> Unit = { currentCoroutineContext().ensureActive() }
                    val runtime = LamiQwenAuditionRuntime.open(
                        directory = home.resolve("lami-cute"),
                        openTalker = null,
                        openPredictor = null,
                        loadWaveformDecoder = false,
                        gpuBundle = LamiQwenGpuBundle.read(home.resolve(LamiQwenGpuBundle.DIRECTORY_NAME)),
                        preferBf16Predictor = true,
                        manageWaveformResidency = true,
                        checkActive = active,
                    )
                    try {
                        assertTrue("The test requires the Adreno and BF16 path", runtime.supportsStageOverlap)
                        val texts = listOf("画面に赤い丸が見えます。", "窓の右側には青い箱が置いてあります。")
                        val serialStart = SystemClock.elapsedRealtime()
                        val expected = texts.map { runtime.generateAudioCodes(it, checkActive = active) }
                        val serialMs = SystemClock.elapsedRealtime() - serialStart
                        val checkpoints = AtomicInteger()
                        val interrupted = runCatching {
                            runtime.generateOverlappedAudioCodes(texts) {
                                active()
                                if (checkpoints.incrementAndGet() == 137) throw CancellationException("Test cancellation")
                            }
                        }.exceptionOrNull()
                        assertTrue("Cancelling one lane must cancel the pair", interrupted is CancellationException)
                        val overlapStart = SystemClock.elapsedRealtime()
                        val result = runtime.generateOverlappedAudioCodes(texts, active)
                        val overlapMs = SystemClock.elapsedRealtime() - overlapStart
                        for (lane in texts.indices) {
                            assertArrayEquals("Acoustic codes in lane $lane", expected[lane], result.codes[lane])
                        }
                        assertTrue("Talker and Code Predictor must execute concurrently", result.overlapNanos > 0)
                        val report = JSONObject().put("serial_ms", serialMs).put("parallel_ms", overlapMs)
                            .put("overlap_ms", result.overlapNanos / 1_000_000.0)
                            .put("frames", expected.map { it.size / 16 }.sum())
                            .put("codes_bit_exact", true).put("restarted_after_cancellation", true)
                        instrumentation.sendStatus(0, Bundle().apply { putString("qwen_stage_overlap", report.toString()) })
                    } finally {
                        runtime.close()
                    }
                }
            }
        } finally {
            if (wake.isHeld) wake.release()
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun pairedCodesMatchSerialAndRecoverAfterCancellation() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Pass -e qwenPairedParity true with the BF16 assets installed",
            InstrumentationRegistry.getArguments().getString("qwenPairedParity") == "true")
        assumeTrue(Build.SOC_MODEL.equals("SM8750", ignoreCase = true))
        val context = instrumentation.targetContext
        val wake = context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "LAMI:QwenPairedParity")
        wake.acquire(180_000L)
        try {
            withTimeout(175_000L) {
                withContext(Dispatchers.IO) {
                    val qwen = context.filesDir.canonicalFile.resolve("local_models/tts_audition/qwen3")
                    val active: suspend () -> Unit = { currentCoroutineContext().ensureActive() }
                    val runtime = LamiQwenAuditionRuntime.open(
                        directory = qwen.resolve("lami-cute"),
                        openTalker = null,
                        openPredictor = null,
                        loadWaveformDecoder = false,
                        gpuBundle = LamiQwenGpuBundle.read(qwen.resolve(LamiQwenGpuBundle.DIRECTORY_NAME)),
                        preferBf16Predictor = true,
                        manageWaveformResidency = true,
                        checkActive = active,
                    )
                    try {
                        assertTrue("Use the production BF16 serial route", runtime.usesBf16Predictor)
                        val fixtures = listOf(
                            listOf("こんにちは。", "窓の左側には青い箱が見えています。"),
                            runtime.split("画面の左側には赤い丸が大きく写っていて、右側には青い四角が見えています。"),
                        )
                        for ((index, texts) in fixtures.withIndex()) {
                            assertEquals(2, texts.size)
                            val serialStarted = SystemClock.elapsedRealtime()
                            val expected = texts.map { runtime.generateAudioCodes(it, checkActive = active) }
                            val serialMs = SystemClock.elapsedRealtime() - serialStarted
                            if (index == 1) {
                                var checkpoints = 0
                                val failure = runCatching {
                                    runtime.generatePairedAudioCodes(texts) {
                                        active()
                                        if (++checkpoints == 137) throw CancellationException("Test cancellation")
                                    }
                                }.exceptionOrNull()
                                assertTrue("Cancellation must propagate from two-segment generation",
                                    failure is CancellationException && checkpoints == 137)
                            }
                            val pairedStarted = SystemClock.elapsedRealtime()
                            val actual = runtime.generatePairedAudioCodes(texts, active)
                            val pairedMs = SystemClock.elapsedRealtime() - pairedStarted
                            assertEquals(2, actual.codes.size)
                            for (lane in expected.indices) {
                                assertArrayEquals("Fixture $index segment $lane", expected[lane], actual.codes[lane])
                            }
                            assertTrue("The paired predictor must execute", actual.pairedFrames > 0)
                            if (index == 0) assertTrue("The unequal fixture must exercise the serial tail", actual.singleFrames > 0)
                            val report = JSONObject().put("fixture", index + 1)
                                .put("segment_a_frames", expected[0].size / 16)
                                .put("segment_b_frames", expected[1].size / 16)
                                .put("paired_frames", actual.pairedFrames).put("single_frames", actual.singleFrames)
                                .put("serial_ms", serialMs).put("paired_ms", pairedMs)
                                .put("codes_bit_exact", true).put("restarted_after_cancellation", index == 1)
                            instrumentation.sendStatus(0, Bundle().apply { putString("qwen_paired_codec", report.toString()) })
                        }
                    } finally {
                        runtime.close()
                    }
                }
            }
        } finally {
            if (wake.isHeld) wake.release()
        }
    }
}
