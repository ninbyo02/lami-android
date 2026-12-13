package io.github.ninbyo02.lami.tts

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioTrack
import android.os.BatteryManager
import android.os.Bundle
import android.os.Debug
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.geniex.ComputeTarget
import io.github.ninbyo02.lami.geniex.GenieXClient
import io.github.ninbyo02.lami.geniex.GenieXModel
import io.github.ninbyo02.lami.geniex.GenieXRoute
import io.github.ninbyo02.lami.geniex.GenieXTurn
import io.github.ninbyo02.lami.geniex.GgufModelPolicy
import io.github.ninbyo02.lami.geniex.readGenieXDeviceCapabilities
import io.github.ninbyo02.lami.ui.screens.home.LiveConversationSpeechChunks
import io.github.ninbyo02.lami.ui.screens.home.sanitizeAssistantTextForTts
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.produce
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in hardware experiment. Real resident GenieX, Light5, PCM playback and conversation history.
 * Input is a supplied transcript: microphone recognition and the rest of ChatScreen are excluded. */
class LamiLight5ResidentConversationInstrumentedTest {
    @Test
    fun residentConversationAndInterruption() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e light5Resident true", args.getString("light5Resident") == "true")
        val mode = args.getString("light5ResidentMode") ?: "gpu"
        require(mode in setOf("current-cpu", "fp32-cpu", "gpu", "npu"))
        val llm = when (args.getString("light5ResidentLlm") ?: "npu") {
            "npu" -> ComputeTarget.NPU
            "gpu" -> ComputeTarget.GPU
            else -> error("Unsupported LLM in resident conversation test")
        }
        check(Log.isLoggable("LamiLiveTiming", Log.DEBUG)) { "Enable LamiLiveTiming DEBUG for hardware evidence" }
        val context = instrumentation.targetContext
        val power = context.getSystemService(PowerManager::class.java)
        val visible = QwenBenchmarkForeground.launch(context)
        @Suppress("DEPRECATION")
        val awake = power.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "LAMI:Light5Resident").apply { acquire(15 * 60_000L) }
        val folder = context.filesDir.resolve("diagnostics/light5-resident/$mode-${SystemClock.elapsedRealtime()}")
        check(folder.mkdirs())
        val rows = JSONArray()
        val opening = SystemClock.elapsedRealtime()
        var session: LamiResidentPcmSession? = null
        var engine: LamiChatModelVoiceEngine? = null
        var held: java.io.Closeable? = null
        try {
            val filename = args.getString("light5ResidentGguf") ?: BOLT
            require(filename == File(filename).name && filename.endsWith(".gguf"))
            val root = context.filesDir.resolve("local_models/geniex").canonicalFile
            val file = root.resolve(filename).canonicalFile
            val capabilities = readGenieXDeviceCapabilities(context)
            check(file.parentFile == root && file.isFile && if (llm == ComputeTarget.GPU) capabilities.gpu else capabilities.npu)
            val usable = withContext(Dispatchers.IO) { GgufModelPolicy.requireUsableModel(file, llm) }
            val route = GenieXRoute(GenieXModel(filename, file.path, usable), llm)
            val client = GenieXClient(context)
            held = withContext(Dispatchers.Main.immediate) { client.bindResidentText(route) }
            val model = withContext(Dispatchers.IO) {
                val modelId = when (mode) {
                    "current-cpu" -> LamiSupertonicNpuBundle.CPU_MODEL_ID
                    "npu" -> LamiSupertonicNpuBundle.MODEL_ID
                    else -> LamiSupertonicGpuBundle.MODEL_ID
                }
                supertonicAuditionModels(context, normalChatPlayback = true, numThreads = 6,
                    preparedPhraseCacheEnabled = true, profileStages = true, gpuAccelerationEnabled = mode == "gpu")
                    .single { it.id == modelId }
            }
            assertNull(model.unavailableReason, model.unavailableReason)
            val active = model.open().also { session = it }
            withTimeout(90_000) {
                do { active.prewarm(); if (active.hasPendingPrewarm) delay(100) } while (active.hasPendingPrewarm)
            }
            if (mode == "gpu") assertEquals(1, (active as LamiGpuExperimentSession).gpuPreparationState)
            // Warm a cache miss too. The ordinary CPU's stock greeting cache remains enabled.
            active.stream("こんばんは。今日もお疲れさまです。") { }
            val llmWarmup = client.generateReplyTraced(route, listOf(GenieXTurn("user", "「準備完了。」とだけ答えてください。")), {}, {})
            check(llmWarmup.compute == llm) { "The actual warmup backend was ${llmWarmup.compute}" }
            val ready = CompletableDeferred<Boolean>()
            var current: Capture? = null
            var fallback = false
            val shared = model.copy(open = { object : LamiResidentPcmSession by active { override suspend fun close() = Unit } })
            val voice = withContext(Dispatchers.Main.immediate) {
                LamiChatModelVoiceEngine(context, model.id, fallback = { fallback = true; SilentVoice },
                    resolveModel = { shared }, keepResident = true, readAheadCompleteReply = true,
                    captureFactory = { _, _ -> null }, onLocalVoiceAvailable = { ready.complete(it) },
                    playPcm = { chunks, started ->
                        val capture = checkNotNull(current)
                        play(context, chunks, started, capture)
                    }).also { engine = it; it.prewarm() }
            }
            withTimeout(10_000) { check(ready.await()) }
            val meta = JSONObject().put("mode", mode).put("model_id", model.id)
                .put("llm_compute", llm.name)
                .put("setup_ms", SystemClock.elapsedRealtime() - opening)
                .put("llm_resident", true).put("tts_resident", true).put("cpu_phrase_cache_enabled", mode == "current-cpu")
                .put("precision", when (mode) {
                    "current-cpu" -> "original_int8"
                    "npu" -> "qnn_htp_and_cpu"
                    else -> "fp32"
                })
                .put("microphone_asr_included", false).put("presentation_tracking", true)
                .put("quality_capture_disabled_for_test", true).put("foreground", visible.requireVisible())
            File(folder, "metadata.json").writeText(meta.toString(2))
            status("light5_resident_ready", meta.put("folder", folder.absolutePath))
            val history = mutableListOf(GenieXTurn("system", "日本語で簡潔に会話してください。指定した文数を守り、見出しや箇条書きは付けず、各文は「。」で終えてください。"))
            val selected = (args.getString("light5ResidentTurns") ?: "10").toInt().also { require(it in 1..10) }
            val interruptions = args.getString("light5ResidentInterruptions") != "false"
            var serial = 0
            for ((index, question) in QUESTIONS.take(selected).withIndex()) {
                visible.requireVisible()
                val capture = Capture(++serial, mode, question, null)
                current = capture
                val row = runTurn(context, client, route, voice, history, capture, folder)
                check(!fallback) { "Unexpected Android TTS fallback" }
                rows.put(row); File(folder, "report.json").writeText(rows.toString(2)); status("light5_resident_turn", row)
                delay(1_200) // Give external PSS sampling a quiet interval between turns.
                if (interruptions && index in setOf(2, 6)) {
                    val stop = if (index == 2) "during_decode" else "after_decode"
                    val length = if (stop == "during_decode") "二十文" else "六文"
                    val probe = Capture(++serial, mode, "朝の散歩が楽しい理由を、景色や体の感覚を含めて日本語の短い文で${length}説明してください。", stop)
                    current = probe
                    val interrupted = runTurn(context, client, route, voice, history, probe, folder)
                    rows.put(interrupted); File(folder, "report.json").writeText(rows.toString(2)); status("light5_resident_turn", interrupted)
                    delay(1_200)
                }
            }
            assertFalse(fallback)
            if (mode == "gpu") assertEquals("GPU must remain resident", 1, (active as LamiGpuExperimentSession).gpuPreparationState)
            status("light5_resident_complete", JSONObject().put("mode", mode).put("turns", rows.length()).put("folder", folder.absolutePath))
        } finally {
            withContext(NonCancellable) {
                try { withContext(Dispatchers.Main.immediate) { engine?.shutdownAndAwait() } }
                finally {
                    try { session?.close() } finally { withContext(Dispatchers.Main.immediate) { held?.close() } }
                }
            }
            if (awake.isHeld) awake.release()
            visible.close()
        }
    }

    private class Capture(val serial: Int, val mode: String, val question: String, val interruption: String?) {
        val began = SystemClock.elapsedRealtime()
        val firstPcm = CompletableDeferred<Long>()
        val presented = CompletableDeferred<Long>()
        val released = CompletableDeferred<Long>()
        val pcm = CopyOnWriteArrayList<FloatArray>()
        val arrivals = CopyOnWriteArrayList<Pair<Long, Int>>()
        val events = CopyOnWriteArrayList<String>()
        var track: AudioTrack? = null
        var playedAt = -1L
        var drainedAt = -1L
        var underruns = -1
        var underrunsBeforeDrain = -1
        var stopAt = -1L
        var stopDoneAt = -1L
        var llmActiveAtStop = false
        var playedFramesAtStop = -1L
        val request = AtomicLong()
        val trace = LiveConversationTtsTrace(began, logEvent = { line ->
            events += line; Log.i("LamiLiveTiming", line)
            val now = SystemClock.elapsedRealtime()
            if ("stage=audio_presented " in line) presented.complete(now)
            if ("stage=audio_track_released " in line) released.complete(now)
        })
    }

    private suspend fun runTurn(context: Context, client: GenieXClient, route: GenieXRoute,
                                voice: LamiChatModelVoiceEngine, history: MutableList<GenieXTurn>,
                                capture: Capture, folder: File): JSONObject = withContext(Dispatchers.Main.immediate) {
        withTimeout(120_000) {
            val begin = capture.began
            capture.trace.questionAccepted(begin)
            val pieces = Channel<String>(Channel.UNLIMITED)
            val splitter = LiveConversationSpeechChunks(2, allowOpeningClause = true)
            val partial = StringBuilder()
            val queued = mutableListOf<String>()
            var firstEnqueue = -1L
            var firstToken = -1L
            var terminal = -1L
            var outputTokens: Long? = null
            val enqueue: (String) -> Unit = { text ->
                if (firstEnqueue < 0) { firstEnqueue = SystemClock.elapsedRealtime(); capture.trace.mark("first_sentence_queued") }
                queued += text; check(pieces.trySend(text).isSuccess)
                if (queued.size == 1) voice.speakStream(pieces, capture.trace, replyMessageId = capture.serial)
            }
            val conversation = history + GenieXTurn("user", capture.question)
            val generation = async {
                val reply = client.generateReplyTraced(route, conversation, { capture.request.set(it); capture.trace.mark("geniex_request", requestId = it) }) { token ->
                    if (firstToken < 0) { firstToken = SystemClock.elapsedRealtime(); capture.trace.mark("inference_first_token") }
                    splitter.onPartial(partial.append(token).toString(), enqueue)
                }
                check(reply.compute == route.compute) { "Expected ${route.compute} but generated with ${reply.compute}" }
                outputTokens = reply.completion?.outputTokens
                terminal = SystemClock.elapsedRealtime(); capture.trace.mark("inference_finished")
                splitter.finish(reply.text, enqueue); pieces.close(); reply.text
            }
            if (capture.interruption != null) {
                if (capture.interruption == "after_decode") generation.await()
                withTimeout(45_000) { capture.presented.await() }
                delay(150)
                capture.llmActiveAtStop = generation.isActive
                if (capture.interruption == "during_decode") assertTrue("The decode interruption must stop an active LLM", generation.isActive)
                assertTrue("The audio interruption must stop actual playback", voice.isSpeaking.value && !capture.released.isCompleted)
                capture.playedFramesAtStop = capture.track?.playbackHeadPosition?.toUInt()?.toLong() ?: -1
                capture.stopAt = SystemClock.elapsedRealtime(); capture.trace.cancel()
                voice.stop(); generation.cancelAndJoin(); pieces.cancel()
                withTimeout(10_000) { capture.released.await(); voice.isSpeaking.first { !it } }
                capture.stopDoneAt = SystemClock.elapsedRealtime()
                // AudioTrack release and completion of an in-flight CPU inference are different events.
                assertTrue("Interruption must release the output within 2 seconds", capture.released.await() - capture.stopAt < 2_000)
            }
            val answer = if (capture.interruption == null) generation.await() else partial.toString()
            if (capture.interruption == null) {
                withTimeout(90_000) { voice.isSpeaking.first { !it }; capture.released.await() }
                assertTrue("The complete reply must be queued", sanitizeAssistantTextForTts(answer).filterNot(Char::isWhitespace) == queued.joinToString("").filterNot(Char::isWhitespace))
                assertTrue("Real playback must drain", capture.drainedAt >= 0)
                if (capture.mode in setOf("fp32-cpu", "gpu")) {
                    assertEquals("GPU and FP32 CPU backup must not run out of PCM between phrases", 0, capture.underrunsBeforeDrain)
                }
            }
            assertTrue("Native PCM must arrive", capture.firstPcm.isCompleted && capture.pcm.isNotEmpty())
            assertTrue("The playback head must reach audible speech", capture.presented.isCompleted)
            history += GenieXTurn("user", capture.question)
            history += GenieXTurn("assistant", answer)
            val row = JSONObject().put("mode", capture.mode).put("serial", capture.serial).put("question", capture.question)
                .put("llm_compute", route.compute.name).put("llm_output_tokens", outputTokens ?: JSONObject.NULL)
                .put("answer", answer).put("queued_speech", JSONArray(queued)).put("interruption", capture.interruption ?: JSONObject.NULL)
                .put("request_id", capture.request.get()).put("began_elapsed_ms", begin)
                .put("first_token_ms", firstToken - begin).put("first_enqueue_ms", firstEnqueue - begin)
                .put("first_pcm_ms", capture.firstPcm.await() - begin).put("audio_presented_ms", capture.presented.await() - begin)
                .put("enqueue_to_pcm_ms", capture.firstPcm.await() - firstEnqueue)
                .put("llm_terminal_ms", if (terminal < 0) JSONObject.NULL else terminal - begin)
                .put("track_started_ms", capture.playedAt - begin).put("track_drained_ms", if (capture.drainedAt < 0) JSONObject.NULL else capture.drainedAt - begin)
                .put("playback_released_ms", capture.released.await() - begin)
                .put("pcm_samples", capture.pcm.sumOf { it.size }).put("pcm_chunks", capture.pcm.size)
                .put("underruns", capture.underruns).put("underruns_before_source_eos", capture.underrunsBeforeDrain)
                .put("cancel_ms", if (capture.stopAt < 0) JSONObject.NULL else capture.stopDoneAt - capture.stopAt)
                .put("audio_stop_ms", if (capture.stopAt < 0) JSONObject.NULL else capture.released.await() - capture.stopAt)
                .put("llm_active_at_stop", capture.llmActiveAtStop).put("played_frames_at_stop", capture.playedFramesAtStop)
                .put("app_pss_kib", Debug.MemoryInfo().also(Debug::getMemoryInfo).totalPss)
                .put("thermal_status", context.getSystemService(PowerManager::class.java).currentThermalStatus)
                .put("battery_temperature_c", (context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                    ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1) / 10.0)
                .put("trace", JSONArray(capture.events)).put("pcm_arrivals", JSONArray().apply {
                    capture.arrivals.forEach { (at, size) -> put(JSONArray().put(at - begin).put(size)) }
                })
            withContext(Dispatchers.IO) {
                File(folder, "turn-${capture.serial}.json").writeText(row.toString(2))
                DataOutputStream(File(folder, "turn-${capture.serial}.f32le").outputStream().buffered()).use { output ->
                    for (chunk in capture.pcm) for (value in chunk) output.writeInt(Integer.reverseBytes(value.toRawBits()))
                }
            }
            row
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun play(context: Context, source: kotlinx.coroutines.channels.ReceiveChannel<FloatArray>,
                             started: CompletableDeferred<Long>, capture: Capture) = coroutineScope {
        val metered = produce<FloatArray>(capacity = Channel.RENDEZVOUS) {
            for (chunk in source) {
                require(chunk.isNotEmpty() && chunk.all { it.isFinite() && it in -1f..1f })
                val now = SystemClock.elapsedRealtime()
                capture.firstPcm.complete(now); capture.pcm += chunk.copyOf(); capture.arrivals += now to chunk.size
                send(chunk)
            }
            capture.underrunsBeforeDrain = capture.track?.underrunCount ?: -1
        }
        started.invokeOnCompletion { failure -> if (failure == null) capture.playedAt = SystemClock.elapsedRealtime() }
        playVoicePcm(metered, started, output = null, onTrackReady = { track ->
            capture.track = track; check(track.setVolume(0f) == AudioTrack.SUCCESS)
        }, onTrackDrained = { track ->
            capture.drainedAt = SystemClock.elapsedRealtime(); capture.underruns = track.underrunCount
        }, prepareTrackBeforePcm = true)
    }

    private fun status(key: String, value: JSONObject) = InstrumentationRegistry.getInstrumentation()
        .sendStatus(0, Bundle().apply { putString(key, value.toString()) })

    private object SilentVoice : LamiVoiceEngine {
        override val isSpeaking = kotlinx.coroutines.flow.MutableStateFlow(false)
        override fun setOnPlaybackStateChanged(listener: (Boolean) -> Unit) = Unit
        override fun speak(text: String) = Unit
        override fun speakQueued(text: String) = Unit
        override fun stop() = Unit
        override fun shutdown() = Unit
    }

    companion object {
        private const val BOLT = "576045a32183bd9945ecf4b7b007592da8eaa9f277beb7de566101571b1b6628.gguf"
        private val QUESTIONS = listOf(
            "最初に「こんにちは。」と返して、帰宅後にくつろぐ方法を短い一文で教えてください。",
            "もう一つ、座ったままでできる方法を短い二文で教えてください。",
            "その方法を、肩の力を抜く手順が分かるように三文で説明してください。",
            "話を切り替えます。温かい飲み物で一息つく楽しみを短い二文で教えてください。",
            "では、寝る前に読書するときの工夫を短い二文でお願いします。",
            "明日の朝を気持ちよく始める方法を、三文で教えてください。",
            "そのうち一つを、準備する物も含めて少し詳しく三文で説明してください。",
            "続きは後にして、明日の楽しみを一つ作るコツを一文で教えてください。",
            "最初に「はい。」と返して、深呼吸のコツを短い一文で教えてください。",
            "今日話したことを踏まえて、最後に短い労いの言葉を二文でお願いします。",
        )
    }
}
