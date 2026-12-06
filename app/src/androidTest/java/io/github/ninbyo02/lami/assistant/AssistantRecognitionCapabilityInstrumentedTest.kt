package io.github.ninbyo02.lami.assistant

import android.app.AppOpsManager
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.tts.QwenBenchmarkForeground
import io.github.ninbyo02.lami.ui.screens.home.ChatLiveSpeechTranscript
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in recognizer support and prerecorded Japanese controls; no app message is sent. */
class AssistantRecognitionCapabilityInstrumentedTest {
    @Test(timeout = 240_000)
    fun reportsJapaneseSupportAndFileResults() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("assistantRecognitionAudit") == "true")
        val context = instrumentation.targetContext
        val formatting = args.getString("assistantRecognitionFormatting")
        require(formatting == null || formatting in listOf(RecognizerIntent.FORMATTING_OPTIMIZE_LATENCY,
            RecognizerIntent.FORMATTING_OPTIMIZE_QUALITY))
        val providers = JSONArray()
        val audio = context.getSystemService(AudioManager::class.java)
        val report = JSONObject().put("on_device_available", SpeechRecognizer.isOnDeviceRecognitionAvailable(context))
            .put("recognition_available", SpeechRecognizer.isRecognitionAvailable(context))
            .put("microphone_muted", audio.isMicrophoneMute).put("audio_mode", audio.mode)
            .put("input_devices", JSONArray(audio.getDevices(AudioManager.GET_DEVICES_INPUTS).map {
                JSONObject().put("id", it.id).put("type", it.type).put("name", it.productName.toString())
            })).put("providers", providers).put("requested_formatting", formatting ?: JSONObject.NULL)
        val directory = args.getString("assistantRecognitionFiles")?.let { relative ->
            val files = context.filesDir.resolve(relative).canonicalFile
            require(files.path.startsWith(context.filesDir.canonicalPath + "/diagnostics/assistant-asr-"))
            check(context.getSystemService(AppOpsManager::class.java).unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_RECORD_AUDIO, Process.myUid(), context.packageName) == AppOpsManager.MODE_IGNORED)
            files
        }
        fun request() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ja-JP")
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            .apply {
                if (formatting != null) {
                    putExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING, formatting)
                    putExtra(RecognizerIntent.EXTRA_HIDE_PARTIAL_TRAILING_PUNCTUATION, true)
                }
            }
        val foreground = QwenBenchmarkForeground.launch(context)
        try {
            withContext(Dispatchers.Main.immediate) {
                for (provider in listOf("on-device", "configured-default")) {
                    if (args.getString("assistantRecognitionProvider")?.let { it != provider } == true) continue
                    fun create() = if (provider == "on-device") SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                        else SpeechRecognizer.createSpeechRecognizer(context)
                    val row = JSONObject().put("provider", provider).put("files", JSONArray())
                    providers.put(row)
                    val support = CompletableDeferred<JSONObject>()
                    val checker = create()
                    try {
                        checker.setRecognitionListener(object : RecognitionListener {
                            override fun onReadyForSpeech(p: Bundle?) = Unit
                            override fun onBeginningOfSpeech() = Unit
                            override fun onEndOfSpeech() = Unit
                            override fun onError(error: Int) = Unit
                            override fun onResults(p: Bundle?) = Unit
                            override fun onPartialResults(p: Bundle?) = Unit
                            override fun onRmsChanged(rms: Float) = Unit
                            override fun onBufferReceived(buffer: ByteArray?) = Unit
                            override fun onEvent(type: Int, p: Bundle?) = Unit
                        })
                        checker.checkRecognitionSupport(request(), context.mainExecutor, object : RecognitionSupportCallback {
                            override fun onSupportResult(value: RecognitionSupport) {
                                support.complete(JSONObject().put("installed", JSONArray(value.installedOnDeviceLanguages))
                                    .put("pending", JSONArray(value.pendingOnDeviceLanguages))
                                    .put("downloadable", JSONArray(value.supportedOnDeviceLanguages))
                                    .put("online", JSONArray(value.onlineLanguages)))
                            }
                            override fun onError(error: Int) { support.complete(JSONObject().put("error", error)) }
                        })
                        row.put("support", withTimeoutOrNull(8_000) { support.await() } ?: JSONObject().put("timeout", true))
                    } finally { checker.destroy() }
                    instrumentation.sendStatus(0, Bundle().apply { putString("assistant_recognition_support", row.toString()) })
                    delay(1_500)
                    for (file in directory?.listFiles().orEmpty().filter { it.extension == "pcm" }.sortedBy { it.name }) {
                        val modes = when (args.getString("assistantRecognitionModes")) {
                            "normal" -> listOf(false)
                            "segmented" -> listOf(true)
                            else -> listOf(false, true)
                        }
                        for (segmented in modes) {
                            val recognizer = create()
                            val done = CompletableDeferred<JSONObject>()
                            val events = JSONArray()
                            val segments = mutableListOf<String>()
                            val transcript = ChatLiveSpeechTranscript()
                            val began = SystemClock.elapsedRealtime()
                            val paced = args.getString("assistantRecognitionPaced") == "true"
                            val pipe = if (paced) ParcelFileDescriptor.createPipe() else null
                            val source = pipe?.get(0) ?: ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                            val feeder = if (pipe != null) launch(Dispatchers.IO) {
                                ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { output ->
                                    file.inputStream().use { input ->
                                        val block = ByteArray(640)
                                        while (true) {
                                            val count = input.read(block)
                                            if (count < 0) break
                                            output.write(block, 0, count)
                                            delay(20)
                                        }
                                    }
                                }
                            } else null
                            fun words(p: Bundle?) = p?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                            fun mark(kind: String, text: String? = null) {
                                events.put(JSONObject().put("ms", SystemClock.elapsedRealtime() - began).put("event", kind)
                                    .also { if (text != null) it.put("text", text) })
                            }
                            try {
                                recognizer.setRecognitionListener(object : RecognitionListener {
                                    override fun onReadyForSpeech(p: Bundle?) = mark("ready")
                                    override fun onBeginningOfSpeech() = mark("speech-start")
                                    override fun onEndOfSpeech() = mark("speech-end")
                                    override fun onResults(p: Bundle?) {
                                        mark("results", words(p).firstOrNull().orEmpty())
                                        done.complete(JSONObject().put("text", words(p).firstOrNull().orEmpty())
                                            .put("app_text", transcript.finish(words(p)) ?: JSONObject.NULL))
                                    }
                                    override fun onPartialResults(p: Bundle?) {
                                        transcript.update(words(p)); mark("partial", words(p).firstOrNull().orEmpty())
                                    }
                                    override fun onSegmentResults(p: Bundle) {
                                        transcript.commit(words(p))
                                        words(p).firstOrNull()?.let(segments::add)
                                        mark("segment", words(p).firstOrNull().orEmpty())
                                    }
                                    override fun onEndOfSegmentedSession() {
                                        mark("segmented-end"); done.complete(JSONObject().put("text", segments.joinToString(""))
                                            .put("app_text", transcript.finish(null) ?: JSONObject.NULL))
                                    }
                                    override fun onError(error: Int) { mark("error-$error"); done.complete(JSONObject().put("error", error)) }
                                    override fun onRmsChanged(rms: Float) = Unit
                                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                                    override fun onEvent(type: Int, p: Bundle?) = Unit
                                })
                                val partial = args.getString("assistantRecognitionPartial") == "true"
                                val intent = request().putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, partial)
                                    .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                                    .putExtra(RecognizerIntent.EXTRA_ENABLE_BIASING_DEVICE_CONTEXT, false)
                                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, source)
                                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16_000)
                                if (segmented) intent.putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
                                recognizer.startListening(intent)
                                val result = withTimeoutOrNull(20_000) { done.await() } ?: JSONObject().put("timeout", true)
                                result.put("file", file.name).put("segmented", segmented).put("paced", paced)
                                    .put("partial_requested", partial).put("events", events)
                                row.getJSONArray("files").put(result)
                                instrumentation.sendStatus(0, Bundle().apply { putString("assistant_recognition_file", result.toString()) })
                            } finally {
                                source.close(); recognizer.cancel(); recognizer.destroy()
                                pipe?.get(1)?.close(); feeder?.cancelAndJoin()
                            }
                            delay(1_500)
                        }
                    }
                }
            }
        } finally {
            foreground.close()
            instrumentation.sendStatus(0, Bundle().apply { putString("assistant_recognition_audit", report.toString()) })
        }
    }
}
