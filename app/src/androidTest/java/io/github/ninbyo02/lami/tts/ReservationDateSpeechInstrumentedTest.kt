package io.github.ninbyo02.lami.tts

import android.media.AudioTrack
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.ui.screens.home.InlineRemoteControlCardMetadata
import io.github.ninbyo02.lami.ui.screens.home.InlineRemoteControlPhase
import io.github.ninbyo02.lami.ui.screens.home.remoteControlResultSpeech
import io.github.ninbyo02.lami.ui.screens.home.sanitizeAssistantStreamingProseForTts
import io.github.ninbyo02.lami.ui.screens.home.sanitizeAssistantTextForTts
import io.github.ninbyo02.lami.ui.screens.home.splitQwenRealtimeStreamingText
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Actual selected engine, warm cache and AudioTrack; no appliance command is executed. */
class ReservationDateSpeechInstrumentedTest {
    @Test fun comparesNativeClockFormsInTheActualReservationContexts() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("reservationNativeForms") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val directory = context.filesDir.resolve("diagnostics/reservation-native-${System.currentTimeMillis()}")
        check(directory.mkdirs())
        instrumentation.sendStatus(0, Bundle().apply { putString("reservation_native_directory", directory.path) })
        val reference = "じゅういちがつにじゅうくにちにじゅうにじぜろふん"
        val expected = checkNotNull(SpeechQualityPhonemes.expected(SpeechQualityReading.canonical(reference), reference))
        val forms = linkedMapOf("baseline" to "ニジュウニじ", "katakana" to "ニジュウニジ", "written" to "二十二時",
            "hiragana" to "にじゅうにじ", "mixed-final" to "にじゅうにジ", "split-tens" to "ニジュウ にじ", "split-unit" to "ニジュウニ じ")
        val templates = linkedMapOf("automatic" to "「照明」の消灯をジュウイチがつ ニジュウクにち %s ゼロふんに予約しました。",
            "streaming" to "ジュウイチがつ ニジュウクにち %s ゼロふんの電気をけす予約はキャンセルしました。")
        val rows = JSONArray()
        val foreground = QwenBenchmarkForeground.launch(context)
        val option = withContext(Dispatchers.IO) {
            supertonicAuditionModels(context, normalChatPlayback = true, preparedPhraseCacheEnabled = false,
                generationStepsOverride = 7, useUniDic = false).single { it.id == LamiSupertonicNpuBundle.CPU_MODEL_ID }
        }
        val session = option.open()
        try {
            SpeechQualityPhonemeRecognizer(context) { true }.use { phonemes ->
                SpeechQualityRecognizer(context) { true }.use { recognizer ->
                    for ((contextId, template) in templates) for ((id, form) in forms) {
                        val text = template.format(form)
                        val parts = mutableListOf<FloatArray>()
                        session.streamReply(kotlinx.coroutines.flow.flowOf(text)) { parts += it.copyOf() }
                        val pcm = mergeTtsSweepPcm(parts)
                        val actual = phonemes.recognize(pcm)
                        val count = expected.split(' ').size
                        val complete = actual.phones.split(' ').windowed(count).any { SpeechQualityPhonemes.matches(expected, it.joinToString(" ")) }
                        writeTtsSweepWav(directory.resolve("$contextId-$id.wav"), pcm)
                        val row = JSONObject().put("id", id).put("context", contextId).put("text", text)
                            .put("complete", complete).put("expected", expected).put("phones", actual.phones)
                            .put("confidence", actual.confidence).put("recognized", recognizer.recognize(pcm))
                        rows.put(row)
                        instrumentation.sendStatus(0, Bundle().apply { putString("reservation_native_case", row.toString()) })
                    }
                }
            }
        } finally {
            withContext(NonCancellable) { session.close() }
            directory.resolve("report.json").writeText(JSONObject().put("cases", rows).toString(2))
            foreground.close()
        }
    }

    @Test fun reservationDatesRemainCompleteThroughAutomaticReplayAndStreamedChatSpeech() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("reservationDateSpeech") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        // SettingsPreferences deliberately uses a separate DataStore during instrumentation.
        // The host supplies the production preference without changing either DataStore.
        val modelId = checkNotNull(args.getString("reservationDateVoice")) { "Pass the installed voice preference" }
        check(modelId in listOf(LamiSupertonicNpuBundle.MODEL_ID, LamiSupertonicNpuBundle.CPU_MODEL_ID))
        val directory = context.filesDir.resolve("diagnostics/reservation-date-${System.currentTimeMillis()}")
        check(directory.mkdirs())
        instrumentation.sendStatus(0, Bundle().apply { putString("reservation_date_directory", directory.path) })
        val rows = JSONArray()
        val report = JSONObject().put("model", modelId).put("cases", rows).put("infrared_transmitted", false)
        val message = "「照明」の消灯を11/29 22:00に予約しました。"
        val metadata = InlineRemoteControlCardMetadata(InlineRemoteControlPhase.COMPLETED, "予約済み",
            scheduledLightingOffId = "00000000-0000-0000-0000-000000000000")
        val automatic = checkNotNull(remoteControlResultSpeech(InlineRemoteControlPhase.WORKING, metadata, message))
        val replay = sanitizeAssistantTextForTts(message, preserveLayout = true)
        val streaming = "承知いたしました。**11/29 22:00 の電気を消す予約はキャンセルしました。**"
        val reference = "じゅういちがつにじゅうくにちにじゅうにじぜろふん"
        val expected = checkNotNull(SpeechQualityPhonemes.expected(SpeechQualityReading.canonical(reference), reference))
        val foreground = QwenBenchmarkForeground.launch(context)
        try {
            SpeechQualityPhonemeRecognizer(context) { true }.use { phonemes ->
                SpeechQualityRecognizer(context) { true }.use { recognizer ->
                    for ((id, source) in listOf("automatic" to automatic, "replay" to replay, "streaming" to streaming)) {
                        val captured = CopyOnWriteArrayList<FloatArray>()
                        val firstPcm = CompletableDeferred<Unit>()
                        val drained = CompletableDeferred<Unit>()
                        var tracks = 0
                        val engine = LamiVoiceEngineFactory.createForChat(context, MutableStateFlow(modelId), playPcm = { chunks, started ->
                            coroutineScope {
                                val observed = Channel<FloatArray>(Channel.RENDEZVOUS)
                                val tee = launch {
                                    try { for (samples in chunks) {
                                        captured += samples.copyOf()
                                        firstPcm.complete(Unit)
                                        observed.send(samples)
                                    } } finally { observed.close() }
                                }
                                try {
                                    playVoicePcm(observed, started, output = null, prepareTrackBeforePcm = true,
                                        onTrackReady = { track ->
                                            assertEquals(LamiPcmContract.SAMPLE_RATE, track.sampleRate)
                                            if (id != "automatic" || args.getString("audibleReservationDate") != "true")
                                                assertEquals(AudioTrack.SUCCESS, track.setVolume(0f))
                                            tracks++
                                        }, onTrackDrained = { drained.complete(Unit) })
                                } finally { tee.cancel(); observed.cancel() }
                            }
                        })
                        try {
                            withTimeout(120_000) {
                                if (id == "streaming") {
                                    var consumed = 0
                                    var prefix: String? = null
                                    suspend fun update(text: String, final: Boolean) {
                                        val chunks = checkNotNull(splitQwenRealtimeStreamingText(text, final, consumed, prefix, shortPhrases = true))
                                        for (chunk in chunks.texts) {
                                            val clean = sanitizeAssistantStreamingProseForTts(chunk, preserveLayout = true)
                                            if (clean.isNotEmpty()) { engine.appendReplySpeech(1, clean); yield() }
                                        }
                                        consumed = chunks.consumedLength
                                        prefix = text.trimStart().take(consumed)
                                    }
                                    val greeting = "承知いたしました。"
                                    update(greeting, false)
                                    firstPcm.await()
                                    for (end in greeting.length + 1..source.length) update(source.take(end), false)
                                    update(source, true)
                                    engine.finishReplySpeech()
                                } else engine.speak(source)
                                firstPcm.await()
                                drained.await()
                                engine.isSpeaking.first { !it }
                            }
                            val pcm = mergeTtsSweepPcm(captured.toList())
                            val actual = phonemes.recognize(pcm)
                            val count = expected.split(' ').size
                            val complete = actual.phones.split(' ').windowed(count).any {
                                SpeechQualityPhonemes.matches(expected, it.joinToString(" "))
                            }
                            val wave = SpeechQualityWave.inspect(pcm)
                            writeTtsSweepWav(directory.resolve("$id.wav"), pcm)
                            val row = JSONObject().put("id", id).put("source", source).put("tracks", tracks)
                                .put("complete", complete).put("expected", expected).put("phones", actual.phones)
                                .put("recognized", recognizer.recognize(pcm)).put("samples", pcm.size)
                                .put("clipped", wave.clipped).put("sha256", ttsSweepPcmSha(pcm))
                            rows.put(row)
                            instrumentation.sendStatus(0, Bundle().apply { putString("reservation_date_case", row.toString()) })
                            assertTrue(row.toString(), complete && wave.clipped == 0 && tracks == 1)
                        } finally { withContext(NonCancellable) { withTimeout(20_000) { engine.shutdownAndAwait() } } }
                    }
                }
            }
            assertEquals("The warm replay must retain the same complete audio", rows.getJSONObject(0).getString("sha256"), rows.getJSONObject(1).getString("sha256"))
            report.put("passed", true)
        } finally {
            directory.resolve("report.json").writeText(report.toString(2))
            foreground.close()
        }
    }
}
