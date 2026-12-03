package io.github.ninbyo02.lami.assistant

import android.media.AudioManager
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.tts.QwenBenchmarkForeground
import io.github.ninbyo02.lami.ui.screens.home.ChatLiveSpeechAudioSource
import io.github.ninbyo02.lami.ui.screens.home.ChatLiveSpeechRecognizer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in real microphone cleanup, including a recognizer that never reads its pipe. */
class AssistantSpeechCancellationInstrumentedTest {
    @Test(timeout = 45_000)
    fun cancellationReleasesMicrophoneEvenUnderBackpressure(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("assistantMicrophoneLifecycle") == "true")
        val context = instrumentation.targetContext
        val foreground = QwenBenchmarkForeground.launch(context)
        val audio = context.getSystemService(AudioManager::class.java)
        val baseline = audio.activeRecordingConfigurations.size
        val report = JSONObject()
        try {
            for (cancel in listOf(false, true)) {
                val source = ChatLiveSpeechAudioSource.open()
                val ready = CompletableDeferred<Unit>()
                val writer = launch { source.stream { ready.complete(Unit) } }
                try {
                    withTimeout(5_000) { ready.await() }
                    delay(1_000) // More than the pipe capacity, with no consumer.
                    val began = SystemClock.elapsedRealtime()
                    withTimeout(2_000) {
                        if (cancel) writer.cancelAndJoin() else { source.endInput(); writer.join() }
                    }
                    report.put(if (cancel) "backpressure_cancel_ms" else "backpressure_eof_ms",
                        SystemClock.elapsedRealtime() - began)
                } finally {
                    source.close()
                    writer.cancelAndJoin()
                }
            }
            delay(150)
            assertEquals("The full pipe must not retain a recording client", baseline, audio.activeRecordingConfigurations.size)
            withContext(Dispatchers.Main.immediate) {
                val listening = CompletableDeferred<Unit>()
                val capture = launch { ChatLiveSpeechRecognizer.recognize(context, onListening = { listening.complete(Unit) }) }
                try {
                    withTimeout(5_000) { listening.await() }
                    delay(350)
                    assertTrue("The helper must still be listening before cancellation", capture.isActive)
                    val began = SystemClock.elapsedRealtime()
                    withTimeout(2_000) { capture.cancelAndJoin() }
                    report.put("recognizer_cancel_ms", SystemClock.elapsedRealtime() - began)
                } finally { capture.cancelAndJoin() }
            }
            delay(150)
            assertEquals("Cancellation must release the app microphone", baseline, audio.activeRecordingConfigurations.size)
            report.put("recording_clients_after", audio.activeRecordingConfigurations.size)
        } finally {
            foreground.close()
            instrumentation.sendStatus(0, Bundle().apply { putString("assistant_speech_cancellation", report.toString()) })
        }
    }
}
