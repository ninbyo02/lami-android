package io.github.ninbyo02.lami.tts

import android.media.AudioFormat
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** System-engine synthesis benchmark, without audio playback or global settings. */
class LamiAndroidSystemTtsBenchmarkInstrumentedTest {
    @Test
    fun measuresInstalledOfflineJapaneseSynthesis(): Unit = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e systemTtsBenchmark true", args.getString("systemTtsBenchmark") == "true")
        val rounds = args.getString("systemTtsRounds")?.toInt() ?: 2
        require(rounds in 1..10)
        val requestedEngine = args.getString("systemTtsEngine")?.takeIf { it.isNotBlank() }
        val texts = args.getString("systemTtsTextsJson")?.let { encoded ->
            val values = JSONArray(encoded)
            require(values.length() in 1..8)
            (0 until values.length()).map { values.getString(it) }
        } ?: args.getString("systemTtsText")?.let { listOf(it) }
            ?: listOf("こんにちは。",
                "散歩に備えて、動きやすい服装と靴を選びましょう。水筒やタオルも忘れずに持参してください。")
        require(texts.all { it.isNotBlank() && it.length <= 600 })
        val context = instrumentation.targetContext
        val directory = context.filesDir.resolve("diagnostics/android-system-tts")
            .resolve("run-${System.currentTimeMillis()}")
        check(directory.mkdirs() || directory.isDirectory)
        val results = JSONArray()
        val report = JSONObject().put("scope", "System Android TTS synthesizeToFile; no playback or LLM")
            .put("requested_engine", requestedEngine ?: JSONObject.NULL)
            .put("engine_selection", if (requestedEngine == null) "configured default" else "explicit constructor package")
            .put("os_page_cache_flushed", false).put("results", results)
        val wake = context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LAMI:SystemTtsBenchmark")
        wake.acquire(10 * 60_000L)
        var engine: TextToSpeech? = null
        try {
            val initialized = CompletableDeferred<Int>()
            val initStarted = SystemClock.elapsedRealtimeNanos()
            val tts = withContext(Dispatchers.Main.immediate) {
                if (requestedEngine == null) TextToSpeech(context) { initialized.complete(it) }
                else TextToSpeech(context, { initialized.complete(it) }, requestedEngine)
            }.also { engine = it }
            check(withTimeout(30_000) { initialized.await() } == TextToSpeech.SUCCESS)
            report.put("initialization_ms", elapsedMs(initStarted))
                .put("configured_default_engine", tts.defaultEngine)
                .put("installed_engines", JSONArray(tts.engines.map { it.name }))
            if (requestedEngine != null) check(tts.engines.any { it.name == requestedEngine })
            val voice = checkNotNull(tts.offlineJapaneseVoice()) { "No installed offline Japanese voice" }
            check(!voice.isNetworkConnectionRequired)
            check(tts.setVoice(voice) == TextToSpeech.SUCCESS)
            check(tts.setSpeechRate(AndroidTtsController.DEFAULT_SPEECH_RATE) == TextToSpeech.SUCCESS)
            check(tts.setPitch(AndroidTtsController.DEFAULT_PITCH) == TextToSpeech.SUCCESS)
            report.put("voice_name", voice.name).put("voice_language", voice.locale.toLanguageTag())
                .put("network_required", voice.isNetworkConnectionRequired)
                .put("speech_rate", AndroidTtsController.DEFAULT_SPEECH_RATE)
                .put("pitch", AndroidTtsController.DEFAULT_PITCH)
            var trial = 0
            val measuredTexts = mutableSetOf<String>()
            repeat(rounds) { round ->
                texts.forEachIndexed { index, text ->
                    val id = "system-tts-${++trial}"
                    val wav = directory.resolve("round-${round + 1}-text-$index.wav")
                    val previouslyMeasured = text in measuredTexts
                    val row = measure(tts, id, text, wav)
                        .put("round", round + 1).put("text_index", index).put("text", text)
                        .put("same_text_measured_earlier_in_session", previouslyMeasured)
                        .put("session_phase", if (trial == 1) "first_synthesis_after_initialization" else "resident")
                        .put("requested_engine", requestedEngine ?: JSONObject.NULL)
                        .put("configured_default_engine", tts.defaultEngine)
                        .put("voice_name", voice.name).put("voice_language", voice.locale.toLanguageTag())
                        .put("wav", wav.absolutePath)
                    if (trial == 1) row.put("initialization_plus_first_pcm_ms",
                        report.getDouble("initialization_ms") + row.getDouble("first_pcm_ms"))
                    measuredTexts += text
                    results.put(row)
                    save(directory, report)
                    instrumentation.sendStatus(0, Bundle().apply { putString("android_system_tts", row.toString()) })
                }
            }
            report.put("passed", true)
        } catch (failure: Throwable) {
            report.put("passed", false).put("error", "${failure.javaClass.simpleName}: ${failure.message}")
            throw failure
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                try {
                    engine?.stop()
                    engine?.shutdown()
                } finally {
                    save(directory, report)
                    if (wake.isHeld) wake.release()
                }
            }
        }
    }

    private suspend fun measure(tts: TextToSpeech, id: String, text: String, wav: File): JSONObject {
        val begin = AtomicLong()
        val first = AtomicLong()
        val start = AtomicLong()
        val callbackBytes = AtomicLong()
        val callbackCount = AtomicInteger()
        val sampleRate = AtomicInteger()
        val channels = AtomicInteger()
        val encoding = AtomicInteger()
        val done = CompletableDeferred<Long>()
        val listener = object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                if (utteranceId == id) start.compareAndSet(0, SystemClock.elapsedRealtimeNanos())
            }
            override fun onBeginSynthesis(utteranceId: String?, rate: Int, audioFormat: Int, channelCount: Int) {
                if (utteranceId != id) return
                sampleRate.set(rate); channels.set(channelCount); encoding.set(audioFormat)
                begin.compareAndSet(0, SystemClock.elapsedRealtimeNanos())
            }
            override fun onAudioAvailable(utteranceId: String?, audio: ByteArray) {
                if (utteranceId != id || audio.isEmpty()) return
                first.compareAndSet(0, SystemClock.elapsedRealtimeNanos())
                callbackBytes.addAndGet(audio.size.toLong())
                callbackCount.incrementAndGet()
            }
            override fun onDone(utteranceId: String?) {
                if (utteranceId == id) done.complete(SystemClock.elapsedRealtimeNanos())
            }
            @Deprecated("Required legacy callback")
            override fun onError(utteranceId: String?) = onError(utteranceId, TextToSpeech.ERROR)
            override fun onError(utteranceId: String?, errorCode: Int) {
                if (utteranceId == id) done.completeExceptionally(IllegalStateException("TTS error $errorCode"))
            }
            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                if (utteranceId == id) done.completeExceptionally(IllegalStateException("TTS stopped"))
            }
        }
        check(tts.setOnUtteranceProgressListener(listener) == TextToSpeech.SUCCESS)
        val submitted = SystemClock.elapsedRealtimeNanos()
        check(tts.synthesizeToFile(text, Bundle(), wav, id) == TextToSpeech.SUCCESS)
        val finished = withTimeout(120_000) { done.await() }
        check(begin.get() in submitted..finished && first.get() in submitted..finished)
        check(sampleRate.get() > 0 && channels.get() > 0 && callbackBytes.get() > 0)
        val bytesPerSample = when (encoding.get()) {
            AudioFormat.ENCODING_PCM_8BIT -> 1
            AudioFormat.ENCODING_PCM_16BIT -> 2
            AudioFormat.ENCODING_PCM_FLOAT -> 4
            else -> error("Unsupported callback PCM encoding ${encoding.get()}")
        }
        val duration = callbackBytes.get().toDouble() /
            (sampleRate.get().toDouble() * channels.get() * bytesPerSample)
        val wave = readWav(wav)
        check(wave.getLong("data_bytes") == callbackBytes.get()) { "WAV/callback PCM byte counts differ" }
        check(wave.getInt("sample_rate") == sampleRate.get() && wave.getInt("channels") == channels.get())
        val synthesisMs = (finished - submitted) / 1e6
        return JSONObject().put("begin_synthesis_ms", (begin.get() - submitted) / 1e6)
            .put("first_pcm_ms", (first.get() - submitted) / 1e6)
            .put("on_start_ms", start.get().takeIf { it > 0 }?.let { (it - submitted) / 1e6 } ?: JSONObject.NULL)
            .put("synthesis_complete_ms", synthesisMs).put("audio_seconds", duration)
            .put("generation_rtf", synthesisMs / (duration * 1_000))
            .put("pcm_bytes", callbackBytes.get()).put("pcm_callbacks", callbackCount.get())
            .put("sample_rate", sampleRate.get()).put("channels", channels.get())
            .put("audio_format", encoding.get()).put("wav_format", wave)
    }

    private fun readWav(file: File): JSONObject = RandomAccessFile(file, "r").use { stream ->
        fun tag(): String = ByteArray(4).also { stream.readFully(it) }.toString(Charsets.US_ASCII)
        fun unsignedInt(): Long = Integer.toUnsignedLong(Integer.reverseBytes(stream.readInt()))
        fun unsignedShort(): Int = java.lang.Short.reverseBytes(stream.readShort()).toInt() and 0xffff
        check(tag() == "RIFF"); unsignedInt(); check(tag() == "WAVE")
        val result = JSONObject()
        while (stream.filePointer + 8 <= stream.length()) {
            val name = tag()
            val size = unsignedInt()
            val payload = stream.filePointer
            check(size <= stream.length() - payload)
            when (name) {
                "fmt " -> {
                    check(size >= 16)
                    result.put("encoding", unsignedShort()).put("channels", unsignedShort())
                        .put("sample_rate", unsignedInt())
                    unsignedInt(); unsignedShort()
                    result.put("bits_per_sample", unsignedShort())
                }
                "data" -> result.put("data_bytes", size)
            }
            stream.seek(payload + size + (size and 1L))
        }
        check(result.has("sample_rate") && result.optLong("data_bytes") > 0)
        result.put("file_bytes", file.length())
    }

    private fun elapsedMs(start: Long): Double = (SystemClock.elapsedRealtimeNanos() - start) / 1e6
    private fun save(directory: File, report: JSONObject) {
        directory.resolve("report.json").writeText(report.toString(2) + "\n")
    }
}
