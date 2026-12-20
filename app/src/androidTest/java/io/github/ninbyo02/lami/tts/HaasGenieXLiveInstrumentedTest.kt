package io.github.ninbyo02.lami.tts

import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.asr.platform.haas.LamiHaasAsr
import io.github.ninbyo02.lami.geniex.ComputeTarget
import io.github.ninbyo02.lami.geniex.GenieXClient
import io.github.ninbyo02.lami.geniex.GenieXModel
import io.github.ninbyo02.lami.geniex.GenieXRoute
import io.github.ninbyo02.lami.geniex.GenieXTurn
import io.github.ninbyo02.lami.geniex.GgufModelPolicy
import io.github.ninbyo02.lami.geniex.readGenieXDeviceCapabilities
import io.github.ninbyo02.lami.ui.screens.home.ChatLivePcmSource
import io.github.ninbyo02.lami.ui.screens.home.ChatLiveSpeechActivityDetector
import io.github.ninbyo02.lami.ui.screens.home.ChatLiveSpeechAudioFeedback
import io.github.ninbyo02.lami.ui.screens.home.ChatLiveSpeechRecognizer
import io.github.ninbyo02.lami.ui.screens.home.ChatLiveSpeechResult
import io.github.ninbyo02.lami.ui.screens.home.HaasLiveSpeechRecognition
import io.github.ninbyo02.lami.ui.screens.home.LiveConversationSpeechChunks
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Collections
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.produce
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Recorded Japanese PCM -> production endpointing -> Haas service -> GenieX -> Light5 speaker. */
class HaasGenieXLiveInstrumentedTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun measuredJapaneseTurns() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e haasGenieXLive true", args.getString("haasGenieXLive") == "true")
        val context = instrumentation.targetContext
        val compute = ComputeTarget.entries.single { it.value == (args.getString("haasCompute") ?: "npu") }
        val filename = requireNotNull(args.getString("haasGguf"))
        require(filename == File(filename).name)
        val file = context.filesDir.resolve("local_models/geniex").resolve(filename).canonicalFile
        val model = GenieXModel(file.name, file.path, GgufModelPolicy.requireUsableModel(file, compute))
        val route = GenieXRoute(model, compute)
        val caps = readGenieXDeviceCapabilities(context)
        check(if (compute == ComputeTarget.NPU) caps.npu else caps.cpu)
        check(LamiHaasAsr.installed(context))
        check(LamiSupertonicGpuBundle.supportedDevice())

        val output = context.filesDir.resolve("haas-supertonic-roundtrip")
        val cases = JSONArray(output.resolve("cases.json").readText())
        require(cases.length() in 1..24)
        val turns = JSONArray()
        val report = JSONObject().put("recognizer", "Haas-ja-v1.0").put("compute", compute.value)
            .put("model", filename).put("turns", turns)
        fun save() = output.resolve("report.json").writeText(report.toString(2))
        fun status(name: String, value: String) = instrumentation.sendStatus(0, Bundle().apply { putString(name, value) })

        val foreground = QwenBenchmarkForeground.launch(context)
        val speaker = context.getSystemService(AudioManager::class.java)
            .getDevices(AudioManager.GET_DEVICES_OUTPUTS).first { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        var acoustic: LamiBenchAcousticReply? = null
        val voice = LamiVoiceEngineFactory.createForChat(context, flowOf(LamiSupertonicGpuBundle.MODEL_ID),
            playPcm = { chunks, started -> coroutineScope {
                val recording = acoustic
                val tapped = produce<FloatArray> {
                    for (samples in chunks) {
                        recording?.appendReference(samples)
                        send(samples)
                    }
                }
                playVoicePcm(tapped, started, speaker, onTrackReady = {}, onTrackDrained = {},
                    beforePlay = { recording?.let { withTimeout(2_000) { it.ready.await() } } })
            } })
        var fixture: FixtureSource? = null
        val haas = HaasLiveSpeechRecognition(context) { checkNotNull(fixture) }
        val client = GenieXClient(context)
        var residency: AutoCloseable? = null
        val memory = Collections.synchronizedList(mutableListOf<JSONObject>())
        @Suppress("DEPRECATION")
        fun mem(): JSONObject {
            val info = Debug.MemoryInfo()
            Debug.getMemoryInfo(info)
            val rss = File("/proc/self/status").useLines { lines ->
                lines.first { it.startsWith("VmRSS:") }.split(Regex("\\s+"))[1].toLong()
            }
            return JSONObject().put("elapsed_ms", SystemClock.elapsedRealtime())
                .put("pss_kib", info.totalPss).put("rss_kib", rss)
                .put("graphics_kib", info.getMemoryStat("summary.graphics")?.toIntOrNull())
        }
        var sampler: kotlinx.coroutines.Job? = null
        try {
            foreground.requireVisible()
            withTimeout(90_000) { haas.prepare() }
            voice.prepareForReply()
            voice.speakForReply(1, "こんにちは。")
            withTimeout(60_000) {
                voice.replyPresentationReadyMessageId.first { it == 1 }
                voice.isSpeaking.first { !it }
            }
            if (route.supportsTextResidency) {
                residency = withContext(Dispatchers.Main.immediate) { client.bindResidentText(route) }
            }
            sampler = launch(Dispatchers.IO) {
                while (isActive) {
                    memory.add(mem())
                    delay(180)
                }
            }
            for (index in 0 until cases.length()) {
                val spec = cases.getJSONObject(index)
                val id = spec.getString("id")
                check(id.matches(Regex("[a-zA-Z0-9_-]+")))
                val source = FixtureSource(output.resolve("$id-fixture.pcm").readBytes())
                fixture = source
                val row = JSONObject().put("id", id).put("warmup", spec.optBoolean("warmup"))
                    .put("turn_begin_ms", SystemClock.elapsedRealtime())
                turns.put(row)
                Log.i(TAG, "turn_begin id=$id")
                var asrBegin = 0L
                val recognized = withTimeout(40_000) {
                    ChatLiveSpeechRecognizer.recognizeWithComparison(context,
                        onListening = {
                            row.put("listening_ms", SystemClock.elapsedRealtime())
                            status("haas_roundtrip_ready", id)
                        },
                        onSpeechStart = {},
                        onSpeechEnd = { asrBegin = SystemClock.elapsedRealtime() },
                        onPartialTranscript = {},
                        audioFeedback = null, comparison = null, localRecognition = haas, mayCompare = { false })
                }
                row.put("asr_begin_ms", asrBegin).put("asr_end_ms", SystemClock.elapsedRealtime())
                source.save(output, id)
                check(recognized is ChatLiveSpeechResult.Recognized) { "$id: $recognized" }
                val text = recognized.text
                row.put("text", text)
                val required = spec.getJSONArray("requires")
                for (word in 0 until required.length()) check(required.getString(word) in text) { "$id: $text" }

                val recorded = LamiBenchAcousticReply()
                acoustic = recorded
                val speakerMic = launch(Dispatchers.IO) { recorded.record() }
                try {
                    val messageId = 100 + index
                    val chunks = LiveConversationSpeechChunks(2, allowOpeningClause = true)
                    var firstPhrase = 0L
                    val enqueue: (String) -> Unit = { phrase ->
                        if (firstPhrase == 0L) firstPhrase = SystemClock.elapsedRealtime()
                        voice.appendReplySpeech(messageId, phrase)
                    }
                    val accumulated = StringBuilder()
                    row.put("llm_request_ms", SystemClock.elapsedRealtime())
                    val reply = withTimeout(90_000) {
                        client.generateLiveReplyTraced(route, listOf(
                            GenieXTurn("system", "日本語で、質問や話題に対して自然な短い一文を返してください。30文字程度で返答してください。"),
                            GenieXTurn("user", text),
                        ), onRequestSubmitted = { row.put("request_id", it) }) { delta ->
                            if (accumulated.isEmpty()) row.put("reply_first_token_ms", SystemClock.elapsedRealtime())
                            accumulated.append(delta)
                            chunks.onPartial(accumulated.toString(), enqueue)
                        }
                    }
                    check(reply.compute == compute && reply.text.isNotBlank()) { "$id: unexpected inference route" }
                    chunks.finish(reply.text, enqueue)
                    voice.finishReplySpeech()
                    check(firstPhrase > 0)
                    row.put("first_phrase_ms", firstPhrase).put("reply", reply.text)
                        .put("llm_done_ms", SystemClock.elapsedRealtime())
                        .put("tokens", reply.completion?.outputTokens)
                        .put("decode_duration_ns", reply.completion?.decodeDurationNs)
                    withTimeout(60_000) {
                        voice.replyPresentationReadyMessageId.first { it == messageId }
                        row.put("presentation_callback_ms", SystemClock.elapsedRealtime())
                        voice.isSpeaking.first { !it }
                    }
                    row.put("playback_done_ms", SystemClock.elapsedRealtime())
                    delay(60)
                } finally {
                    speakerMic.cancelAndJoin()
                    acoustic = null
                }
                recorded.save(output, id)
                row.put("resident_memory", withContext(Dispatchers.IO) { mem() })
                Log.i(TAG, "turn_end id=$id")
                save()
                status("haas_roundtrip_turn", row.toString())
                delay(550)
            }
            report.put("passed", true)
        } catch (failure: Throwable) {
            report.put("failure", failure.toString())
            throw failure
        } finally {
            withContext(NonCancellable) {
                sampler?.cancelAndJoin()
                report.put("memory_samples", JSONArray(memory))
                save()
                residency?.close()
                haas.close()
                voice.shutdown()
                voice.shutdownAndAwait()
                foreground.close()
            }
        }
    }

    /** Pace the original 16kHz samples through the same production VAD and endpoint timers. */
    private class FixtureSource(private val fixture: ByteArray) : ChatLivePcmSource {
        private val samples = ByteArrayOutputStream()
        private val frames = JSONArray()
        @Volatile private var ending = false

        override suspend fun stream(
            feedback: ChatLiveSpeechAudioFeedback?,
            onPcm: ((ByteArray, Int) -> Unit)?,
            onStarted: suspend () -> Unit,
        ) = withContext(Dispatchers.IO) {
            val activity = ChatLiveSpeechActivityDetector(feedback?.speakerAudio)
            try {
                onStarted()
                feedback?.onEchoCancellationReady?.invoke(false)
                var offset = 0
                var nextFrame = SystemClock.elapsedRealtimeNanos()
                val deadline = SystemClock.elapsedRealtime() + 20_000
                val buffer = ByteArray(640)
                while (!ending && SystemClock.elapsedRealtime() < deadline) {
                    nextFrame += 20_000_000L
                    val wait = nextFrame - SystemClock.elapsedRealtimeNanos()
                    if (wait > 0) delay((wait + 999_999L) / 1_000_000L)
                    if (ending) break
                    val count = minOf(fixture.size - offset, buffer.size)
                    fixture.copyInto(buffer, 0, offset, offset + count)
                    buffer.fill(0, count)
                    offset += count
                    frames.put(JSONArray().put(samples.size() / 2).put(buffer.size / 2)
                        .put(SystemClock.elapsedRealtimeNanos()))
                    samples.write(buffer)
                    onPcm?.invoke(buffer, buffer.size)
                    activity.accept(buffer, buffer.size)?.let { feedback?.onSpeechActivity?.invoke(it) }
                }
            } finally {
                activity.close()
            }
        }

        override fun endInput() { ending = true }
        override fun close() = endInput()

        fun save(output: File, id: String) {
            output.resolve("$id.pcm").writeBytes(samples.toByteArray())
            output.resolve("$id.frames.json").writeText(frames.toString())
        }
    }

    private companion object {
        const val TAG = "LamiHaasRoundTrip"
    }
}
