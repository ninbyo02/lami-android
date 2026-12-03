package io.github.ninbyo02.lami.tts

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Bundle
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.geniex.ComputeTarget
import io.github.ninbyo02.lami.geniex.genieXNpuActivity
import io.github.ninbyo02.lami.ui.screens.home.sanitizeAssistantStreamingTextForTts
import io.github.ninbyo02.lami.ui.screens.home.splitQwenRealtimeStreamingText
import io.github.ninbyo02.lami.ui.screens.home.splitStreamingTtsText
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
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

/** Both providers feed PCM callbacks into the same player and presentation-position observer. */
class AndroidTtsSpeedComparisonInstrumentedTest {
    @Test(timeout = 30_000) fun reportsProductionAndroidVoice() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Pass -e androidTtsDefaultVoiceProbe true",
            InstrumentationRegistry.getArguments().getString("androidTtsDefaultVoiceProbe") == "true")
        val ready = CompletableDeferred<Int>()
        val context = instrumentation.targetContext
        val engine = withContext(Dispatchers.Main.immediate) { TextToSpeech(context) { ready.complete(it) } }
        try {
            check(withTimeout(10_000) { ready.await() } == TextToSpeech.SUCCESS)
            val language = engine.setLanguage(Locale.JAPANESE)
            val voice = checkNotNull(engine.voice)
            val row = JSONObject().put("engine", engine.defaultEngine).put("language_result", language)
                .put("voice_after_set_language", voice.name).put("network_required", voice.isNetworkConnectionRequired)
                .put("engine_version", context.packageManager.getPackageInfo(engine.defaultEngine, 0).versionName)
            instrumentation.sendStatus(0, Bundle().apply { putString("android_tts_default_voice", row.toString()) })
        } finally { withContext(NonCancellable + Dispatchers.Main.immediate) { engine.shutdown() } }
    }

    @Test(timeout = 600_000) fun comparesCurrentVoiceWithOfflineAndroidTts() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e androidTtsSpeedComparison true", args.getString("androidTtsSpeedComparison") == "true")
        val rounds = args.getString("androidTtsSpeedRounds")?.toInt() ?: 3
        require(rounds in 1..3)
        val context = instrumentation.targetContext
        val directory = context.filesDir.resolve("diagnostics/tts-android-comparison-${System.currentTimeMillis()}")
        check(directory.mkdirs())
        val foreground = QwenBenchmarkForeground.launch(context)
        val rows = JSONArray()
        try {
            withTimeout(560_000) {
                for (streaming in listOf(false, true)) for (fixture in listOf("greeting", "yes", "new-opening")) {
                    repeat(rounds) { round ->
                        val source = text(fixture, streaming, round)
                        // Fresh LAMI sessions prevent a prior trial from caching a supposedly new sentence.
                        // Android's system service/page caches are left intact, and explicitly reported.
                        val lami = withContext(Dispatchers.IO) {
                            supertonicAuditionModels(context, normalChatPlayback = true)
                                .single { it.id == LamiSupertonicNpuBundle.MODEL_ID }
                        }
                        val sessions = mapOf("lami" to lami.open(), "android" to AndroidCallbackSession(context))
                        val preparations = mutableMapOf<String, Long>()
                        try {
                            val order = if (round % 2 == 0) listOf("lami", "android") else listOf("android", "lami")
                            for (backend in order) {
                                val start = SystemClock.elapsedRealtime()
                                sessions.getValue(backend).prewarm()
                                preparations[backend] = SystemClock.elapsedRealtime() - start
                            }
                            for (backend in order) {
                                val session = sessions.getValue(backend)
                                val row = measure(source, streaming, backend, session, lami.splitText, directory,
                                    "$fixture-${if (streaming) "stream" else "complete"}-${round + 1}-$backend.wav")
                                row.put("fixture", fixture).put("round", round + 1).put("prepare_ms", preparations.getValue(backend))
                                    .put("order", JSONArray(order)).put("original_text", source)
                                if (session is AndroidCallbackSession) row.put("android", session.metadata)
                                rows.put(row)
                                instrumentation.sendStatus(0, Bundle().apply { putString("android_tts_comparison_sample", row.toString()) })
                            }
                        } finally {
                            withContext(NonCancellable) { for (session in sessions.values) session.close() }
                        }
                    }
                }
            }
        } finally {
            foreground.close()
            val report = JSONObject().put("directory", directory.path).put("samples", rows)
                .put("actual_llm", false).put("token_interval_ms", 25).put("sample_rate", 24_000)
                .put("same_player_and_presentation_observer", true).put("os_or_system_service_caches_flushed", false)
                .put("playback_pcm_block_frames", 12_000)
                .put("lami_route", "CPU route used during GenieX NPU replies; no actual LLM contention in this isolated test")
                .put("android_route", "Offline Japanese synthesizeToFile PCM callbacks streamed immediately, without waiting for onDone")
            directory.resolve("report.json").writeText(report.toString(2))
            instrumentation.sendStatus(0, Bundle().apply { putString("android_tts_comparison_report", JSONObject()
                .put("directory", directory.path).put("measurements", rows.length()).toString()) })
        }
    }

    private suspend fun measure(
        source: String, streaming: Boolean, backend: String, session: LamiResidentPcmSession,
        lamiSplit: (String) -> List<String>, directory: File, wav: String,
    ): JSONObject = genieXNpuActivity.during(ComputeTarget.NPU) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val speaker = context.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .first { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        val played = CompletableDeferred<Long>()
        val audible = CompletableDeferred<Long>()
        val presentation = ChatReplyAudioPresentation(-1L) { audible.complete(SystemClock.elapsedRealtime()) }
        withContext(presentation + LiveConversationTtsTrace()) {
            coroutineScope {
                val phrases = Channel<String>(Channel.UNLIMITED)
                val pcm = Channel<FloatArray>(24)
                val captured = mutableListOf<FloatArray>()
                val delivered = mutableListOf<FloatArray>()
                var firstPcmAt = 0L
                var firstModelPcmAt = 0L
                var firstSubmittedAt = 0L
                var textFinishedAt = 0L
                var tracks = 0
                var underruns = -1
                var playedFrames = 0L
                val startedAt = SystemClock.elapsedRealtime()
                val producer = launch(Dispatchers.Default) {
                    try {
                        suspend fun submit(raw: String) {
                            val clean = sanitizeAssistantStreamingTextForTts(raw, preserveLayout = backend == "lami")
                            if (clean.isEmpty()) return
                            val speech = if (backend == "lami") ChatReplyPacing.retainLayout(clean,
                                if (clean.isBlank()) "" else SpeechTextBuilder.build(clean)) else SpeechTextBuilder.build(clean)
                            if (speech.isEmpty()) return
                            if (firstSubmittedAt == 0L && speech.isNotBlank()) firstSubmittedAt = SystemClock.elapsedRealtime()
                            if (backend == "lami") for (phrase in lamiSplit(speech)) phrases.send(phrase)
                            else phrases.send(speech)
                        }
                        if (!streaming) submit(source) else {
                            var consumed = 0
                            var prefix: String? = null
                            for (end in 1..source.length) {
                                delay(25)
                                val partial = source.take(end)
                                val ready = if (backend == "lami") checkNotNull(splitQwenRealtimeStreamingText(
                                    partial, false, consumed, prefix, shortPhrases = true))
                                else splitStreamingTtsText(partial, final = false, consumedLength = consumed)
                                consumed = ready.consumedLength
                                prefix = partial.trimStart().take(consumed)
                                for (part in ready.texts) submit(part)
                            }
                            val final = if (backend == "lami") checkNotNull(splitQwenRealtimeStreamingText(
                                source, true, consumed, prefix, shortPhrases = true))
                            else splitStreamingTtsText(source, final = true, consumedLength = consumed)
                            for (part in final.texts) submit(part)
                        }
                        textFinishedAt = SystemClock.elapsedRealtime()
                    } finally { phrases.close() }
                }
                val synthesis = async(Dispatchers.Default) {
                    try {
                        // Equal packet sizes also make the player's initial start threshold
                        // and read-ahead capacity equal. Android callbacks are only ~21ms.
                        val block = FloatArray(12_000)
                        var used = 0
                        suspend fun deliver(samples: FloatArray) {
                            if (firstPcmAt == 0L) firstPcmAt = SystemClock.elapsedRealtime()
                            delivered += samples
                            pcm.send(samples)
                        }
                        session.streamReply(phrases.receiveAsFlow()) { part ->
                            if (part.isNotEmpty()) {
                                if (firstModelPcmAt == 0L) firstModelPcmAt = SystemClock.elapsedRealtime()
                                captured += part.copyOf()
                                var offset = 0
                                while (offset < part.size) {
                                    val count = minOf(block.size - used, part.size - offset)
                                    part.copyInto(block, used, offset, offset + count)
                                    used += count
                                    offset += count
                                    if (used == block.size) { deliver(block.copyOf()); used = 0 }
                                }
                            }
                        }
                        if (used > 0) deliver(block.copyOf(used))
                    } finally { pcm.close() }
                }
                val playback = async(Dispatchers.IO) {
                    playVoicePcm(pcm, played, speaker, onTrackReady = { tracks++ }, onTrackDrained = { track ->
                        underruns = track.underrunCount; playedFrames = track.playbackHeadPosition.toUInt().toLong()
                    }, prepareTrackBeforePcm = true)
                }
                try {
                    producer.join(); synthesis.await(); playback.await()
                    val samples = mergeTtsSweepPcm(captured)
                    assertTrue("Matching packet sizes must preserve every original PCM sample",
                        samples.contentEquals(mergeTtsSweepPcm(delivered)))
                    assertEquals(1, tracks)
                    assertTrue("Every supplied sample must reach the common playback sink", playedFrames >= samples.size)
                    writeTtsSweepWav(directory.resolve(wav), samples)
                    JSONObject().put("backend", backend).put("input_mode", if (streaming) "stream-25ms" else "complete-text")
                        .put("first_submission_ms", firstSubmittedAt - startedAt).put("first_pcm_ms", firstPcmAt - startedAt)
                        .put("first_model_pcm_ms", firstModelPcmAt - startedAt)
                        .put("audio_play_ms", played.await() - startedAt).put("audio_confirmation_ms", audible.await() - startedAt)
                        .put("submission_to_audio_confirmation_ms", audible.await() - firstSubmittedAt)
                        .put("text_finished_ms", textFinishedAt - startedAt).put("audio_during_text", audible.await() < textFinishedAt)
                        .put("tracks", tracks).put("underruns", underruns).put("played_frames", playedFrames)
                        .put("samples", samples.size).put("audio_seconds", samples.size / 24_000.0).put("wav", wav)
                } finally {
                    producer.cancel(); synthesis.cancel(); playback.cancel(); phrases.cancel(); pcm.cancel()
                }
            }
        }
    }

    private fun text(fixture: String, streaming: Boolean, round: Int): String {
        val opening = when (fixture) {
            "greeting" -> "こんにちは。"
            "yes" -> listOf("はい、旅行先のご相談に対応します。", "はい、メールの作成をお手伝いします。", "はい、短い物語の作成に対応します。")[round]
            else -> if (streaming) listOf("夕暮れの浜辺で波の音を聞きましょう。", "朝の高原で新鮮な空気を吸いましょう。", "木陰のベンチでゆっくり休みましょう。")[round]
                else listOf("窓辺の白い花を眺めてみましょう。", "庭先の小さな池を見に行きましょう。", "川辺の細い道を歩いてみましょう。")[round]
        }
        return if (!streaming) opening else opening + "\n\n知りたいことや試してみたいことがあれば、気軽に教えてください。"
    }
}

/** Diagnostic adapter only. The production Android backend keeps using TextToSpeech.speak(). */
private class AndroidCallbackSession(private val context: Context) : LamiResidentPcmSession {
    private var engine: TextToSpeech? = null
    private var sequence = 0
    val metadata = JSONObject()

    override suspend fun prewarm() {
        val ready = CompletableDeferred<Int>()
        val start = SystemClock.elapsedRealtime()
        val tts = withContext(Dispatchers.Main.immediate) { TextToSpeech(context) { ready.complete(it) } }.also { engine = it }
        check(withTimeout(20_000) { ready.await() } == TextToSpeech.SUCCESS)
        val voice = checkNotNull(tts.offlineJapaneseVoice())
        check(tts.setVoice(voice) == TextToSpeech.SUCCESS)
        check(tts.setSpeechRate(AndroidTtsController.DEFAULT_SPEECH_RATE) == TextToSpeech.SUCCESS)
        check(tts.setPitch(AndroidTtsController.DEFAULT_PITCH) == TextToSpeech.SUCCESS)
        metadata.put("engine", tts.defaultEngine).put("voice", voice.name).put("offline", !voice.isNetworkConnectionRequired)
            .put("initialization_ms", SystemClock.elapsedRealtime() - start)
            .put("speech_rate", AndroidTtsController.DEFAULT_SPEECH_RATE).put("pitch", AndroidTtsController.DEFAULT_PITCH)
        val warm = SystemClock.elapsedRealtime()
        stream("音声合成の準備をしています。") { }
        metadata.put("silent_warmup_ms", SystemClock.elapsedRealtime() - warm)
    }

    override suspend fun synthesize(text: String): FloatArray {
        val parts = mutableListOf<FloatArray>()
        stream(text) { parts += it }
        return mergeTtsSweepPcm(parts)
    }

    override suspend fun stream(text: String, emit: suspend (FloatArray) -> Unit) {
        val tts = checkNotNull(engine)
        val id = "android-speed-${++sequence}"
        val file = File.createTempFile("tts-speed-", ".wav", context.cacheDir)
        val chunks = Channel<FloatArray>(Channel.UNLIMITED)
        val done = CompletableDeferred<Unit>()
        var formatReady = false
        fun fail(failure: Throwable) { done.completeExceptionally(failure); chunks.close(failure) }
        val listener = object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            @Synchronized override fun onBeginSynthesis(utteranceId: String?, rate: Int, format: Int, channels: Int) {
                if (utteranceId != id) return
                formatReady = rate == 24_000 && format == AudioFormat.ENCODING_PCM_16BIT && channels == 1
                if (!formatReady) fail(IllegalStateException("This paired sink requires the observed 24kHz mono PCM16 format: $rate/$format/$channels"))
            }
            @Synchronized override fun onAudioAvailable(utteranceId: String?, audio: ByteArray) {
                if (utteranceId != id || done.isCompleted || audio.isEmpty()) return
                try {
                    check(formatReady && audio.size % 2 == 0)
                    val bytes = ByteBuffer.wrap(audio).order(ByteOrder.LITTLE_ENDIAN)
                    val pcm = FloatArray(audio.size / 2) { bytes.short / 32768f }
                    chunks.trySend(pcm).getOrThrow()
                } catch (failure: Exception) { fail(failure) }
            }
            @Synchronized override fun onDone(utteranceId: String?) {
                if (utteranceId == id) { chunks.close(); done.complete(Unit) }
            }
            @Deprecated("Required legacy callback") override fun onError(utteranceId: String?) = onError(utteranceId, TextToSpeech.ERROR)
            override fun onError(utteranceId: String?, errorCode: Int) { if (utteranceId == id) fail(IllegalStateException("Android TTS error $errorCode")) }
            override fun onStop(utteranceId: String?, interrupted: Boolean) { if (utteranceId == id) fail(IllegalStateException("Android TTS interrupted")) }
        }
        var finished = false
        try {
            withContext(Dispatchers.Main.immediate) {
                check(tts.setOnUtteranceProgressListener(listener) == TextToSpeech.SUCCESS)
                check(tts.synthesizeToFile(text, Bundle(), file, id) == TextToSpeech.SUCCESS)
            }
            withTimeout(30_000) { for (part in chunks) emit(part); done.await() }
            finished = true
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) { if (!finished) tts.stop() }
            chunks.cancel(); file.delete()
        }
    }

    override suspend fun close() = withContext(Dispatchers.Main.immediate) { engine?.stop(); engine?.shutdown(); engine = null; Unit }
}
