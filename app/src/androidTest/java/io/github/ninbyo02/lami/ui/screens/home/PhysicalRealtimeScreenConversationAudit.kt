package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.app.Instrumentation
import android.app.UiAutomation
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.NoiseSuppressor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.Button
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import io.github.ninbyo02.lami.asr.foundation.audio.Pcm16Frame
import io.github.ninbyo02.lami.asr.foundation.vad.VadEvent
import io.github.ninbyo02.lami.MainActivity
import io.github.ninbyo02.lami.asr.platform.haas.LamiHaasAsr
import io.github.ninbyo02.lami.assistant.WakeWordStandby
import io.github.ninbyo02.lami.db.AppDatabase
import io.github.ninbyo02.lami.db.ChatDatabase
import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.entity.MessageStatus
import io.github.ninbyo02.lami.geniex.GenieXModel
import io.github.ninbyo02.lami.tts.resolveVoiceAuditionModel
import io.github.ninbyo02.lami.ui.common.LocalAppSnackbarHostState
import io.github.ninbyo02.lami.ui.components.InferenceTarget
import io.github.ninbyo02.lami.ui.theme.OllamaTheme
import io.github.ninbyo02.lami.viewmodels.OllamaViewModel
import io.github.ninbyo02.lami.ui.screens.settings.LiveConversationMicPreference
import io.github.ninbyo02.lami.ui.screens.settings.LiveHaasAsrPreference
import io.github.ninbyo02.lami.ui.screens.settings.LocalModelEngine
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.ui.screens.settings.resolvedSettingsDataStoreNameForTesting
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Hardware audit of the actual model, microphone, MediaProjection, and read-aloud path. */
@RunWith(AndroidJUnit4::class)
class PhysicalRealtimeScreenConversationAudit {
    @get:Rule val microphone: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)

    @Test(timeout = 900_000)
    fun twoForegroundScreenConversationTurnsOnPhysicalDevice() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("physicalRealtimeScreenAudit") == "true")
        val context = instrumentation.targetContext
        check(resolvedSettingsDataStoreNameForTesting().startsWith("ollama_settings_android_test_run_"))
        check(LamiHaasAsr.installed(context)) { "The installed HAAS Japanese ASR bundle is required" }
        val voiceId = args.getString("physicalRealtimeVoice") ?: "irodori-tts:pdd2-hybrid"
        check(resolveVoiceAuditionModel(context, voiceId)?.let { it.unavailableReason == null } == true) { "Selected offline TTS is unavailable" }
        val captureOnly = args.getString("physicalRealtimeCaptureOnly") == "true"
        val localModel = if (args.getString("physicalRealtimeLocalModel") == "true") {
            GenieXModel.fromJson(JSONObject(context.cacheDir.resolve("physical-realtime-screen-audit/model-selection.json").readText())).also {
                check(it.modelFile.canRead() && it.imageInputSupported) { "The selected local vision model is unavailable" }
            }
        } else null
        val modelName = localModel?.displayName ?: run {
            val active = checkNotNull(AppDatabase.getDatabase(context).baseUrlDao().getActive())
            checkNotNull(AppDatabase.getDatabase(context).modelPreferenceDao().getByBaseUrl(active.url)).modelName
        }
        val micPreference = if (args.getString("physicalRealtimePhoneMic") == "true")
            LiveConversationMicPreference.PHONE else LiveConversationMicPreference.AUTO
        stage(instrumentation, "configured", "model" to modelName, "voice" to voiceId, "microphone" to micPreference.name,
            "inference" to if (localModel != null) "local" else "server")
        SettingsPreferences(context).apply {
            if (localModel == null) {
                saveInferenceTarget(InferenceTarget.SERVER)
                saveCodexEnabled(true)
            } else {
                saveSharedGenieXModel(localModel.path, localModel)
                saveLocalModelEngine(LocalModelEngine.GENIEX)
                saveGenieXCompute("gpu")
                saveInferenceTarget(InferenceTarget.LOCAL)
                saveCodexEnabled(false)
            }
            setTtsVoiceModelId(voiceId)
            setTtsEnabled(true)
            setLiveConversationReadAloud(true)
            setLiveConversationEarlyPlayback(true)
            setLiveConversationLatency(true)
            setLiveConversationRequireAddress(false)
            setLiveConversationFollowUp(true)
            setLiveConversationMicPreference(micPreference)
            disableWakeWord()
        }
        LiveHaasAsrPreference(context).setEnabled(true)
        val recordedPcm = args.getString("physicalRealtimeInjectPcm") == "true"
        val recognizedQuestion = args.getString("physicalRealtimeRecognizedQuestion") ?: "この画面を説明して".takeIf { captureOnly }
        check(!recordedPcm || recognizedQuestion == null)
        val acousticFixture = if (args.getString("physicalRealtimePlayOnDevice") == "true" || recordedPcm) {
            val bytes = context.cacheDir.resolve("physical-realtime-screen-audit/question-16k.pcm").readBytes()
            val samples = ShortArray(bytes.size / 2)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
            if (!recordedPcm && args.getString("physicalRealtimeSkipFixturePreflight") != "true") {
                val decoded = LamiHaasAsr(context).use { engine ->
                    withTimeout(60_000) { engine.transcribe(samples) }
                }
                stage(instrumentation, "fixture_recognition", "fixture_text" to decoded)
                check(decoded.contains("画面")) { "The spoken test fixture itself was not recognized: $decoded" }
            }
            samples
        } else null
        val db = ChatDatabase.getDatabase(context)
        val chat = Chat(title = "画面共有実機検証 ${UUID.randomUUID()}").let {
            it.copy(chatId = db.chatDao().insertChat(it).toInt())
        }
        val automation = instrumentation.uiAutomation
        val pcmQueue = if (recordedPcm) Channel<ByteArray>(Channel.UNLIMITED) else null
        val recordedRecognizer = pcmQueue?.let { queue -> HaasLiveSpeechRecognition(context) { RecordedFixtureSource(context, queue) } }
        val recognizedQueue = recognizedQuestion?.let { Channel<String>(Channel.UNLIMITED) }
        val recognitionOverride = recordedRecognizer ?: recognizedQueue?.let { queue ->
            ChatLiveSpeechRecognition { callbacks ->
                callbacks.onListening()
                val question = queue.receive()
                callbacks.audioFeedback.onEchoCancellationReady(true)
                callbacks.onSpeechStart()
                delay(300)
                callbacks.onSpeechEnd()
                ChatLiveSpeechResult.Recognized(question, SystemClock.elapsedRealtime())
            }
        }
        var scenario: ActivityScenario<MainActivity>? = null
        try {
            stage(instrumentation, "test_chat_created", "chat_id" to chat.chatId.toString())
            scenario = ActivityScenario.launch(MainActivity::class.java)
            if (recognitionOverride != null) {
                awaitNode(automation) { it.packageName?.toString() == context.packageName && it.contentDescription?.toString() == "Tools" }
                if (recordedRecognizer != null) {
                    withTimeout(60_000) { recordedRecognizer.prepare() }
                    stage(instrumentation, "recorded_recognizer_prepared")
                }
                scenario.onActivity { activity ->
                    val model = ViewModelProvider(activity)[OllamaViewModel::class.java]
                    activity.setContent {
                        OllamaTheme(dynamicColor = false, darkTheme = false) {
                            val nav = rememberNavController()
                            CompositionLocalProvider(
                                LocalAppSnackbarHostState provides remember { SnackbarHostState() },
                                LocalLiveSpeechRecognition provides recognitionOverride,
                            ) {
                                NavHost(nav, startDestination = "physical-screen-audit") {
                                    composable("physical-screen-audit") { Home(nav, model, chat.chatId) }
                                }
                            }
                        }
                    }
                }
                delay(800)
            } else {
                click(awaitNode(automation) { it.packageName?.toString() == context.packageName && it.contentDescription?.toString() == "チャット一覧" })
                click(awaitNode(automation) { it.packageName?.toString() == context.packageName && it.text?.toString() == chat.title })
            }
            click(awaitNode(automation) { it.packageName?.toString() == context.packageName && it.contentDescription?.toString() == "Tools" })
            click(awaitNode(automation) { it.packageName?.toString() == context.packageName && it.text?.toString() == "画面を見ながらライブ会話" })
            grantScreenSharing(automation)
            val share = withTimeout(35_000) {
                ScreenConversationShare.state.first {
                    check(it.error == null) { "Screen sharing failed: ${it.error}" }
                    it.inPip && it.frameReady
                }
            }
            val id = checkNotNull(share.sessionId)
            stage(instrumentation, "projection_active")
            val audio = context.getSystemService(AudioManager::class.java)

            suspend fun verifyTurn(number: Int, action: String, screenTerms: List<String>): Bitmap {
                val previousMessageId = db.messageDao().getAllMessages(chat.chatId).first().maxOfOrNull { it.messageID } ?: 0
                val switchedAt = SystemClock.elapsedRealtime()
                val component = String(shell(automation, "cmd package resolve-activity --brief -a $action"), Charsets.UTF_8)
                    .lineSequence().map(String::trim).last { it.startsWith("com.android.settings/") }
                val launch = String(shell(automation, "am start -W -f 0x10008000 -a $action"), Charsets.UTF_8)
                check("Status: ok" in launch) { "Unable to start the requested Settings page: $launch" }
                stage(instrumentation, "turn_${number}_screen_launched")
                val node = withTimeoutOrNull(10_000) {
                    awaitNode(automation) {
                        it.packageName?.toString() == "com.android.settings" &&
                            screenTerms.any { term -> it.text?.toString()?.contains(term, ignoreCase = true) == true }
                    }
                }
                val foreground = String(shell(automation, "dumpsys activity activities"), Charsets.UTF_8)
                    .lineSequence().any { "topResumedActivity=" in it && component in it }
                check(foreground) { "The requested Settings page did not become the foreground Activity: $component" }
                stage(instrumentation, "turn_${number}_screen_ui_matched", "accessibility_match" to (node != null).toString())
                delay(1_200)
                val reference = checkNotNull(automation.takeScreenshot())
                val evidence = context.cacheDir.resolve("physical-realtime-screen-audit").apply { mkdirs() }
                referenceFile(evidence, number, reference)
                try {
                    var lastTime = -1L
                    var difference = Double.NaN
                    var latestFrame: ChatLiveCameraFrame? = null
                    val observed = withTimeoutOrNull(30_000) {
                        while (true) {
                            check(ScreenConversationShare.state.value.sessionId == id && ScreenConversationShare.state.value.inPip) {
                                "The screen session stopped while another app was in front"
                            }
                            val now = SystemClock.elapsedRealtime()
                            val frame = ScreenConversationShare.framesAt(id, now, now, 1).lastOrNull()
                            if (frame != null) {
                                latestFrame = frame
                                lastTime = frame.elapsedRealtimeMs
                                val decoded = BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.size)
                                if (decoded != null) {
                                    difference = screenDifference(reference, decoded)
                                    decoded.recycle()
                                    if (lastTime >= switchedAt && difference < 25.0) return@withTimeoutOrNull true
                                }
                            }
                            delay(150)
                        }
                        false
                    }
                    latestFrame?.let { evidence.resolve("turn-${number}-projection.jpg").writeBytes(it.jpeg) }
                    stage(instrumentation, "turn_${number}_frame_checked", "changed_after_switch" to (lastTime >= switchedAt).toString(),
                        "difference" to difference.toString(), "observed" to (observed == true).toString())
                    check(observed == true) { "The actual screen was not reflected in the latest frame: delta=${lastTime - switchedAt} difference=$difference" }
                    if (recognitionOverride != null) {
                        if (number == 1) {
                            verifyPhysicalMicrophone(audio)
                            stage(instrumentation, "physical_microphone_pcm_received")
                        }
                        stage(instrumentation, if (recordedPcm) "turn_${number}_recorded_pcm_ready"
                            else "turn_${number}_recognized_question_ready")
                    } else {
                        val microphoneReady = withTimeoutOrNull(40_000) {
                            while (true) {
                                if (WakeWordStandby.interactiveMicrophoneUsers.value > 0 &&
                                    audio.activeRecordingConfigurations.any {
                                        !it.isClientSilenced && (micPreference != LiveConversationMicPreference.PHONE ||
                                            it.audioDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_MIC)
                                    }
                                ) return@withTimeoutOrNull true
                                delay(100)
                            }
                            false
                        }
                        stage(instrumentation, "turn_${number}_microphone_checked",
                            "audio_mode" to audio.mode.toString(),
                            "interactive_users" to WakeWordStandby.interactiveMicrophoneUsers.value.toString(),
                            "recording_configs" to audio.activeRecordingConfigurations.size.toString(),
                            "recording_devices" to audio.activeRecordingConfigurations.joinToString { it.audioDevice?.type.toString() },
                            "recording_device_ids" to audio.activeRecordingConfigurations.joinToString { it.audioDevice?.id.toString() },
                            "communication_device" to audio.communicationDevice?.type.toString(),
                            "microphone_ready" to (microphoneReady == true).toString())
                        check(microphoneReady == true) { "The live recognition loop did not acquire an unsilenced microphone" }
                        if (micPreference == LiveConversationMicPreference.PHONE) {
                            check(audio.mode == AudioManager.MODE_NORMAL) { "HAAS phone microphone entered call mode" }
                        }
                    }
                    if (captureOnly) {
                        val frame = checkNotNull(latestFrame)
                        return checkNotNull(BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.size))
                    }
                    val speakingAt = SystemClock.elapsedRealtime()
                    stage(instrumentation, "turn_${number}_speak_now")
                    if (recognizedQueue != null) {
                        recognizedQueue.send(checkNotNull(recognizedQuestion))
                    } else if (pcmQueue != null) {
                        val samples = checkNotNull(acousticFixture)
                        val bytes = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                        bytes.asShortBuffer().put(samples)
                        pcmQueue.send(bytes.array())
                    } else if (acousticFixture != null) {
                        val output = playAcousticQuestion(audio, acousticFixture, playbackDeviceType(args))
                        stage(instrumentation, "turn_${number}_speaker_playback_finished", "playback_device" to output.toString())
                    }
                    val asked = withTimeout(100_000) {
                        db.messageDao().getAllMessages(chat.chatId).first { messages ->
                            messages.any { it.messageID > previousMessageId && it.isSendbyMe &&
                                (it.attachmentUriString != null || it.attachmentUriStringsJson != null) }
                        }.first { it.messageID > previousMessageId && it.isSendbyMe &&
                            (it.attachmentUriString != null || it.attachmentUriStringsJson != null) }
                    }
                    stage(instrumentation, "turn_${number}_question_heard",
                        "question" to if (asked.message.contains("画面")) asked.message.take(250) else "",
                        "recognized_characters" to liveSpeechWords(asked.message).length.toString())
                    check(isExpectedScreenRequest(asked.message)) {
                        "Unexpected words in the spoken test question (${liveSpeechWords(asked.message).length} characters)"
                    }
                    val attachmentDifference = decodeLastAttachment(context, asked).let {
                        try { screenDifference(reference, it) } finally { it.recycle() }
                    }
                    stage(instrumentation, "turn_${number}_attachment_checked", "difference" to attachmentDifference.toString())
                    assertTrue("Latest attached image must match the actual foreground screen", attachmentDifference < 25.0)
                    val trace = questionTrace(automation, speakingAt)
                    if (recognizedQuestion == null) {
                        val logs = String(shell(automation, "logcat -d -v brief -s LamiHaas:D"), Charsets.UTF_8)
                        val recognitionTime = Regex("recognition_completed realtime_ms=(\\d+)")
                        check(logs.lineSequence().mapNotNull { recognitionTime.find(it)?.groupValues?.get(1)?.toLongOrNull() }
                            .any { it >= speakingAt }) { "The question did not complete through HAAS" }
                        stage(instrumentation, "turn_${number}_haas_confirmed")
                    }
                    val answer = withTimeout(360_000) {
                        db.messageDao().getAllMessages(chat.chatId).first { messages ->
                            val latest = messages.firstOrNull { !it.isSendbyMe && it.messageID > asked.messageID }
                            if (latest != null && latest.status in setOf(MessageStatus.FAILED, MessageStatus.CANCELLED)) {
                                error("Turn $number failed: ${latest.errorCode} ${latest.message.take(200)}")
                            }
                            latest?.status == MessageStatus.COMPLETED
                        }.first { !it.isSendbyMe && it.messageID > asked.messageID }
                    }
                    stage(instrumentation, "turn_${number}_answered", "question" to asked.message.take(250),
                        "answer" to answer.message.take(600))
                    val actual = decodeLastAttachment(context, asked)
                    assertTrue("The response must describe this screen: ${answer.message.take(300)}",
                        screenTerms.any { answer.message.contains(it, ignoreCase = true) })
                    withTimeout(90_000) {
                        while (!hasCompletedPlayback(automation, trace ?: questionTrace(automation, speakingAt))) delay(200)
                    }
                    val userMessages = db.messageDao().getAllMessages(chat.chatId).first()
                        .count { it.messageID > previousMessageId && it.isSendbyMe }
                    check(userMessages == 1) { "Unexpected microphone turns while reading the reply: $userMessages" }
                    stage(instrumentation, "turn_${number}_speech_played")
                    assertTrue(ScreenConversationShare.state.value.inPip)
                    return actual
                } finally {
                    reference.recycle()
                }
            }

            val first = verifyTurn(1, Settings.ACTION_DISPLAY_SETTINGS,
                listOf("ディスプレイ", "明るさ", "画面表示", "Display", "Brightness"))
            try {
                val second = verifyTurn(2, Settings.ACTION_SOUND_SETTINGS,
                    listOf("音量", "サウンド", "音とバイブ", "着信音", "Sound", "Volume"))
                try {
                    val changed = screenDifference(first, second)
                    stage(instrumentation, "successive_screens_checked", "difference" to changed.toString())
                    assertTrue("Successive screen images must change with the foreground screen", changed > 1.5)
                } finally {
                    second.recycle()
                }
            } finally {
                first.recycle()
            }
            ScreenConversationService.stopAction(context, id).send()
            withTimeout(15_000) {
                ScreenConversationShare.state.first { it.sessionId == null }
                WakeWordStandby.interactiveMicrophoneUsers.first { it == 0 }
            }
            stage(instrumentation, "completed")
        } finally {
            ScreenConversationShare.state.value.sessionId?.let { ScreenConversationShare.stop(context, it) }
            runCatching { scenario?.close() }
            recordedRecognizer?.close()
            pcmQueue?.close()
            recognizedQueue?.close()
            if (args.getString("keepPhysicalAuditChat") != "true") db.chatDao().deleteChat(chat)
        }
    }

    private suspend fun verifyPhysicalMicrophone(audio: AudioManager) {
        var received = false
        ChatLiveSpeechAudioSource.openLocal().use { source ->
            withTimeout(8_000) {
                source.stream(onPcm = { _, count ->
                    if (count > 0 && audio.activeRecordingConfigurations.any { !it.isClientSilenced }) {
                        received = true
                        source.endInput()
                    }
                }, onStarted = {})
            }
        }
        check(received) { "The physical microphone did not return PCM while Settings was foreground" }
    }

    @Test(timeout = 30_000)
    fun sileroDistinguishesTheSpokenQuestionFromLoudNoise() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("physicalRealtimeVadAudit") == "true")
        val context = instrumentation.targetContext
        val speech = context.cacheDir.resolve("physical-realtime-screen-audit/question-16k.pcm").readBytes()
        val random = Random(52)
        val noise = ByteBuffer.allocate(16_000 * 2 * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            repeat(16_000 * 2) { putShort(random.nextInt(-3_000, 3_001).toShort()) }
        }.array()
        fun events(pcm: ByteArray, phoneScreenCapture: Boolean = false): List<Boolean> {
            val input = ByteArray(640 * 10) + pcm + ByteArray(640 * 30)
            return ChatLiveSpeechActivityDetector(vad = HaasLiveVad.open(context, phoneScreenCapture)).use { detector ->
                buildList {
                    for (offset in input.indices step 640) {
                        val frame = input.copyOfRange(offset, minOf(offset + 640, input.size))
                        detector.accept(frame, frame.size)?.let { add(it.speaking) }
                    }
                }
            }
        }
        val noiseEvents = events(noise)
        val speechEvents = events(speech)
        val quietSpeech = speech.copyOf()
        ByteBuffer.wrap(quietSpeech).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().let { samples ->
            for (index in 0 until samples.capacity()) samples.put(index, (samples.get(index) * 0.1).toInt().toShort())
        }
        val quietPhoneEvents = events(quietSpeech, phoneScreenCapture = true)
        stage(instrumentation, "silero_fixture_checked", "noise_events" to noiseEvents.toString(),
            "speech_events" to speechEvents.toString(), "quiet_phone_speech_events" to quietPhoneEvents.toString())
        check(noiseEvents.isEmpty()) { "Non-speech noise triggered speech detection" }
        check(speechEvents.contains(true) && speechEvents.last() == false) { "Recorded Japanese speech was not detected" }
        check(quietPhoneEvents.contains(true) && quietPhoneEvents.last() == false) { "Quiet phone speech was not detected" }
    }

    @Test(timeout = 180_000)
    fun actualMicrophoneRejectsAmbientNoiseAndDetectsExternalSpeech() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("physicalMicrophoneVadAudit") == "true")
        val context = instrumentation.targetContext
        SettingsPreferences(context).disableWakeWord()
        val audio = context.getSystemService(AudioManager::class.java)
        val devicePlayback = args.getString("physicalMicrophonePlayOnDevice") == "true"
        val pipAudit = args.getString("physicalMicrophoneInPip") == "true"
        val engine = if (devicePlayback) LamiHaasAsr(context) else null
        var projectionId: Long? = null
        val captured = if (devicePlayback) ShortArray(16_000 * 16) else null
        val capturedCount = AtomicInteger()
        var playbackFrom = 0
        var playbackTo = 0
        var directDecoded = false
        var directRawDecoded = false
        var directGain = 1.0
        var directCharacters = 0
        var directScreenWord = false
        var directRequestWord = false
        var replayDecoded: Boolean? = null
        val levels = Collections.synchronizedList(mutableListOf<Pair<Long, Double>>())
        val events = Collections.synchronizedList(mutableListOf<Pair<Long, Boolean>>())
        val started = CompletableDeferred<Unit>()
        var captureStartedAt = 0L
        var captureFinishedAt = 0L
        var questionAt = 0L
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                if (pipAudit) {
                    withTimeout(60_000) { checkNotNull(engine).prepare() }
                    projectionId = enterMicrophoneAuditPip(scenario, instrumentation)
                }
                ChatLiveSpeechAudioSource.openLocal { HaasLiveVad.open(context, phoneScreenCapture = pipAudit) }.use { source ->
                    coroutineScope {
                        val capture = launch {
                            source.stream(
                                feedback = ChatLiveSpeechAudioFeedback(
                                    preferredCaptureDevice = audio.getDevices(AudioManager.GET_DEVICES_INPUTS)
                                        .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
                                        .takeIf { pipAudit || args.getString("physicalMicrophonePreferBuiltIn") == "true" },
                                    onSpeechActivity = { activity -> events += SystemClock.elapsedRealtime() to activity.speaking },
                                ),
                                onPcm = { bytes, count ->
                                    var sum = 0.0
                                    var squares = 0.0
                                    val samples = count / 2
                                    val offset = capturedCount.get()
                                    for (index in 0 until samples) {
                                        val sample = ((bytes[index * 2].toInt() and 0xff) or
                                            (bytes[index * 2 + 1].toInt() shl 8)).toShort()
                                        val value = sample.toDouble()
                                        sum += value
                                        squares += value * value
                                        if (captured != null && offset + index < captured.size) {
                                            captured[offset + index] = sample
                                        }
                                    }
                                    if (captured != null) capturedCount.set(minOf(offset + samples, captured.size))
                                    if (samples > 0) levels += SystemClock.elapsedRealtime() to
                                        sqrt((squares / samples - (sum / samples) * (sum / samples)).coerceAtLeast(0.0))
                                },
                            ) { captureStartedAt = SystemClock.elapsedRealtime(); started.complete(Unit) }
                        }
                        withTimeout(8_000) { started.await() }
                        withTimeout(3_000) {
                            while (audio.activeRecordingConfigurations.none { !it.isClientSilenced &&
                                    it.audioDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }) delay(50)
                        }
                        stage(instrumentation, "physical_microphone_noise_baseline", "audio_mode" to audio.mode.toString(),
                            "recording_device_ids" to audio.activeRecordingConfigurations.joinToString { it.audioDevice?.id.toString() })
                        delay(4_000)
                        questionAt = SystemClock.elapsedRealtime()
                        stage(instrumentation, "physical_microphone_speak_now")
                        if (devicePlayback) {
                            val bytes = context.cacheDir.resolve("physical-realtime-screen-audit/question-16k.pcm").readBytes()
                            val fixture = ShortArray(bytes.size / 2)
                            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(fixture)
                            playbackFrom = (capturedCount.get() - 3_200).coerceAtLeast(0)
                            val output = playAcousticQuestion(audio, fixture, playbackDeviceType(args))
                            stage(instrumentation, "physical_microphone_playback_routed", "playback_device" to output.toString())
                            delay(600)
                            playbackTo = capturedCount.get()
                            delay(3_000)
                        } else delay(7_000)
                        source.endInput()
                        withTimeout(3_000) { capture.join() }
                        captureFinishedAt = SystemClock.elapsedRealtime()
                    }
                }
                if (captured != null) {
                    val acousticPcm = captured.copyOfRange(playbackFrom, playbackTo)
                    try {
                        val raw = withTimeout(60_000) { checkNotNull(engine).transcribe(acousticPcm) }
                        directRawDecoded = isExpectedScreenRequest(raw)
                        directGain = normalizeHaasSpeechLevel(acousticPcm)
                        val decoded = if (directRawDecoded || directGain == 1.0) raw
                            else withTimeout(60_000) { checkNotNull(engine).transcribe(acousticPcm) }
                        directDecoded = isExpectedScreenRequest(decoded)
                        directCharacters = liveSpeechWords(decoded).length
                        directScreenWord = decoded.contains("画面")
                        directRequestWord = listOf("説明", "確認", "解説", "教え").any(decoded::contains)
                    } finally { acousticPcm.fill(0) }
                    if (pipAudit && directDecoded) {
                        val queue = Channel<ByteArray>(1)
                        val replay = ByteBuffer.allocate(capturedCount.get() * 2).order(ByteOrder.LITTLE_ENDIAN)
                        replay.asShortBuffer().put(captured, 0, capturedCount.get())
                        try {
                            queue.send(replay.array())
                            HaasLiveSpeechRecognition(context) { RecordedFixtureSource(context, queue) }.use { recognizer ->
                                val result = withTimeout(40_000) { recognizer.recognize(ChatLiveSpeechCallbacks(
                                    onListening = {}, onSpeechStart = {}, onSpeechEnd = {}, onPartialTranscript = {},
                                    audioFeedback = ChatLiveSpeechAudioFeedback(preferredCaptureDevice = audio.getDevices(AudioManager.GET_DEVICES_INPUTS)
                                        .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }),
                                )) }
                                replayDecoded = (result as? ChatLiveSpeechResult.Recognized)?.text?.let(::isExpectedScreenRequest) == true
                            }
                        } finally { queue.close(); replay.array().fill(0) }
                    }
                }
            }
        } finally {
            projectionId?.let { ScreenConversationShare.stop(context.applicationContext, it) }
            engine?.close()
            captured?.fill(0)
        }
        val quiet = levels.filter { it.first < questionAt }.map { it.second }
        val spoken = levels.filter { it.first >= questionAt }.map { it.second }
        check(questionAt > 0 && quiet.isNotEmpty() && spoken.isNotEmpty())
        val noiseStarts = events.count { it.first < questionAt && it.second }
        val spokenStarts = events.count { it.first >= questionAt && it.second }
        stage(instrumentation, "physical_microphone_vad_checked", "quiet_starts" to noiseStarts.toString(),
            "spoken_starts" to spokenStarts.toString(), "quiet_rms_average" to quiet.average().toString(),
            "quiet_rms_max" to quiet.maxOrNull().toString(), "spoken_rms_max" to spoken.maxOrNull().toString(),
            "device_playback" to devicePlayback.toString(), "direct_decode_expected" to directDecoded.toString(),
            "direct_raw_expected" to directRawDecoded.toString(), "direct_gain" to directGain.toString(),
            "direct_decode_characters" to directCharacters.toString(), "pip" to pipAudit.toString(),
            "direct_screen_word" to directScreenWord.toString(), "direct_request_word" to directRequestWord.toString(),
            "capture_samples" to capturedCount.get().toString(), "capture_duration_ms" to (captureFinishedAt - captureStartedAt).toString(),
            "replay_decode_expected" to replayDecoded.toString())
        check(noiseStarts == 0) { "Ambient microphone input began a speech turn: $noiseStarts" }
        check(spokenStarts >= 1 && events.any { it.first >= questionAt && !it.second }) { "The external spoken question was not detected" }
        if (devicePlayback) check(directDecoded) { "HAAS did not recognize the directly recorded acoustic test question" }
        if (pipAudit) check(replayDecoded == true) { "The live HAAS endpoint did not preserve the recorded question" }
    }

    private suspend fun enterMicrophoneAuditPip(
        scenario: ActivityScenario<MainActivity>, instrumentation: Instrumentation,
    ): Long {
        val automation = instrumentation.uiAutomation
        scenario.onActivity { activity ->
            activity.setContent {
                OllamaTheme(dynamicColor = false, darkTheme = false) {
                    var id by remember { mutableStateOf<Long?>(null) }
                    val share by ScreenConversationShare.state.collectAsState()
                    val start = rememberScreenConversationLauncher(true) { session, warmup ->
                        id = session
                        warmup?.close()
                    }
                    LaunchedEffect(id, share.projectionReady) {
                        val session = id ?: return@LaunchedEffect
                        if (share.sessionId == session && share.projectionReady) {
                            check(activity.enterScreenConversationPip(session))
                        }
                    }
                    Button(onClick = start) { Text("実機マイク検証") }
                }
            }
        }
        click(awaitNode(automation) { it.text?.toString() == "実機マイク検証" })
        grantScreenSharing(automation)
        val share = withTimeout(35_000) { ScreenConversationShare.state.first { it.inPip && it.frameReady } }
        val id = checkNotNull(share.sessionId)
        val launch = String(shell(automation, "am start -W -f 0x10008000 -a android.settings.DISPLAY_SETTINGS"), Charsets.UTF_8)
        check("Status: ok" in launch)
        delay(1_200)
        stage(instrumentation, "physical_microphone_pip_ready")
        return id
    }

    @Test(timeout = 240_000)
    fun comparePhysicalMicrophoneCaptureSources() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("physicalMicrophoneSourceAudit") == "true")
        val context = instrumentation.targetContext
        SettingsPreferences(context).disableWakeWord()
        val audio = context.getSystemService(AudioManager::class.java)
        val bytes = context.cacheDir.resolve("physical-realtime-screen-audit/question-16k.pcm").readBytes()
        val fixture = ShortArray(bytes.size / 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(fixture)
        val sources = mutableListOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION to true,
            MediaRecorder.AudioSource.VOICE_RECOGNITION to false,
            MediaRecorder.AudioSource.MIC to false,
            MediaRecorder.AudioSource.MIC to true,
        )
        if (audio.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true") {
            sources += MediaRecorder.AudioSource.UNPROCESSED to false
        }
        var recognized = 0
        ActivityScenario.launch(MainActivity::class.java).use {
            LamiHaasAsr(context).use { engine ->
                withTimeout(60_000) { engine.prepare() }
                check(isExpectedScreenRequest(engine.transcribe(fixture)))
                for ((source, suppressNoise) in sources) {
                    val captured = ShortArray(16_000 * 12)
                    val count = AtomicInteger()
                    val stop = AtomicBoolean()
                    val ready = CompletableDeferred<Unit>()
                    var playbackStart = 0
                    var playbackEnd = 0
                    var output = -1
                    try {
                        coroutineScope {
                            val capture = launch(Dispatchers.IO) {
                                val recorder = AudioRecord.Builder().setAudioSource(source)
                                    .setAudioFormat(AudioFormat.Builder().setSampleRate(16_000)
                                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                                    .setBufferSizeInBytes(maxOf(6_400, AudioRecord.getMinBufferSize(16_000,
                                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT))).build()
                                val suppressor = if (suppressNoise && NoiseSuppressor.isAvailable()) {
                                    NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true }
                                } else null
                                try {
                                    check(recorder.state == AudioRecord.STATE_INITIALIZED)
                                    recorder.startRecording()
                                    while (!stop.get() && count.get() + 320 <= captured.size) {
                                        val offset = count.get()
                                        val read = recorder.read(captured, offset, 320, AudioRecord.READ_NON_BLOCKING)
                                        check(read >= 0)
                                        if (read == 0) { delay(10); continue }
                                        count.set(offset + read)
                                        if (recorder.routedDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_MIC) ready.complete(Unit)
                                    }
                                } finally {
                                    suppressor?.release()
                                    if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
                                    recorder.release()
                                }
                            }
                            try {
                                withTimeout(5_000) { ready.await() }
                                delay(2_000)
                                playbackStart = count.get()
                                stage(instrumentation, "physical_capture_source_playing", "source" to source.toString(),
                                    "noise_suppression" to suppressNoise.toString())
                                output = playAcousticQuestion(audio, fixture, playbackDeviceType(args))
                                delay(600)
                                playbackEnd = count.get()
                            } finally {
                                stop.set(true)
                                capture.join()
                            }
                        }
                        val acoustic = captured.copyOfRange((playbackStart - 1_600).coerceAtLeast(0), playbackEnd)
                        val noise = captured.copyOfRange(0, playbackStart)
                        try {
                            val decoded = isExpectedScreenRequest(engine.transcribe(acoustic))
                            val rms = sqrt(acoustic.map { it.toDouble() * it }.average())
                            val noiseRms = sqrt(noise.map { it.toDouble() * it }.average())
                            val normalized = acoustic.copyOf()
                            normalizeHaasSpeechLevel(normalized)
                            val amplified = try {
                                decoded || isExpectedScreenRequest(engine.transcribe(normalized))
                            } finally { normalized.fill(0) }
                            var baselineStarts = 0
                            var playbackStarts = 0
                            HaasLiveVad.open(context).use { vad ->
                                for (offset in 0..playbackEnd - 320 step 320) {
                                    val frame = Pcm16Frame(16_000, captured.copyOfRange(offset, offset + 320))
                                    val event = try { vad.accept(frame) } finally { frame.zeroizeUndelivered() }
                                    if (event == VadEvent.SpeechStarted) {
                                        if (offset < playbackStart) baselineStarts++ else playbackStarts++
                                    }
                                }
                            }
                            if (decoded || amplified) recognized++
                            stage(instrumentation, "physical_capture_source_result", "source" to source.toString(),
                                "noise_suppression" to suppressNoise.toString(), "playback_device" to output.toString(),
                                "baseline_rms" to noiseRms.toString(), "playback_rms" to rms.toString(),
                                "baseline_starts" to baselineStarts.toString(), "playback_starts" to playbackStarts.toString(),
                                "direct_expected" to decoded.toString(), "normalized_expected" to amplified.toString())
                        } finally { acoustic.fill(0); noise.fill(0) }
                    } finally { captured.fill(0) }
                    delay(500)
                }
            }
        }
        fixture.fill(0)
        stage(instrumentation, "physical_capture_sources_checked", "recognized_sources" to recognized.toString())
        check(recognized > 0) { "No microphone recording could reproduce the known acoustic question" }
    }

    private fun isExpectedScreenRequest(text: String): Boolean =
        Regex("(?:この|その|今の|現在の)?画面(?:を|の内容を|について)?(?:説明して|確認して|解説して|教えて)(?:ください|下さい)?")
            .matches(liveSpeechWords(text))

    @Test(timeout = 180_000)
    fun cpuFallbackRecognizesTheSameHaasQuestionOnPhysicalDevice() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("physicalHaasCpuAudit") == "true")
        val context = instrumentation.targetContext
        SettingsPreferences(context).disableWakeWord()
        val bytes = context.cacheDir.resolve("physical-realtime-screen-audit/question-16k.pcm").readBytes()
        val samples = ShortArray(bytes.size / 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                LamiHaasAsr(context, useCpuEncoder = true).use { engine ->
                    val started = SystemClock.elapsedRealtime()
                    withTimeout(120_000) { engine.prepare() }
                    stage(instrumentation, "physical_haas_cpu_ready", "prepare_ms" to (SystemClock.elapsedRealtime() - started).toString())
                    val decodeStarted = SystemClock.elapsedRealtime()
                    val text = withTimeout(45_000) { engine.transcribe(samples) }
                    stage(instrumentation, "physical_haas_cpu_checked", "decode_ms" to (SystemClock.elapsedRealtime() - decodeStarted).toString(),
                        "expected" to isExpectedScreenRequest(text).toString())
                    check(isExpectedScreenRequest(text)) { "CPU HAAS did not preserve the known Japanese request" }
                }
            }
        } finally { samples.fill(0); bytes.fill(0) }
    }

    private class RecordedFixtureSource(private val context: Context, private val queue: Channel<ByteArray>) : ChatLivePcmSource {
        @Volatile private var ending = false
        override suspend fun stream(
            feedback: ChatLiveSpeechAudioFeedback?,
            onPcm: ((ByteArray, Int) -> Unit)?,
            onStarted: suspend () -> Unit,
        ) = withContext(Dispatchers.IO) {
            val bytes = ByteArray(640 * 10) + queue.receive()
            onStarted()
            feedback?.onEchoCancellationReady?.invoke(true)
            val activity = ChatLiveSpeechActivityDetector(feedback?.speakerAudio, HaasLiveVad.open(context,
                phoneScreenCapture = feedback?.preferredCaptureDevice != null && feedback.requestEchoCancellation == false))
            try {
                var offset = 0
                var deadline = SystemClock.elapsedRealtimeNanos()
                val buffer = ByteArray(640)
                val endAt = SystemClock.elapsedRealtime() + 20_000L
                while (!ending && SystemClock.elapsedRealtime() < endAt) {
                    deadline += 20_000_000L
                    val wait = deadline - SystemClock.elapsedRealtimeNanos()
                    if (wait > 0) delay((wait + 999_999L) / 1_000_000L)
                    val count = minOf(bytes.size - offset, buffer.size)
                    bytes.copyInto(buffer, 0, offset, offset + count)
                    buffer.fill(0, count)
                    offset += count
                    onPcm?.invoke(buffer, buffer.size)
                    activity.accept(buffer, buffer.size)?.let { feedback?.onSpeechActivity?.invoke(it) }
                }
            } finally {
                activity.close()
                bytes.fill(0)
            }
        }
        override fun endInput() { ending = true }
        override fun close() = endInput()
    }

    private fun referenceFile(directory: java.io.File, number: Int, bitmap: Bitmap) {
        directory.resolve("turn-${number}-reference.png").outputStream().use { output ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
        }
    }

    private fun decodeLastAttachment(context: Context, asked: Message): Bitmap {
        val images = asked.attachmentUriStringsJson?.let { json ->
            val array = JSONArray(json)
            (0 until array.length()).map(array::getString)
        } ?: listOfNotNull(asked.attachmentUriString)
        val uri = Uri.parse(images.last())
        return checkNotNull(context.contentResolver.openInputStream(uri)?.use(BitmapFactory::decodeStream))
    }

    private val timingEvent = Regex("""trace_id=(\d+) stage=(\S+) elapsed_ms=-?\d+ realtime_ms=(\d+)""")

    private fun questionTrace(automation: UiAutomation, began: Long): String? {
        val logs = String(shell(automation, "logcat -d -v brief -s LamiLiveTiming:D"), Charsets.UTF_8)
        return logs.lineSequence().mapNotNull { timingEvent.find(it) }.lastOrNull {
            it.groupValues[2] == "question_accepted" && it.groupValues[3].toLong() >= began
        }?.groupValues?.get(1)
    }

    private fun hasCompletedPlayback(automation: UiAutomation, trace: String?): Boolean {
        if (trace == null) return false
        val logs = String(shell(automation, "logcat -d -v brief -s LamiLiveTiming:D"), Charsets.UTF_8)
        return "trace_id=$trace stage=audio_presented " in logs &&
            logs.lineSequence().any { "trace_id=$trace stage=tts_finished " in it && "status=local_complete" in it }
    }

    private fun playbackDeviceType(args: Bundle): Int = if (args.getString("physicalRealtimeBluetoothSpeaker") == "true")
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP else AudioDeviceInfo.TYPE_BUILTIN_SPEAKER

    private suspend fun grantScreenSharing(automation: UiAutomation) {
        val consent = awaitNode(automation, timeoutMs = 90_000) { node ->
            node.packageName?.toString() == "com.android.systemui" &&
                node.text?.toString()?.trim()?.lowercase(Locale.ROOT) in setOf("start", "start now", "share", "start sharing",
                    "共有", "共有を開始", "画面を共有", "画面共有を開始", "今すぐ開始", "開始", "開始する")
        }
        click(consent)
    }

    private suspend fun playAcousticQuestion(audio: AudioManager, samples: ShortArray, outputType: Int): Int = withContext(Dispatchers.IO) {
        val speaker = checkNotNull(audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type == outputType })
        val previousVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val moderateVolume = maxOf(previousVolume, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) * 4 / 5)
        // Give an acoustic Bluetooth route time to become audible before the question begins.
        val playback = ShortArray(samples.size + 32_000)
        samples.copyInto(playback, 24_000)
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(16_000)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(playback.size * Short.SIZE_BYTES).build()
        try {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, moderateVolume, 0)
            check(track.setPreferredDevice(speaker))
            check(track.write(playback, 0, playback.size, AudioTrack.WRITE_BLOCKING) == playback.size)
            track.play()
            withTimeout(1_500) {
                while (track.routedDevice?.id != speaker.id) delay(25)
            }
            withTimeout(playback.size * 1_000L / 16_000 + 3_000L) {
                while (track.playbackHeadPosition < playback.size) delay(25)
            }
            outputType
        } finally {
            track.release()
            playback.fill(0)
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, previousVolume, 0)
        }
    }

    private suspend fun awaitNode(
        automation: UiAutomation,
        timeoutMs: Long = 30_000,
        match: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo = withTimeout(timeoutMs) {
        while (true) {
            find(automation.rootInActiveWindow, match)?.let { return@withTimeout it }
            delay(100)
        }
        error("unreachable")
    }

    private fun find(node: AccessibilityNodeInfo?, match: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (node == null || match(node)) return node
        for (index in 0 until node.childCount) find(node.getChild(index), match)?.let { return it }
        return null
    }

    private fun click(node: AccessibilityNodeInfo) {
        var target = node
        while (!target.isClickable) target = checkNotNull(target.parent)
        check(target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun screenDifference(first: Bitmap, second: Bitmap): Double {
        var sum = 0.0
        var count = 0
        for (y in 8..60) for (x in 5..95) {
            val a = first.getPixel(first.width * x / 100, first.height * y / 100)
            val b = second.getPixel(second.width * x / 100, second.height * y / 100)
            sum += (abs(Color.red(a) - Color.red(b)) + abs(Color.green(a) - Color.green(b)) +
                abs(Color.blue(a) - Color.blue(b))) / 3.0
            count++
        }
        return sum / count
    }

    private fun shell(automation: UiAutomation, command: String): ByteArray =
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }

    private fun stage(instrumentation: Instrumentation, value: String, vararg details: Pair<String, String>) {
        instrumentation.sendStatus(0, Bundle().apply {
            putString("realtime_screen_physical", value)
            details.forEach { (key, item) -> putString(key, item) }
        })
    }
}
