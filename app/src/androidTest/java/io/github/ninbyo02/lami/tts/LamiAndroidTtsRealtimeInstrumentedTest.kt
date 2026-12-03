package io.github.ninbyo02.lami.tts

import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

class LamiAndroidTtsRealtimeInstrumentedTest {
    @Test
    fun directOfflineJapaneseSpeech() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e realtimeAndroidTts true to measure the installed offline voice",
            args.getString("realtimeAndroidTts") == "true")
        val rounds = (args.getString("realtimeAndroidTtsRounds") ?: "5").toInt()
        require(rounds in 1..24) { "realtimeAndroidTtsRounds must be 1–24" }
        val text = args.getString("realtimeAndroidTtsText") ?: FIXED_REPLY
        require(text.isNotBlank() && text.length <= 600)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val power = context.getSystemService(PowerManager::class.java)
        val wake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LAMI:RealtimeAndroidTtsTest")
        wake.acquire(15_000L + (rounds + 1) * 25_000L)
        val initialization = CompletableDeferred<Int>()
        var engine: TextToSpeech? = null
        try {
            val tts = withContext(Dispatchers.Main.immediate) {
                TextToSpeech(context) { initialization.complete(it) }.also { engine = it }
            }
            check(withTimeout(10_000) { initialization.await() } == TextToSpeech.SUCCESS)
            val voice = checkNotNull(tts.offlineJapaneseVoice()) {
                "No installed offline Japanese Android TTS voice"
            }
            check(tts.setVoice(voice) == TextToSpeech.SUCCESS)
            check(tts.setSpeechRate(AndroidTtsController.DEFAULT_SPEECH_RATE) == TextToSpeech.SUCCESS)
            check(tts.setPitch(AndroidTtsController.DEFAULT_PITCH) == TextToSpeech.SUCCESS)
            measure(tts, "warmup", "音声の準備ができました。")
            repeat(rounds) { index ->
                val report = measure(tts, "trial-${index + 1}", text)
                    .put("text", text)
                    .put("voice", "android-tts-direct")
                    .put("fixture", "fixed-reply")
                    .put("turn", index + 1)
                    .put("engine", tts.defaultEngine)
                    .put("android_voice", voice.name)
                    .put("offline_japanese", true)
                instrumentation.sendStatus(0, Bundle().apply { putString("realtime_android_tts", report.toString()) })
            }
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                engine?.stop()
                engine?.shutdown()
            }
            if (wake.isHeld) wake.release()
        }
    }

    private suspend fun measure(engine: TextToSpeech, id: String, text: String): JSONObject {
        val firstPcm = AtomicLong()
        val playbackCallback = AtomicLong()
        val finished = CompletableDeferred<Long>()
        val listener = object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                if (utteranceId == id) playbackCallback.compareAndSet(0, SystemClock.elapsedRealtimeNanos())
            }

            override fun onAudioAvailable(utteranceId: String?, audio: ByteArray) {
                if (utteranceId == id && audio.isNotEmpty()) {
                    firstPcm.compareAndSet(0, SystemClock.elapsedRealtimeNanos())
                }
            }

            override fun onDone(utteranceId: String?) {
                if (utteranceId == id) finished.complete(SystemClock.elapsedRealtimeNanos())
            }

            @Deprecated("Required by UtteranceProgressListener")
            override fun onError(utteranceId: String?) = onError(utteranceId, TextToSpeech.ERROR)

            override fun onError(utteranceId: String?, errorCode: Int) {
                if (utteranceId == id) {
                    finished.completeExceptionally(IllegalStateException("Android TTS failed: $errorCode"))
                }
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                if (utteranceId == id) {
                    finished.completeExceptionally(IllegalStateException("Android TTS stopped during the benchmark"))
                }
            }
        }
        check(engine.setOnUtteranceProgressListener(listener) == TextToSpeech.SUCCESS)
        val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 0f) }
        val enqueued = SystemClock.elapsedRealtimeNanos()
        check(engine.speak(text, TextToSpeech.QUEUE_FLUSH, params, id) == TextToSpeech.SUCCESS)
        val end = withTimeout(25_000) { finished.await() }
        val pcm = firstPcm.get()
        val callback = playbackCallback.get()
        check(pcm in enqueued..end && callback in enqueued..end)
        return JSONObject()
            .put("first_enqueue_ms", 0)
            .put("first_pcm_ms", (pcm - enqueued) / 1_000_000.0)
            .put("engine_on_start_ms", (callback - enqueued) / 1_000_000.0)
            .put("engine_on_done_ms", (end - enqueued) / 1_000_000.0)
    }

    private companion object {
        const val FIXED_REPLY = "こんにちは。赤い丸が見えます。" +
            "右側には青い四角があります。背景は白く、二つの図形は横に並んでいます。"
    }
}
