package io.github.ninbyo02.lami.tts

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.ChannelIterator
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class LamiQwenStreamingPlaybackInstrumentedTest {
    @Test
    fun comparesIntegratedPlaybackAndStopsAnActiveReply() = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        val mode = arguments.getString("qwenStreamingPlayback")
        assumeTrue("Pass -e qwenStreamingPlayback compare or measure", mode != null)
        require(mode == "compare" || mode == "measure")
        assumeTrue("Requires an SM8750 arm64 device", Build.SOC_MODEL.equals("SM8750", ignoreCase = true) &&
            "arm64-v8a" in Build.SUPPORTED_ABIS)

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val output = checkNotNull(context.getSystemService(AudioManager::class.java)
            .getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }) { "Built-in speaker is unavailable" }
        val rounds = arguments.getString("qwenStreamingPlaybackRounds")?.toInt() ?: 2
        require(rounds in 1..5)
        val candidateFirst = arguments.getString("qwenStreamingPlaybackCandidateFirst") == "true"
        val modes = if (candidateFirst) listOf(true, false) else listOf(false, true)
        val results = withScreenAwake(context) {
            modes.associateWith { candidate -> runMode(context, output, rounds, candidate) }
        }
        val baseline = results.getValue(false)
        val candidate = results.getValue(true)
        for ((reference, streamed) in baseline.zip(candidate)) {
            assertEquals(reference.fixture, streamed.fixture)
            assertEquals("PCM sample count for ${streamed.fixture.label}", reference.samples.size, streamed.samples.size)
            val deviation = reference.samples.indices.maxOf { abs(reference.samples[it] - streamed.samples[it]) }
            assertTrue("PCM deviation $deviation for ${streamed.fixture.label}", deviation <= 1e-5f)
        }
        assertTrue("The candidate must deliver the 55-frame utterance as sequential PCM", candidate
            .filter { it.fixture == LONG }.all { it.chunkCount > 1 })
        if (mode == "compare") {
            assertTrue("Every candidate turn must drain without underruns: ${candidate.map { it.underruns }}",
                candidate.all { it.underruns == 0 })
            val baselineLongStart = baseline.filter { it.fixture == LONG }.map { it.startMs }.average()
            val candidateLongStart = candidate.filter { it.fixture == LONG }.map { it.startMs }.average()
            assertTrue("Long AudioTrack start should improve ($candidateLongStart ms vs $baselineLongStart ms)",
                candidateLongStart < baselineLongStart)
        }
    }

    private suspend fun runMode(context: Context, output: AudioDeviceInfo, rounds: Int, candidate: Boolean): List<Result> {
        val model = withContext(Dispatchers.IO) {
            qwenAuditionModels(context, allowStatefulWaveform = candidate).single { it.id == QWEN_LAMI_GPU_VOICE_MODEL_ID }
        }
        assertNull(model.unavailableReason, model.unavailableReason)
        val ready = CompletableDeferred<Boolean>()
        val fallbackUsed = AtomicBoolean(false)
        val pending = AtomicReference<Attempt>()
        val engine = LamiChatModelVoiceEngine(
            context = context,
            modelId = model.id,
            fallback = {
                fallbackUsed.set(true)
                SilentVoice
            },
            resolveModel = { model },
            keepResident = true,
            playPcm = { chunks, started ->
                observePlayback(checkNotNull(pending.get()), chunks, started, output)
            },
            onLocalVoiceAvailable = { ready.complete(it) },
        )
        try {
            return withContext(Dispatchers.Main.immediate) {
                val warmStarted = SystemClock.elapsedRealtime()
                engine.prewarm()
                assertTrue("The local Qwen model must warm successfully", withTimeout(90_000) { ready.await() })
                val prewarmMs = SystemClock.elapsedRealtime() - warmStarted
                val results = buildList {
                    repeat(rounds) { index ->
                        for (fixture in FIXTURES) {
                            val result = runAttempt(engine, pending, fixture)
                            add(result)
                            sendReport(candidate, index + 1, "normal", prewarmMs, result)
                            assertDrained(result)
                            assertFalse("Unexpected Android TTS fallback", fallbackUsed.get())
                        }
                    }
                }
                if (candidate) {
                    val interrupted = runAttempt(engine, pending, LONG, stopAfterStart = true)
                    sendReport(true, rounds + 1, "stop", prewarmMs, interrupted)
                    assertNull("A stopped AudioTrack must not drain the entire reply", interrupted.underruns)
                    val stopMs = checkNotNull(interrupted.stopMs)
                    assertTrue("The stopped AudioTrack should release promptly (took $stopMs ms)", stopMs in 0..2_000)
                    val resumed = runAttempt(engine, pending, SHORT)
                    sendReport(true, rounds + 1, "resume", prewarmMs, resumed)
                    assertDrained(resumed)
                    assertFalse("Restart after stopping must use the local Qwen voice", fallbackUsed.get())

                    val generating = Attempt()
                    pending.set(generating)
                    engine.speakQueued(LONG.text)
                    val trackStart = withTimeout(10_000) { generating.started.await() }
                    delay(400)
                    engine.stop()
                    withTimeout(10_000) { generating.finished.await() }
                    assertFalse("Stopping during synthesis must prevent playback", trackStart.isCompleted)
                    val resumedAfterSynthesis = runAttempt(engine, pending, SHORT)
                    sendReport(true, rounds + 1, "resume-after-synthesis-stop", prewarmMs, resumedAfterSynthesis)
                    assertDrained(resumedAfterSynthesis)
                    assertFalse("Restart after cancelling synthesis must use the local Qwen voice", fallbackUsed.get())
                }
                results
            }
        } finally {
            withContext(NonCancellable) { withTimeout(60_000) { engine.shutdownAndAwait() } }
        }
    }

    private suspend fun runAttempt(
        engine: LamiChatModelVoiceEngine,
        pending: AtomicReference<Attempt>,
        fixture: Fixture,
        stopAfterStart: Boolean = false,
    ): Result = withTimeout(120_000) {
        val attempt = Attempt()
        pending.set(attempt)
        val started = SystemClock.elapsedRealtime()
        engine.speakQueued(fixture.text)
        val trackStarted = attempt.started.await().await()
        val stopInvoked = if (stopAfterStart) {
            delay(150)
            SystemClock.elapsedRealtime().also { engine.stop() }
        } else null
        val playback = attempt.finished.await()
        engine.isSpeaking.first { !it }
        val samples = FloatArray(playback.chunks.sumOf { it.size })
        var offset = 0
        for (chunk in playback.chunks) {
            chunk.copyInto(samples, destinationOffset = offset)
            offset += chunk.size
        }
        Result(fixture, trackStarted - started, playback.endMs - started, playback.chunks.size, playback.underruns,
            playback.outputType, stopInvoked?.let { playback.endMs - it }, samples)
    }

    private suspend fun observePlayback(
        attempt: Attempt,
        chunks: ReceiveChannel<FloatArray>,
        audioStarted: CompletableDeferred<Long>,
        output: AudioDeviceInfo,
    ) {
        val pcm = mutableListOf<FloatArray>()
        var track: AudioTrack? = null
        var underruns: Int? = null
        var outputType: Int? = null
        attempt.started.complete(audioStarted)
        try {
            val observed = ObservedPcm(chunks) { chunk ->
                pcm += chunk
                if (outputType == null) outputType = track?.routedDevice?.type
            }
            playVoicePcm(observed, audioStarted, output, onTrackReady = { track = it }, onTrackDrained = {
                underruns = it.underrunCount
                outputType = it.routedDevice?.type ?: outputType
            })
        } finally {
            attempt.finished.complete(Playback(pcm, underruns, outputType, SystemClock.elapsedRealtime()))
        }
    }

    private fun assertDrained(result: Result) {
        assertTrue("No AudioTrack drain was observed for ${result.fixture.label}", result.underruns != null)
        assertEquals("The track must route to the phone speaker", AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, result.outputType)
        assertTrue("No PCM was delivered for ${result.fixture.label}", result.samples.isNotEmpty())
        result.fixture.expectedSamples?.let { assertEquals("PCM sample count for ${result.fixture.label}", it, result.samples.size) }
    }

    private fun sendReport(candidate: Boolean, round: Int, operation: String, prewarmMs: Long, result: Result) {
        val report = JSONObject()
            .put("mode", if (candidate) "candidate" else "baseline")
            .put("round", round).put("operation", operation).put("fixture", result.fixture.label)
            .put("prewarm_ms", prewarmMs).put("audio_track_start_ms", result.startMs).put("playback_end_ms", result.endMs)
            .put("chunks", result.chunkCount).put("samples", result.samples.size)
            .put("underruns", result.underruns ?: JSONObject.NULL).put("output_type", result.outputType ?: JSONObject.NULL)
            .put("stop_ms", result.stopMs ?: JSONObject.NULL)
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
            putString("qwen_streaming_playback", report.toString())
        })
    }

    @Suppress("DEPRECATION")
    private suspend fun <T> withScreenAwake(context: Context, block: suspend () -> T): T {
        val power = context.getSystemService(PowerManager::class.java)
        val lock = power.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "LAMI:QwenStreamingPlayback")
        lock.acquire(25 * 60_000L)
        return try {
            block()
        } finally {
            if (lock.isHeld) lock.release()
        }
    }

    private class ObservedPcm(
        private val source: ReceiveChannel<FloatArray>,
        private val observe: (FloatArray) -> Unit,
    ) : ReceiveChannel<FloatArray> by source {
        override suspend fun receiveCatching(): ChannelResult<FloatArray> = source.receiveCatching().also { result ->
            result.getOrNull()?.let(observe)
        }

        override fun iterator(): ChannelIterator<FloatArray> = object : ChannelIterator<FloatArray> {
            private val iterator = source.iterator()
            override suspend fun hasNext(): Boolean = iterator.hasNext()
            override fun next(): FloatArray = iterator.next().also(observe)
        }
    }

    private class Attempt {
        val started = CompletableDeferred<CompletableDeferred<Long>>()
        val finished = CompletableDeferred<Playback>()
    }

    private data class Playback(
        val chunks: List<FloatArray>,
        val underruns: Int?,
        val outputType: Int?,
        val endMs: Long,
    )

    private data class Result(
        val fixture: Fixture,
        val startMs: Long,
        val endMs: Long,
        val chunkCount: Int,
        val underruns: Int?,
        val outputType: Int?,
        val stopMs: Long?,
        val samples: FloatArray,
    )

    private data class Fixture(val label: String, val text: String, val expectedSamples: Int? = null)

    private object SilentVoice : LamiVoiceEngine {
        override val isSpeaking = MutableStateFlow(false)
        override fun setOnPlaybackStateChanged(listener: (Boolean) -> Unit) = Unit
        override fun speak(text: String) = Unit
        override fun speakQueued(text: String) = Unit
        override fun stop() = Unit
        override fun shutdown() = Unit
    }

    private companion object {
        val SHORT = Fixture("short", "こんにちは。", 28_800)
        val LONG = Fixture("long", "雨が降りそうなので、折りたたみ傘を持って出かけましょう。", 105_600)
        val MULTI_SPAN = Fixture("multiple-spans", SHORT.text + LONG.text)
        val FIXTURES = listOf(SHORT, LONG, MULTI_SPAN)
    }
}
