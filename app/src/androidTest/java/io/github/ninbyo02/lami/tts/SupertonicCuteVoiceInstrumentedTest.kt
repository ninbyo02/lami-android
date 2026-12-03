package io.github.ninbyo02.lami.tts

import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.geniex.ComputeTarget
import io.github.ninbyo02.lami.geniex.genieXNpuActivity
import io.github.ninbyo02.lami.ui.screens.home.sanitizeAssistantStreamingTextForTts
import io.github.ninbyo02.lami.ui.screens.home.splitQwenRealtimeStreamingText
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in style comparison through the installed production splitter, renderer and player. */
class SupertonicCuteVoiceInstrumentedTest {
    @Test(timeout = 360_000) fun comparesVoiceWithCurrentJapaneseReadings() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e supertonicCuteVoiceProbe true", args.getString("supertonicCuteVoiceProbe") == "true")
        val backend = args.getString("cuteVoiceBackend") ?: "cpu"
        require(backend in listOf("cpu", "npu"))
        val rounds = args.getString("cuteVoiceRounds")?.toInt() ?: 2
        require(rounds in 1..2)
        val timingOnly = args.getString("cuteVoiceTimingOnly") == "true"
        val context = instrumentation.targetContext
        val managed = context.filesDir.resolve("local_models/tts_audition/supertonic3/light5")
        val directory = if (managed.isDirectory) managed else context.filesDir.resolve("supertonic3-light5")
        val style = directory.resolve("voice.bin")
        fun styleHash() = MessageDigest.getInstance("SHA-256").digest(style.readBytes()).toHexString()
        val expectedHash = requireNotNull(args.getString("cuteVoiceExpectedSha256"))
        assertEquals("Pin the voice being compared", expectedHash, styleHash())
        val out = context.filesDir.resolve("diagnostics/cute-voice-${System.currentTimeMillis()}")
        check(out.mkdirs())
        val cases = JSONArray(instrumentation.context.assets.open("tts/cute-cases.json").bufferedReader().use { it.readText() })
        val rows = JSONArray()
        val measurements = JSONArray()
        val foreground = QwenBenchmarkForeground.launch(context)
        suspend fun <T> route(block: suspend () -> T): T = if (backend == "cpu") {
            genieXNpuActivity.during(ComputeTarget.NPU) { block() }
        } else block()
        fun speech(source: String): String {
            val clean = sanitizeAssistantStreamingTextForTts(source, preserveLayout = true)
            return ChatReplyPacing.retainLayout(clean, if (clean.isBlank()) "" else SpeechTextBuilder.build(clean))
        }
        try {
            withTimeout(340_000) {
                val model = withContext(Dispatchers.IO) {
                    supertonicAuditionModels(context, normalChatPlayback = true).single { it.id == LamiSupertonicNpuBundle.MODEL_ID }
                }
                val speaker = context.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    .first { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                // A fresh session per trial prevents these new sentences being made into cache hits.
                for (round in 1..rounds) for (id in listOf("bright-c-greeting", "bright-c-question")) {
                    val item = (0 until cases.length()).map(cases::getJSONObject).single { it.getString("id") == id }
                    val source = item.getString("text")
                    val session = model.open()
                    try {
                        val warmAt = SystemClock.elapsedRealtime()
                        session.prewarm()
                        val warmMillis = SystemClock.elapsedRealtime() - warmAt
                        val parts = mutableListOf<FloatArray>()
                        val plan = mutableListOf<String>()
                        val row = route {
                            coroutineScope {
                                val started = CompletableDeferred<Long>()
                                val heard = CompletableDeferred<Long>()
                                val presentation = ChatReplyAudioPresentation(-1L) { heard.complete(SystemClock.elapsedRealtime()) }
                                withContext(presentation + LiveConversationTtsTrace()) {
                                    val texts = Channel<String>(Channel.UNLIMITED)
                                    val pcm = Channel<FloatArray>(24)
                                    var tracks = 0
                                    var underruns = -1
                                    var frames = 0L
                                    var firstPcm = 0L
                                    var finishedText = 0L
                                    val begin = SystemClock.elapsedRealtime()
                                    val producer = launch(Dispatchers.Default) {
                                        var consumed = 0
                                        var prefix: String? = null
                                        suspend fun offer(raw: String, final: Boolean) {
                                            val ready = checkNotNull(splitQwenRealtimeStreamingText(raw, final, consumed, prefix, shortPhrases = true))
                                            consumed = ready.consumedLength
                                            prefix = raw.trimStart().take(consumed)
                                            for (chunk in ready.texts) for (phrase in model.splitText(speech(chunk))) {
                                                plan += phrase
                                                texts.send(phrase)
                                            }
                                        }
                                        try {
                                            for (end in 1..source.length) { delay(25); offer(source.take(end), false) }
                                            offer(source, true)
                                            finishedText = SystemClock.elapsedRealtime()
                                        } finally { texts.close() }
                                    }
                                    val synth = async(Dispatchers.Default) {
                                        try {
                                            session.streamReply(texts.receiveAsFlow()) { part ->
                                                if (firstPcm == 0L) firstPcm = SystemClock.elapsedRealtime()
                                                parts += part.copyOf()
                                                pcm.send(part)
                                            }
                                        } finally { pcm.close() }
                                    }
                                    val player = async(Dispatchers.IO) {
                                        playVoicePcm(pcm, started, speaker, onTrackReady = { tracks++ },
                                            onTrackDrained = { track -> underruns = track.underrunCount; frames = track.playbackHeadPosition.toUInt().toLong() },
                                            prepareTrackBeforePcm = true)
                                    }
                                    try {
                                        producer.join(); synth.await(); player.await()
                                        val data = mergeTtsSweepPcm(parts)
                                        assertEquals(1, tracks)
                                        assertEquals(0, underruns)
                                        assertTrue(frames >= data.size)
                                        assertEquals(LamiSupertonicJapaneseText.normalize(speech(source)).filter(Char::isLetterOrDigit), plan.joinToString("").filter(Char::isLetterOrDigit))
                                        JSONObject().put("id", id).put("round", round).put("warmup_ms", warmMillis)
                                            .put("first_pcm_ms", firstPcm - begin).put("audio_start_ms", started.await() - begin)
                                            .put("audio_confirmation_ms", heard.await() - begin).put("text_complete_ms", finishedText - begin)
                                            .put("startup_reserve_ms", presentation.startupReserveMillis)
                                            .put("startup_text_lead_ms", presentation.startupTextLeadMillis)
                                            .put("tracks", tracks).put("underruns", underruns).put("played_frames", frames)
                                            .put("samples", data.size).put("plan", JSONArray(plan)).put("output_type", speaker.type)
                                    } finally { producer.cancel(); synth.cancel(); player.cancel(); texts.cancel(); pcm.cancel() }
                                }
                            }
                        }
                        val wav = "stream-$id-$round.wav"
                        writeTtsSweepWav(out.resolve(wav), mergeTtsSweepPcm(parts))
                        row.put("wav", wav)
                        measurements.put(row)
                        instrumentation.sendStatus(0, Bundle().apply { putString("cute_voice_sample", row.toString()) })
                    } finally { withContext(NonCancellable) { session.close() } }
                }
                val session = model.open()
                try {
                    session.prewarm()
                    for (index in 0 until (if (timingOnly) 0 else cases.length())) {
                        val item = cases.getJSONObject(index)
                        val source = item.getString("text")
                        val plan = model.splitText(speech(source))
                        val parts = mutableListOf<FloatArray>()
                        val begin = SystemClock.elapsedRealtime()
                        route { session.streamReply(plan.asFlow()) { parts += it.copyOf() } }
                        val elapsed = SystemClock.elapsedRealtime() - begin
                        val data = mergeTtsSweepPcm(parts)
                        assertTrue(data.isNotEmpty() && data.all { it.isFinite() && it in -1f..1f })
                        val clipped = data.count { kotlin.math.abs(it) >= 1f }
                        assertEquals(0, clipped)
                        val wav = item.getString("id") + ".wav"
                        writeTtsSweepWav(out.resolve(wav), data)
                        rows.put(JSONObject().put("id", item.getString("id")).put("text", source).put("plan", JSONArray(plan))
                            .put("prosody", JSONArray(plan.map { phrase -> LamiSupertonicProsody.forText(phrase).let {
                                JSONObject().put("text", phrase).put("speed", it.speed.toDouble()).put("gain", it.gain.toDouble())
                                    .put("denoise_steps", it.denoiseSteps ?: 5)
                            } }))
                            .put("wav", wav).put("samples", data.size).put("render_ms", elapsed).put("clipped_samples", clipped)
                            .put("pcm_sha256", ttsSweepPcmSha(data)))
                    }
                } finally { withContext(NonCancellable) { session.close() } }
            }
        } finally {
            foreground.close()
            assertEquals("The compared voice must remain fixed throughout a trial", expectedHash, styleHash())
        }
        val report = JSONObject().put("directory", out.path).put("backend", backend).put("voice_sha256", expectedHash)
            .put("controlled_text_interval_ms", 25).put("actual_llm", false).put("microphone_recording", false)
            .put("cases", rows).put("measurements", measurements)
        out.resolve("report.json").writeText(report.toString(2))
        instrumentation.sendStatus(0, Bundle().apply { putString("cute_voice_report", report.toString()) })
    }
}
