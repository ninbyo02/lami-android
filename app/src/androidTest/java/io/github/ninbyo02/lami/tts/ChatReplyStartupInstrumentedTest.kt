package io.github.ninbyo02.lami.tts

import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.geniex.ComputeTarget
import io.github.ninbyo02.lami.geniex.genieXNpuActivity
import io.github.ninbyo02.lami.ui.screens.home.sanitizeAssistantStreamingTextForTts
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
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

/** Token arrivals are controlled here; real LLM latency is checked by the separate Home test. */
class ChatReplyStartupInstrumentedTest {
    private data class Measurement(val report: JSONObject, val samples: FloatArray, val phrases: List<String>)

    @Test(timeout = 300_000) fun comparesEarlierSpeechWithoutDroppingPcm() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Pass -e supertonicStartupComparison true",
            InstrumentationRegistry.getArguments().getString("supertonicStartupComparison") == "true")
        val context = instrumentation.targetContext
        val directory = context.filesDir.resolve("diagnostics/tts-earlier-start-${System.currentTimeMillis()}")
        check(directory.mkdirs())
        val foreground = QwenBenchmarkForeground.launch(context)
        val rows = JSONArray()
        try {
            withTimeout(280_000) {
                val fixtures = listOf(
                    "greeting" to "こんにちは！何かお手伝いできることはありますか？\n\nお気軽にご相談ください。",
                    "yes" to "はい、喜んでお手伝いします。\n\n旅行先のご相談にも対応します。",
                    "new-opening" to "明日の朝は公園を歩きましょう。\n\n必要な持ち物は、水と帽子です。",
                )
                for ((name, source) in fixtures) repeat(2) { round ->
                    val measurements = mutableMapOf<Boolean, Measurement>()
                    for (optimized in if (round == 0) listOf(false, true) else listOf(true, false)) {
                        val result = measure(source, optimized)
                        val row = result.report.put("fixture", name).put("round", round + 1)
                        val file = "$name-${round + 1}-${if (optimized) "optimized" else "control"}.wav"
                        writeTtsSweepWav(directory.resolve(file), result.samples)
                        row.put("wav", file)
                        rows.put(row)
                        measurements[optimized] = result
                        instrumentation.sendStatus(0, Bundle().apply { putString("tts_startup_sample", row.toString()) })
                    }
                    val control = measurements.getValue(false)
                    val optimized = measurements.getValue(true)
                    assertEquals("Comparison must synthesize the same complete phrases", control.phrases, optimized.phrases)
                    assertTrue("Earlier playback must preserve every prepared Float PCM sample",
                        control.samples.contentEquals(optimized.samples))
                }
            }
        } finally {
            foreground.close()
            directory.resolve("report.json").writeText(JSONObject().put("directory", directory.path)
                .put("controlled_token_arrival", true).put("actual_llm", false).put("samples", rows).toString(2))
            instrumentation.sendStatus(0, Bundle().apply { putString("tts_startup_report", JSONObject()
                .put("directory", directory.path).put("measurements", rows.length()).toString()) })
        }
    }

    private suspend fun measure(source: String, optimized: Boolean): Measurement {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val model = withContext(Dispatchers.IO) {
            supertonicAuditionModels(context, numThreads = if (optimized) 6 else 4,
                normalChatPlayback = true, preparedPhraseCacheEnabled = optimized)
                .single { it.id == LamiSupertonicNpuBundle.MODEL_ID }
        }
        val session = model.open()
        val warmStart = SystemClock.elapsedRealtime()
        try {
            session.prewarm()
            val warmupMillis = SystemClock.elapsedRealtime() - warmStart
            return genieXNpuActivity.during(ComputeTarget.NPU) {
                coroutineScope {
                    val speaker = context.getSystemService(AudioManager::class.java)
                        .getDevices(AudioManager.GET_DEVICES_OUTPUTS).first { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    val startedAt = SystemClock.elapsedRealtime()
                    val playing = CompletableDeferred<Long>()
                    val confirmed = CompletableDeferred<Long>()
                    val presentation = ChatReplyAudioPresentation(-1L) { confirmed.complete(SystemClock.elapsedRealtime()) }
                    withContext(presentation + LiveConversationTtsTrace()) {
                        val phrases = Channel<String>(Channel.UNLIMITED)
                        val pcm = Channel<FloatArray>(24)
                        val planned = mutableListOf<String>()
                        val captured = mutableListOf<FloatArray>()
                        var consumed = 0
                        var feedFinishedAt = 0L
                        var firstPcmAt = 0L
                        var tracks = 0
                        var underruns = -1
                        var playedFrames = 0L
                        val producer = launch(Dispatchers.Default) {
                            try {
                                val gate = source.lastIndexOf("\n\n") + 2
                                suspend fun submit(raw: String) {
                                    val clean = sanitizeAssistantStreamingTextForTts(raw, preserveLayout = true)
                                    if (clean.isEmpty()) return
                                    val speech = ChatReplyPacing.retainLayout(clean,
                                        if (clean.isBlank()) "" else SpeechTextBuilder.build(clean))
                                    for (phrase in model.splitText(speech)) {
                                        planned += phrase
                                        phrases.send(phrase)
                                    }
                                }
                                for (end in 1..source.length) {
                                    delay(25)
                                    val pending = source.substring(consumed, end)
                                    // Opening=false reproduces the old short-phrase policy, which
                                    // ignored the opening flag and held a tiny acknowledgement.
                                    val ready = QwenRealtimePhrasePolicy.splitChatPartial(pending,
                                        opening = optimized && consumed == 0, shortPhrases = true)
                                    for (raw in ready) { consumed += raw.length; submit(raw) }
                                    if (end == gate) playing.await()
                                }
                                for (raw in QwenRealtimePhrasePolicy.split(source.substring(consumed), shortPhrases = true)) submit(raw)
                                feedFinishedAt = SystemClock.elapsedRealtime()
                            } finally { phrases.close() }
                        }
                        val synthesis = async(Dispatchers.Default) {
                            try {
                                session.streamReply(phrases.receiveAsFlow()) { part ->
                                    if (firstPcmAt == 0L) firstPcmAt = SystemClock.elapsedRealtime()
                                    captured += part.copyOf()
                                    pcm.send(part)
                                }
                            } finally { pcm.close() }
                        }
                        val playback = async(Dispatchers.IO) {
                            playVoicePcm(pcm, playing, speaker, onTrackReady = { tracks++ },
                                onTrackDrained = { track -> underruns = track.underrunCount
                                    playedFrames = track.playbackHeadPosition.toUInt().toLong() },
                                prepareTrackBeforePcm = true)
                        }
                        try {
                            producer.join()
                            synthesis.await()
                            playback.await()
                            val samples = mergeTtsSweepPcm(captured)
                            assertEquals(1, tracks)
                            assertEquals("No opening or inter-phrase supply gap is allowed", 0, underruns)
                            assertTrue(playedFrames >= samples.size)
                            assertTrue(playing.await() < feedFinishedAt)
                            val expected = LamiSupertonicJapaneseText.normalize(SpeechTextBuilder.build(
                                sanitizeAssistantStreamingTextForTts(source, preserveLayout = true))).filter(Char::isLetterOrDigit)
                            assertEquals(expected, planned.joinToString("").filter(Char::isLetterOrDigit))
                            Measurement(JSONObject().put("optimized", optimized).put("threads", if (optimized) 6 else 4)
                                .put("warmup_ms", warmupMillis).put("first_pcm_ms", firstPcmAt - startedAt)
                                .put("audio_play_ms", playing.await() - startedAt)
                                .put("audio_confirmation_ms", confirmed.await() - startedAt)
                                .put("startup_reserve_ms", presentation.startupReserveMillis)
                                .put("startup_text_lead_ms", presentation.startupTextLeadMillis)
                                .put("tracks", tracks).put("underruns", underruns).put("played_frames", playedFrames)
                                .put("samples", samples.size).put("pcm_sha256", ttsSweepPcmSha(samples)), samples, planned.toList())
                        } finally {
                            producer.cancel(); synthesis.cancel(); playback.cancel()
                            phrases.cancel(); pcm.cancel()
                        }
                    }
                }
            }
        } finally { withContext(NonCancellable) { session.close() } }
    }
}
