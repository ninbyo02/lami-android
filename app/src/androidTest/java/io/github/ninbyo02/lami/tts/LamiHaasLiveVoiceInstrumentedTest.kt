package io.github.ninbyo02.lami.tts

import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.asr.platform.haas.LamiHaasAsr
import io.github.ninbyo02.lami.ui.screens.home.ChatLiveSpeechRecognizer
import io.github.ninbyo02.lami.ui.screens.home.ChatLiveSpeechResult
import io.github.ninbyo02.lami.ui.screens.home.HaasLiveSpeechRecognition
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Supplies a known utterance through the emulator microphone while LAMI owns AudioRecord. */
class LamiHaasLiveVoiceInstrumentedTest {
    @Test fun stagedPcmReturnsHaasTranscript() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("haasFileEmulator") == "true")
        val context = instrumentation.targetContext
        val fixture = context.filesDir.resolve("haas-test-input.pcm").readBytes()
        val samples = ShortArray(fixture.size / 2)
        ByteBuffer.wrap(fixture).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
        LamiHaasAsr(context).use { engine ->
            engine.prepare()
            val started = SystemClock.elapsedRealtime()
            val text = engine.transcribe(samples)
            check("カレー" in text && "スパイス" in text && "野菜" in text) { text }
            instrumentation.sendStatus(0, Bundle().apply {
                putString("haas_pcm_transcript", text)
                putLong("haas_pcm_to_result_ms", SystemClock.elapsedRealtime() - started)
            })
        }
    }

    @Test fun liveMicrophoneReturnsHaasTranscript() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("haasLiveEmulator") == "true")
        val context = instrumentation.targetContext
        check(LamiHaasAsr.installed(context))
        val foreground = QwenBenchmarkForeground.launch(context)
        try {
            HaasLiveSpeechRecognition(context).use { haas ->
                var speechEnd = 0L
                val result = withTimeout(100_000) {
                    ChatLiveSpeechRecognizer.recognizeWithComparison(
                        context = context,
                        onListening = { Log.i("LamiHaasMicTest", "microphone_ready") },
                        onSpeechStart = { Log.i("LamiHaasMicTest", "speech_detected") },
                        onSpeechEnd = { speechEnd = SystemClock.elapsedRealtime() },
                        onPartialTranscript = {},
                        audioFeedback = null,
                        comparison = null,
                        localRecognition = haas,
                        mayCompare = { false },
                    )
                }
                check(result is ChatLiveSpeechResult.Recognized) { "Haas microphone result: $result" }
                check("カレー" in result.text && "スパイス" in result.text && "野菜" in result.text) { result.text }
                check(speechEnd > 0)
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("haas_live_transcript", result.text)
                    putLong("haas_finalize_to_result_ms", SystemClock.elapsedRealtime() - speechEnd)
                })
            }
        } finally {
            foreground.close()
        }
    }
}
