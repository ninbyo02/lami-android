package io.github.ninbyo02.lami.assistant

import android.content.Intent
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.github.ninbyo02.lami.MainActivity
import io.github.ninbyo02.lami.db.ChatDatabase
import io.github.ninbyo02.lami.geniex.GenieXModel
import io.github.ninbyo02.lami.ui.components.InferenceTarget
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.ui.screens.settings.resolvedSettingsDataStoreNameForTesting
import io.github.ninbyo02.lami.tts.QwenBenchmarkForeground
import io.github.ninbyo02.lami.util.ChatLiveVoiceRecorder
import kotlinx.coroutines.flow.first
import io.github.ninbyo02.lami.ui.screens.home.ChatLiveSpeechRecognizer
import io.github.ninbyo02.lami.ui.screens.home.ChatLiveSpeechResult
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Audible synthetic Japanese -> real phone microphone -> recognizer callbacks. */
class AssistantMicrophoneRecognitionInstrumentedTest {
    @Test(timeout = 360_000)
    fun comparesMicrophoneCallbacksWithPartialResultsEnabled() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("assistantMicrophoneAudit") == "true")
        val context = instrumentation.targetContext
        val human = args.getString("assistantMicrophoneHuman") == "true"
        val captureFirst = human && args.getString("assistantMicrophoneCaptureFirst") == "true"
        val production = human && args.getString("assistantMicrophoneProduction") == "true"
        val home = human && args.getString("assistantMicrophoneHome") == "true"
        val autoSubmit = home && args.getString("assistantMicrophoneAutoSubmit") == "true"
        if (autoSubmit) {
            check(resolvedSettingsDataStoreNameForTesting().startsWith("ollama_settings_android_test_run_"))
            val model = GenieXModel.fromJson(JSONObject(context.filesDir
                .resolve("diagnostics/assistant-autosend/model-selection.json").readText()))
            check(model.modelFile.isFile && model.modelFile.canRead())
            val settings = SettingsPreferences(context)
            settings.saveSharedGenieXModel(model.path, model)
            settings.saveInferenceTarget(InferenceTarget.LOCAL)
            check(settings.localModelRoutingSettingsFlow.first().genieX.hasSelection)
            instrumentation.sendStatus(0, Bundle().apply {
                putString("assistant_auto_submit_model_prepared", model.displayName)
            })
        }
        val clearDraftHash = args.getString("assistantClearKnownTestDraftSha256")
        if (home && clearDraftHash != null) {
            require(clearDraftHash.matches(Regex("[0-9a-f]{64}")))
            withContext(Dispatchers.Main.immediate) {
                context.startActivity(Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }
            delay(1_000)
            withContext(Dispatchers.IO) {
                fun clearKnownTestOutput(node: AccessibilityNodeInfo?) {
                    if (node == null) return
                    val text = node.text?.toString().orEmpty()
                    val hash = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
                        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
                    if (node.isEditable && text.isNotEmpty() && hash == clearDraftHash) {
                        check(node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,
                            Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "") }))
                    }
                    for (index in 0 until node.childCount) clearKnownTestOutput(node.getChild(index))
                }
                clearKnownTestOutput(instrumentation.uiAutomation.rootInActiveWindow)
            }
        }
        val foreground = QwenBenchmarkForeground.launch(context)
        val audio = context.getSystemService(AudioManager::class.java)
        val source = if (human) byteArrayOf() else
            context.filesDir.resolve("diagnostics/assistant-asr-20261127/02-science.pcm").readBytes()
        val rows = JSONArray()
        val report = JSONObject().put("scope", if (human) "Human speech; real microphone; no recorded audio file" else
            "Synthetic known Japanese spoken through builtin speaker; real microphone; no recorded audio file")
            .put("media_volume", audio.getStreamVolume(AudioManager.STREAM_MUSIC))
            .put("microphone_muted", audio.isMicrophoneMute).put("cases", rows)
        var captured: File? = null
        try {
            withContext(Dispatchers.Main.immediate) {
                var prompt: TextView? = null
                if (human) {
                    val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .single { it.javaClass.name == QwenBenchmarkForeground.ACTIVITY }
                    val start = CompletableDeferred<Unit>()
                    prompt = TextView(activity).apply {
                        textSize = 25f; gravity = Gravity.CENTER; setTextColor(Color.BLACK)
                        text = "音声入力の確認\n\nボタンを押すと3秒後に開始します。\n\nこんにちは、音声入力のテストです\nと話してください。"
                    }
                    val button = Button(activity).apply {
                        text = "準備できました・話す"
                        setOnClickListener { isEnabled = false; start.complete(Unit) }
                    }
                    activity.setContentView(LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                        setPadding(32, 48, 32, 48); setBackgroundColor(Color.WHITE)
                        addView(prompt, LinearLayout.LayoutParams(-1, 0, 1f))
                        addView(button, LinearLayout.LayoutParams(-1, -2))
                    })
                    instrumentation.sendStatus(0, Bundle().apply { putString("assistant_microphone_waiting_for_tap", "true") })
                    check(withTimeoutOrNull(120_000) { start.await(); true } == true) { "Start button was not tapped" }
                    for (seconds in 3 downTo 1) {
                        prompt.text = "あと${seconds}秒で開始します\n\nこんにちは、音声入力のテストです"
                        delay(1_000)
                    }
                    prompt.text = "マイクを準備しています…"
                }
                if (home) {
                    data class AuditMessage(val id: Int, val chat: Int, val text: String, val mine: Boolean, val status: String)
                    val database = if (autoSubmit) ChatDatabase.getDatabase(context) else null
                    val baseline = if (database != null) withContext(Dispatchers.IO) {
                        database.openHelper.readableDatabase.query("SELECT COALESCE(MAX(messageID), 0) FROM chat_table")
                            .use { check(it.moveToFirst()); it.getInt(0) }
                    } else 0
                    suspend fun newMessages(): List<AuditMessage> = withContext(Dispatchers.IO) {
                        checkNotNull(database).openHelper.readableDatabase.query(
                            "SELECT messageID, chatId, message, isSendbyMe, status FROM chat_table WHERE messageID > ? ORDER BY messageID",
                            arrayOf(baseline),
                        ).use { cursor ->
                            buildList {
                                while (cursor.moveToNext()) add(AuditMessage(cursor.getInt(0), cursor.getInt(1),
                                    cursor.getString(2), cursor.getInt(3) != 0, cursor.getString(4)))
                            }
                        }
                    }
                    val before = IntegratedAssistantRequests.state.value.latestId
                    if (autoSubmit) {
                        check(AssistantSystemSettings.isSelected(context))
                        withContext(Dispatchers.IO) {
                            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand("input keyevent 219"))
                                .use { it.readBytes() }
                        }
                    } else {
                        // Dictation diagnostics opt out explicitly; production OS-assist invocations now send by default.
                        context.startActivity(Intent(Intent.ACTION_ASSIST).setPackage(context.packageName)
                            .putExtra(EXTRA_ASSISTANT_AUTO_SUBMIT, false).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                    val request = withTimeoutOrNull(15_000) {
                        IntegratedAssistantRequests.state.first { it.latestId > before && it.active != null }
                    } ?: error("The system assistant key did not start capture")
                    check((request.active ?: request.pending)?.autoSubmit == autoSubmit)
                    val events = JSONArray()
                    val began = SystemClock.elapsedRealtime()
                    val statuses = launch {
                        IntegratedAssistantRequests.state.collect { state ->
                            if (state.latestId == request.latestId) events.put(JSONObject()
                                .put("ms", SystemClock.elapsedRealtime() - began)
                                .put("status", state.status ?: JSONObject.NULL)
                                .put("active", state.isBusy).put("cancelled", state.latestRequestCancelled))
                        }
                    }
                    val ended = withTimeoutOrNull(30_000) {
                        IntegratedAssistantRequests.state.first { it.latestId == request.latestId && !it.isBusy }
                    }
                    delay(800)
                    fun editableTexts(node: AccessibilityNodeInfo?): List<String> {
                        if (node == null) return emptyList()
                        val own = if (node.isEditable) listOfNotNull(node.text?.toString()) else emptyList()
                        return own + (0 until node.childCount).flatMap { editableTexts(node.getChild(it)) }
                    }
                    val drafts = withContext(Dispatchers.IO) { editableTexts(instrumentation.uiAutomation.rootInActiveWindow) }
                    val row = JSONObject().put("actual_home", true).put("system_assist_key", if (autoSubmit) 219 else JSONObject.NULL)
                        .put("auto_submit", autoSubmit)
                        .put("main_resumed_after_recognition", ActivityLifecycleMonitorRegistry.getInstance()
                            .getActivitiesInStage(Stage.RESUMED).any { it is MainActivity })
                        .put("events", events).put("drafts", JSONArray(drafts))
                        .put("completed", ended != null).put("cancelled", ended?.latestRequestCancelled ?: true)
                    rows.put(row)
                    if (autoSubmit) {
                        instrumentation.sendStatus(0, Bundle().apply { putString("assistant_auto_submit_stage", "recognition_completed") })
                        val sent = withTimeoutOrNull(15_000) {
                            var found: AuditMessage? = null
                            while (found == null) { found = newMessages().firstOrNull { it.mine }; if (found == null) delay(100) }
                            found
                        }
                        row.put("user_message_saved", sent != null)
                        row.put("main_resumed_at_send_check", ActivityLifecycleMonitorRegistry.getInstance()
                            .getActivitiesInStage(Stage.RESUMED).any { it is MainActivity })
                        instrumentation.sendStatus(0, Bundle().apply { putString("assistant_auto_submit_stage",
                            if (sent != null) "user_message_saved" else "user_message_not_saved") })
                        if (sent != null) {
                            fun normalize(text: String) = text.replace(Regex("[\\s、。，．!！?？]"), "")
                            row.put("sent_control_exact", normalize(sent.text) == "こんにちは音声入力のテストです")
                            val reply = withTimeoutOrNull(120_000) {
                                var found: AuditMessage? = null
                                while (found == null) {
                                    found = newMessages().firstOrNull { !it.mine && it.chat == sent.chat &&
                                        it.status in listOf("COMPLETED", "FAILED", "CANCELLED") }
                                    if (found == null) delay(250)
                                }
                                found
                            }
                            row.put("assistant_status", reply?.status ?: "timeout")
                                .put("assistant_output_characters", reply?.text?.length ?: 0)
                                .put("sent_message_count", newMessages().count { it.mine })
                        }
                    }
                    statuses.cancel()
                    instrumentation.sendStatus(0, Bundle().apply { putString("assistant_microphone_case", row.toString()) })
                    check(ended != null && !ended.latestRequestCancelled && if (autoSubmit)
                        row.optBoolean("sent_control_exact") && row.optInt("sent_message_count") == 1 &&
                            row.optString("assistant_status") == "COMPLETED" && row.optInt("assistant_output_characters") > 0
                        else drafts.any { "音声入力" in it }) {
                        "Spoken test sentence was not delivered to the actual composer: $row"
                    }
                    return@withContext
                }
                if (production) {
                    val events = JSONArray()
                    val began = SystemClock.elapsedRealtime()
                    fun mark(kind: String, text: String? = null) {
                        events.put(JSONObject().put("ms", SystemClock.elapsedRealtime() - began).put("event", kind)
                            .also { if (text != null) it.put("text", text) })
                    }
                    val result = ChatLiveSpeechRecognizer.recognize(context,
                        onListening = { prompt?.text = "いま話してください\n\nこんにちは、音声入力のテストです"; mark("ready") },
                        onSpeechStart = { mark("speech-start") },
                        onSpeechEnd = { mark("speech-end") },
                        onPartialTranscript = { text -> prompt?.text = "聞き取り中…\n\n$text"; mark("partial", text) })
                    val row = JSONObject().put("production_helper", true).put("events", events)
                    if (result is ChatLiveSpeechResult.Recognized) row.put("text", result.text)
                    else row.put("error", result.toString())
                    rows.put(row)
                    prompt?.text = "確認終了\n\n${row.optString("text", row.optString("error"))}"
                    instrumentation.sendStatus(0, Bundle().apply { putString("assistant_microphone_case", row.toString()) })
                    delay(8_000)
                    return@withContext
                }
                if (captureFirst) {
                    val release = CompletableDeferred<Boolean>()
                    val wave = ChatLiveVoiceRecorder.recordUntil(release, onRecordingStarted = {
                        withContext(Dispatchers.Main.immediate) {
                            prompt?.text = "いま話してください（8秒間）\n\nこんにちは、音声入力のテストです"
                        }
                        launch { delay(8_000); release.complete(true) }
                    }) ?: error("No PCM captured")
                    val pcm = wave.copyOfRange(44, wave.size)
                    val samples = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    var peak = 0
                    var energy = 0.0
                    var nonzero = 0
                    while (samples.hasRemaining()) {
                        val value = samples.get().toInt()
                        peak = maxOf(peak, kotlin.math.abs(value)); energy += value.toDouble() * value
                        if (value != 0) nonzero++
                    }
                    report.put("app_microphone_pcm", JSONObject().put("samples", pcm.size / 2)
                        .put("peak", peak).put("rms", kotlin.math.sqrt(energy / (pcm.size / 2)))
                        .put("nonzero_samples", nonzero))
                    captured = File.createTempFile("assistant-asr-human-", ".pcm", context.cacheDir).also { it.writeBytes(pcm) }
                    prompt?.text = "音声を端末内で認識しています…"
                }
                for (partial in if (human) listOf(true) else listOf(false, true)) {
                    val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                    val ready = CompletableDeferred<Unit>()
                    val done = CompletableDeferred<JSONObject>()
                    val events = JSONArray()
                    val segments = mutableListOf<String>()
                    val began = SystemClock.elapsedRealtime()
                    var rmsCount = 0
                    var minRms = Float.POSITIVE_INFINITY
                    var maxRms = Float.NEGATIVE_INFINITY
                    var track: AudioTrack? = null
                    var descriptor: ParcelFileDescriptor? = null
                    fun mark(kind: String, text: String? = null) {
                        events.put(JSONObject().put("ms", SystemClock.elapsedRealtime() - began).put("event", kind)
                            .also { if (text != null) it.put("text", text) })
                    }
                    fun words(bundle: Bundle?) = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    try {
                        recognizer.setRecognitionListener(object : RecognitionListener {
                            override fun onReadyForSpeech(p: Bundle?) {
                                mark("ready"); ready.complete(Unit)
                                if (human && !captureFirst) {
                                    prompt?.text = "いま話してください\n\nこんにちは、音声入力のテストです"
                                    instrumentation.sendStatus(0, Bundle().apply { putString("assistant_microphone_listening", "true") })
                                }
                            }
                            override fun onBeginningOfSpeech() = mark("speech-start")
                            override fun onEndOfSpeech() = mark("speech-end")
                            override fun onRmsChanged(rms: Float) { rmsCount++; minRms = minOf(minRms, rms); maxRms = maxOf(maxRms, rms) }
                            override fun onBufferReceived(buffer: ByteArray?) = Unit
                            override fun onEvent(type: Int, p: Bundle?) = Unit
                            override fun onPartialResults(p: Bundle?) {
                                val text = words(p).firstOrNull().orEmpty()
                                mark("partial", text)
                                if (human && text.isNotBlank()) prompt?.text = "聞き取っています…\n\n$text"
                            }
                            override fun onSegmentResults(p: Bundle) {
                                words(p).firstOrNull()?.let(segments::add); mark("segment", words(p).firstOrNull().orEmpty())
                            }
                            override fun onEndOfSegmentedSession() { mark("segmented-end"); done.complete(JSONObject().put("text", segments.joinToString(""))) }
                            override fun onResults(p: Bundle?) {
                                mark("results", words(p).firstOrNull().orEmpty()); done.complete(JSONObject().put("text", words(p).firstOrNull().orEmpty()))
                            }
                            override fun onError(error: Int) { mark("error-$error"); done.complete(JSONObject().put("error", error)) }
                        })
                        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ja-JP")
                            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, partial)
                        if (captureFirst) {
                            descriptor = ParcelFileDescriptor.open(checkNotNull(captured), ParcelFileDescriptor.MODE_READ_ONLY)
                            intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, descriptor)
                                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16_000)
                                .putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
                        }
                        recognizer.startListening(intent)
                        val readyForSpeech = withTimeoutOrNull(8_000) { ready.await() } != null
                        if (readyForSpeech && !done.isCompleted && !human) {
                            mark("play-synthetic-control")
                            val speaker = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).first { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                            track = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                                .setAudioFormat(AudioFormat.Builder().setSampleRate(16_000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(source.size).build()
                            check(track.setPreferredDevice(speaker))
                            check(track.write(source, 0, source.size) == source.size)
                            track.play()
                            delay(source.size * 1_000L / 32_000 + 100)
                            track.stop(); track.release(); track = null
                        }
                        var result = withTimeoutOrNull(if (human) 18_000L else 4_000L) { done.await() }
                        if (result == null) {
                            mark("explicit-stop-listening"); recognizer.stopListening()
                            result = withTimeoutOrNull(8_000) { done.await() }
                        }
                        val row = (result ?: JSONObject().put("timeout", true)).put("partial_requested", partial)
                            .put("events", events).put("rms_count", rmsCount)
                            .put("rms_min", if (rmsCount > 0) minRms.toDouble() else JSONObject.NULL)
                            .put("rms_max", if (rmsCount > 0) maxRms.toDouble() else JSONObject.NULL)
                        rows.put(row)
                        instrumentation.sendStatus(0, Bundle().apply { putString("assistant_microphone_case", row.toString()) })
                        if (human) {
                            prompt?.text = "確認終了\n\n" + when {
                                row.optString("text").isNotBlank() -> row.getString("text")
                                row.has("error") -> "認識結果なし（${row.getInt("error")}）"
                                else -> "確定結果なし"
                            }
                            delay(8_000)
                        }
                    } finally {
                        runCatching { track?.stop() }; track?.release()
                        recognizer.cancel(); recognizer.destroy()
                        descriptor?.close()
                    }
                    delay(1_500)
                }
            }
        } finally {
            captured?.delete()
            foreground.close()
            instrumentation.sendStatus(0, Bundle().apply { putString("assistant_microphone_audit", report.toString()) })
        }
    }
}
