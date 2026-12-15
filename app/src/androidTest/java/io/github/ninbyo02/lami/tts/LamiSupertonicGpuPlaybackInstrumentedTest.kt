package io.github.ninbyo02.lami.tts

import android.media.AudioTrack
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.ui.screens.home.LiveConversationSpeechChunks
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.produce
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Deterministic phrase-boundary probes complement the real resident LLM conversation. */
class LamiSupertonicGpuPlaybackInstrumentedTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun liveConversationUsesGpuStartupBuffer() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Pass -e light5GpuLive true", InstrumentationRegistry.getArguments().getString("light5GpuLive") == "true")
        val compareContinuation = InstrumentationRegistry.getArguments().getString("light5GpuContinuation") == "true"
        check(Log.isLoggable("LamiLiveTiming", Log.DEBUG))
        val context = instrumentation.targetContext
        val visible = QwenBenchmarkForeground.launch(context)
        @Suppress("DEPRECATION")
        val awake = context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "LAMI:Light5GpuLive").apply { acquire(3 * 60_000L) }
        val folder = File(context.filesDir, "diagnostics/light5-gpu-live/${SystemClock.elapsedRealtime()}").apply { check(mkdirs()) }
        var live: LiveConversationModelTts? = null
        var minimumMs = -1
        lateinit var capture: Capture
        try {
            val opening = SystemClock.elapsedRealtime()
            val voice = withContext(Dispatchers.Main.immediate) {
                LiveConversationModelTts(context, LamiSupertonicGpuBundle.MODEL_ID, true, { null },
                    earlyPlaybackEnabled = true, captureFactory = { _, _ -> null },
                    playPcm = { source, started, _ ->
                        minimumMs = currentCoroutineContext()[LamiPcmStartupBuffer]?.minimumMs ?: 0
                        coroutineScope {
                            val metered = produce<FloatArray>(capacity = Channel.RENDEZVOUS) {
                                for (chunk in source) {
                                    val now = SystemClock.elapsedRealtime()
                                    capture.firstPcm.complete(now); capture.parts += chunk.copyOf(); capture.arrivals += now to chunk.size
                                    send(chunk)
                                }
                                capture.beforeEos = capture.track?.underrunCount ?: -1
                            }
                            started.invokeOnCompletion { if (it == null) capture.started.complete(SystemClock.elapsedRealtime()) }
                            playVoicePcm(metered, started, null,
                                onTrackReady = { capture.track = it; check(it.setVolume(0f) == AudioTrack.SUCCESS) },
                                onTrackDrained = { capture.drained = SystemClock.elapsedRealtime(); capture.underruns = it.underrunCount },
                                prepareTrackBeforePcm = true, communicationUsage = true)
                        }
                    }).also { live = it; it.prewarm() }
            }
            withTimeout(60_000) { voice.offlineVoiceAvailable.first { it == true } }
            val metadata = JSONObject().put("mode", "gpu").put("scenario", "live_conversation_resolver")
                .put("setup_ms", SystemClock.elapsedRealtime() - opening).put("model_id", LamiSupertonicGpuBundle.MODEL_ID)
                .put("npu_llm_included", false).put("microphone_asr_included", false).put("muted", true)
                .put("foreground", visible.requireVisible())
            File(folder, "metadata.json").writeText(metadata.toString(2))
            status("light5_resident_ready", metadata.put("folder", folder.absolutePath))
            val rows = JSONArray()
            val cases = listOf("live_cold_start", "live_warm_gpu") + if (compareContinuation) {
                listOf("two_early_sentences", "continuous_sentences", "continuous_sentences", "two_early_sentences")
            } else emptyList()
            for ((index, case) in cases.withIndex()) {
                val serial = index + 1
                capture = Capture(serial)
                val compare = serial > 2
                val speech = LiveConversationSpeechChunks(maxEarlySentences = 2,
                    allowOpeningClause = compare, streamConfirmedSentences = case == "continuous_sentences")
                var queuedBeforeFinal = 0
                withContext(Dispatchers.Main.immediate) {
                    coroutineScope {
                        val phrases = Channel<String>(Channel.UNLIMITED)
                        val feeder = launch {
                            if (compare) {
                                val reply = StringBuilder()
                                val offer: (String) -> Unit = { phrases.trySend(it).getOrThrow() }
                                for (sentence in listOf("まず、お茶をいれましょう。", "窓の外を眺めて深呼吸しましょう。",
                                    "温かいうちにゆっくりいただきます。", "最後に軽く肩を伸ばしてください。")) {
                                    if (reply.isNotEmpty()) delay(700)
                                    speech.onPartial(reply.append(sentence).toString(), offer)
                                }
                                queuedBeforeFinal = speech.deliveredParts.size
                                delay(5_000)
                                speech.finish(reply.toString(), offer)
                                assertEquals(reply.toString(), speech.deliveredParts.joinToString(""))
                            } else {
                                phrases.send("はい。")
                                delay(1_200)
                                phrases.send("窓の外を眺めてゆっくり深呼吸しましょう。")
                            }
                            phrases.close()
                        }
                        voice.speakStream(phrases, capture.trace, sentenceProgress = speech.sentenceProgress.takeIf { compare })
                        withTimeout(60_000) { capture.released.await(); voice.isSpeaking.first { !it } }
                        feeder.join()
                    }
                }
                if (serial >= 2) assertTrue("The warm live reply must request the GPU",
                    capture.events.any { "stage=supertonic_gpu_phrase " in it })
                if (serial >= 2) assertEquals("Prepared GPU uses its fast startup reserve", 1_000, minimumMs)
                else assertTrue("The cold-start CPU backup may need the larger reserve", minimumMs in setOf(1_000, 2_400))
                if (!compare) assertEquals("Live conversation must not run out of PCM", 0, capture.beforeEos)
                else assertEquals(if (case == "continuous_sentences") 4 else 2, queuedBeforeFinal)
                assertTrue(capture.drained >= capture.began)
                val row = JSONObject().put("mode", "gpu").put("serial", serial).put("case", case)
                    .put("queued_before_final", if (compare) queuedBeforeFinal else JSONObject.NULL)
                    .put("pcm_arrivals", JSONArray().apply { capture.arrivals.forEach { (at, n) -> put(JSONArray().put(at - capture.began).put(n)) } })
                    .put("requested_gpu", capture.events.any { "stage=supertonic_gpu_phrase " in it })
                    .put("startup_buffer_ms", minimumMs).put("interruption", JSONObject.NULL)
                    .put("enqueue_to_pcm_ms", capture.firstPcm.await() - capture.began)
                    .put("audio_presented_ms", capture.presentedAt - capture.began)
                    .put("track_started_ms", capture.started.await() - capture.began)
                    .put("cancel_ms", JSONObject.NULL).put("audio_stop_ms", JSONObject.NULL)
                    .put("thermal_status", context.getSystemService(PowerManager::class.java).currentThermalStatus)
                    .put("underruns_before_source_eos", capture.beforeEos).put("underruns", capture.underruns)
                    .put("pcm_samples", capture.parts.sumOf { it.size }).put("trace", JSONArray(capture.events))
                File(folder, "turn-${capture.serial}.json").writeText(row.toString(2))
                withContext(Dispatchers.IO) {
                    DataOutputStream(File(folder, "turn-${capture.serial}.f32le").outputStream().buffered()).use { out ->
                        capture.parts.forEach { part -> part.forEach { out.writeInt(Integer.reverseBytes(it.toRawBits())) } }
                    }
                }
                rows.put(row); File(folder, "report.json").writeText(rows.toString(2)); status("light5_resident_turn", row)
            }
            status("light5_resident_complete", JSONObject().put("folder", folder.absolutePath).put("cases", cases.size))
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) { live?.shutdown() }
            if (awake.isHeld) awake.release()
            visible.close()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun shortOpeningsAndFallbackKeepPlaybackFed() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Pass -e light5GpuPlayback true", InstrumentationRegistry.getArguments().getString("light5GpuPlayback") == "true")
        check(Log.isLoggable("LamiLiveTiming", Log.DEBUG))
        val context = instrumentation.targetContext
        val visible = QwenBenchmarkForeground.launch(context)
        @Suppress("DEPRECATION")
        val awake = context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "LAMI:Light5GpuPlayback").apply { acquire(5 * 60_000L) }
        val folder = File(context.filesDir, "diagnostics/light5-gpu-playback/${SystemClock.elapsedRealtime()}").apply { check(mkdirs()) }
        val rows = JSONArray()
        val opening = SystemClock.elapsedRealtime()
        var session: LamiResidentPcmSession? = null
        var engine: LamiChatModelVoiceEngine? = null
        try {
            val model = withContext(Dispatchers.IO) {
                supertonicAuditionModels(context, normalChatPlayback = true, numThreads = 6, profileStages = true)
                    .single { it.id == LamiSupertonicGpuBundle.MODEL_ID }
            }
            assertNull(model.unavailableReason, model.unavailableReason)
            val active = model.open().also { session = it }
            withTimeout(90_000) {
                do { active.prewarm(); if (active.hasPendingPrewarm) delay(100) } while (active.hasPendingPrewarm)
            }
            val gpu = active as LamiGpuExperimentSession
            assertEquals(1, gpu.gpuPreparationState)
            assertEquals(1_000, active.streamingStartupBufferMs)
            var current: Capture? = null
            val ready = CompletableDeferred<Boolean>()
            val shared = model.copy(open = { object : LamiResidentPcmSession by active { override suspend fun close() = Unit } })
            val voice = withContext(Dispatchers.Main.immediate) {
                LamiChatModelVoiceEngine(context, model.id, fallback = { error("Unexpected Android TTS fallback") },
                    resolveModel = { shared }, keepResident = true, readAheadCompleteReply = true,
                    captureFactory = { _, _ -> null }, onLocalVoiceAvailable = { ready.complete(it) },
                    playPcm = { source, started ->
                        val capture = checkNotNull(current)
                        capture.startupBufferMs = currentCoroutineContext()[LamiPcmStartupBuffer]?.minimumMs ?: 0
                        coroutineScope {
                            val metered = produce<FloatArray>(capacity = Channel.RENDEZVOUS) {
                                for (chunk in source) {
                                    assertTrue(chunk.isNotEmpty() && chunk.all { it.isFinite() && it in -1f..1f })
                                    val at = SystemClock.elapsedRealtime()
                                    capture.firstPcm.complete(at)
                                    capture.parts += chunk.copyOf(); capture.arrivals += at to chunk.size
                                    send(chunk)
                                }
                                capture.beforeEos = capture.track?.underrunCount ?: -1
                            }
                            started.invokeOnCompletion { if (it == null) capture.started.complete(SystemClock.elapsedRealtime()) }
                            playVoicePcm(metered, started, null,
                                onTrackReady = { capture.track = it; check(it.setVolume(0f) == AudioTrack.SUCCESS) },
                                onTrackDrained = { capture.drained = SystemClock.elapsedRealtime(); capture.underruns = it.underrunCount },
                                prepareTrackBeforePcm = true)
                        }
                    }).also { engine = it; it.prewarm() }
            }
            assertTrue(withTimeout(10_000) { ready.await() })
            val metadata = JSONObject().put("mode", "gpu").put("scenario", "phrase_boundaries")
                .put("setup_ms", SystemClock.elapsedRealtime() - opening)
                .put("model_id", model.id).put("microphone_asr_included", false).put("npu_llm_included", false)
                .put("startup_buffer_ms", active.streamingStartupBufferMs).put("muted", true)
                .put("foreground", visible.requireVisible())
            File(folder, "metadata.json").writeText(metadata.toString(2))
            status("light5_resident_ready", metadata.put("folder", folder.absolutePath))
            val cases = listOf(
                Probe("short_ack_delayed_text", listOf("はい。", "鼻から吸って口からゆっくり吐き出すのがコツです。"), 1_200),
                Probe("greeting_delayed_text", listOf("こんにちは。", "温かい飲み物を飲みながらゆっくり過ごしましょう。"), 1_200),
                Probe("standalone_short_eos", listOf("はい。")),
                Probe("without_presentation_tracking", listOf("はい。", "窓の外を眺めながら肩の力を抜いてください。"), 1_200, tracked = false),
                Probe("cancel_during_startup", listOf("はい。", "この文は中断後に再生されません。"), 5_000, cancel = true),
                Probe("memory_pressure_cpu_fallback", listOf("はい。", "温かいお茶を飲んでゆっくり休みましょう。"), fallback = true),
            )
            for ((index, probe) in cases.withIndex()) {
                visible.requireVisible()
                if (probe.fallback) {
                    gpu.releaseGpuMemory(); assertEquals(-2, gpu.gpuPreparationState)
                    assertEquals(2_400, active.streamingStartupBufferMs)
                }
                val capture = Capture(index + 1).also { current = it }
                var cancelAt = -1L
                withContext(Dispatchers.Main.immediate) {
                    coroutineScope {
                        val phrases = Channel<String>(Channel.UNLIMITED)
                        val feeder = launch {
                            for ((i, text) in probe.texts.withIndex()) {
                                if (i > 0) delay(probe.textDelayMs)
                                phrases.send(text)
                            }
                            phrases.close()
                        }
                        voice.speakStream(phrases, capture.trace, replyMessageId = capture.serial.takeIf { probe.tracked })
                        if (probe.cancel) {
                            withTimeout(15_000) { capture.firstPcm.await() }
                            delay(30)
                            assertFalse("A tiny opening must still be buffered", capture.started.isCompleted)
                            cancelAt = SystemClock.elapsedRealtime()
                            voice.stop(); feeder.cancelAndJoin()
                        }
                        withTimeout(45_000) { capture.released.await(); voice.isSpeaking.first { !it } }
                        feeder.join()
                    }
                }
                val completedAt = SystemClock.elapsedRealtime()
                if (probe.cancel) {
                    assertFalse(capture.started.isCompleted)
                    assertTrue("Cancellation during startup must release the track", capture.released.await() - cancelAt < 2_000)
                } else {
                    assertTrue(capture.drained >= capture.began)
                    assertEquals("${probe.name}: no midstream underrun", 0, capture.beforeEos)
                    assertTrue(capture.started.isCompleted)
                }
                val firstPcm = capture.firstPcm.await() - capture.began
                val row = JSONObject().put("mode", "gpu").put("serial", capture.serial).put("case", probe.name)
                    .put("texts", JSONArray(probe.texts)).put("text_delay_ms", probe.textDelayMs)
                    .put("presentation_tracking", probe.tracked).put("cpu_fallback", probe.fallback)
                    .put("startup_buffer_ms", capture.startupBufferMs)
                    .put("interruption", if (probe.cancel) "before_play" else JSONObject.NULL)
                    .put("first_pcm_ms", firstPcm).put("enqueue_to_pcm_ms", firstPcm)
                    .put("audio_presented_ms", capture.presentedAt.takeIf { it >= 0 }?.minus(capture.began) ?: JSONObject.NULL)
                    .put("track_started_ms", if (capture.started.isCompleted) capture.started.await() - capture.began else JSONObject.NULL)
                    .put("cancel_ms", if (probe.cancel) completedAt - cancelAt else JSONObject.NULL)
                    .put("audio_stop_ms", if (probe.cancel) capture.released.await() - cancelAt else JSONObject.NULL)
                    .put("thermal_status", context.getSystemService(PowerManager::class.java).currentThermalStatus)
                    .put("underruns_before_source_eos", capture.beforeEos).put("underruns", capture.underruns)
                    .put("pcm_samples", capture.parts.sumOf { it.size }).put("trace", JSONArray(capture.events))
                    .put("pcm_arrivals", JSONArray().apply { capture.arrivals.forEach { (at, n) -> put(JSONArray().put(at - capture.began).put(n)) } })
                withContext(Dispatchers.IO) {
                    File(folder, "turn-${capture.serial}.json").writeText(row.toString(2))
                    DataOutputStream(File(folder, "turn-${capture.serial}.f32le").outputStream().buffered()).use { out ->
                        capture.parts.forEach { part -> part.forEach { out.writeInt(Integer.reverseBytes(it.toRawBits())) } }
                    }
                }
                rows.put(row); File(folder, "report.json").writeText(rows.toString(2)); status("light5_resident_turn", row)
                delay(1_200)
            }
            status("light5_resident_complete", JSONObject().put("folder", folder.absolutePath).put("cases", rows.length()))
        } finally {
            withContext(NonCancellable) {
                try { withContext(Dispatchers.Main.immediate) { engine?.shutdownAndAwait() } }
                finally { session?.close() }
            }
            if (awake.isHeld) awake.release()
            visible.close()
        }
    }

    private data class Probe(val name: String, val texts: List<String>, val textDelayMs: Long = 0,
                             val tracked: Boolean = true, val cancel: Boolean = false, val fallback: Boolean = false)
    private class Capture(val serial: Int) {
        val began = SystemClock.elapsedRealtime()
        val firstPcm = CompletableDeferred<Long>()
        val started = CompletableDeferred<Long>()
        val released = CompletableDeferred<Long>()
        val parts = CopyOnWriteArrayList<FloatArray>()
        val arrivals = CopyOnWriteArrayList<Pair<Long, Int>>()
        val events = CopyOnWriteArrayList<String>()
        var track: AudioTrack? = null
        var startupBufferMs = 0
        var presentedAt = -1L
        var drained = -1L
        var beforeEos = -1
        var underruns = -1
        val trace = LiveConversationTtsTrace(began, logEvent = { line ->
            events += line; Log.i("LamiLiveTiming", line)
            if ("stage=audio_presented " in line) presentedAt = SystemClock.elapsedRealtime()
            if ("stage=audio_track_released " in line) released.complete(SystemClock.elapsedRealtime())
        })
    }
    private fun status(key: String, value: JSONObject) = InstrumentationRegistry.getInstrumentation()
        .sendStatus(0, Bundle().apply { putString(key, value.toString()) })
}
