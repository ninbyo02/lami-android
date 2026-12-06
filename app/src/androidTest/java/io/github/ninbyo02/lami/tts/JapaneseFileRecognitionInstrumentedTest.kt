package io.github.ninbyo02.lami.tts

import android.content.Intent
import android.app.AppOpsManager
import android.media.AudioFormat
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in file-only recognition. Host must deny the microphone app-op during this test. */
class JapaneseFileRecognitionInstrumentedTest {
    @Test fun crossChecksPreparedJapanesePcmWithoutMicrophone() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("fileJapaneseAsr") == "true")
        val context = instrumentation.targetContext
        val ops = context.getSystemService(AppOpsManager::class.java)
        check(ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_RECORD_AUDIO, Process.myUid(), context.packageName) == AppOpsManager.MODE_IGNORED) {
            "File-only recognition requires the microphone app-op to be ignored"
        }
        val directory = context.filesDir.resolve(checkNotNull(args.getString("fileJapaneseAsrDirectory"))).canonicalFile
        require(directory.path.startsWith(context.filesDir.canonicalPath + "/diagnostics/file-asr-"))
        val foreground = QwenBenchmarkForeground.launch(context)
        val rows = JSONArray()
        try {
            withContext(Dispatchers.Main.immediate) {
                check(SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) { "On-device recognition unavailable" }
                for (file in directory.listFiles().orEmpty().filter { it.extension == "pcm" }.sortedBy { it.name }) {
                    val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                    val result = CompletableDeferred<JSONObject>()
                    val segments = mutableListOf<String>()
                    val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                    try {
                        fun words(bundle: Bundle?): List<String> = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        recognizer.setRecognitionListener(object : RecognitionListener {
                            override fun onReadyForSpeech(params: Bundle?) = Unit
                            override fun onBeginningOfSpeech() = Unit
                            override fun onEndOfSpeech() = Unit
                            override fun onRmsChanged(rmsdB: Float) = Unit
                            override fun onBufferReceived(buffer: ByteArray?) = Unit
                            override fun onPartialResults(partialResults: Bundle?) = Unit
                            override fun onEvent(eventType: Int, params: Bundle?) = Unit
                            override fun onResults(results: Bundle?) {
                                result.complete(JSONObject().put("text", words(results).firstOrNull().orEmpty())
                                    .put("alternatives", JSONArray(words(results))))
                            }
                            override fun onSegmentResults(segmentResults: Bundle) {
                                words(segmentResults).firstOrNull()?.let(segments::add)
                            }
                            override fun onEndOfSegmentedSession() {
                                result.complete(JSONObject().put("text", segments.joinToString("")))
                            }
                            override fun onError(error: Int) { result.complete(JSONObject().put("error", error)) }
                        })
                        val request = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ja-JP")
                            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                            .putExtra(RecognizerIntent.EXTRA_ENABLE_BIASING_DEVICE_CONTEXT, false)
                            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, descriptor)
                            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16_000)
                            .putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
                        recognizer.startListening(request)
                        val row = withTimeoutOrNull(25_000) { result.await() } ?: JSONObject().put("timeout", true)
                        row.put("id", file.nameWithoutExtension);rows.put(row)
                        instrumentation.sendStatus(0, Bundle().apply { putString("file_asr_progress", row.toString()) })
                    } finally {
                        descriptor.close()
                        recognizer.cancel()
                        recognizer.destroy()
                    }
                    // Let the on-device service release its previous session
                    // before another client binds; otherwise it returns busy/disconnected.
                    delay(1_500)
                }
            }
        } finally { foreground.close() }
        val report = JSONObject().put("scope", "On-device Japanese recognizer; prerecorded16kHzPCM; microphone app-op denied by host; no word hints")
            .put("cases", rows).put("directory", directory.path)
        directory.resolve("report.json").writeText(report.toString(2))
        instrumentation.sendStatus(0, Bundle().apply { putString("file_japanese_asr", report.toString()) })
    }
}
