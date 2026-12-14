package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import io.github.ninbyo02.lami.geniex.ComputeTarget
import io.github.ninbyo02.lami.geniex.GenieXModel
import io.github.ninbyo02.lami.geniex.GenieXReply
import io.github.ninbyo02.lami.geniex.GenieXRoute
import io.github.ninbyo02.lami.geniex.GenieXTurn
import io.github.ninbyo02.lami.tts.LiveConversationSpeech
import io.github.ninbyo02.lami.tts.LiveVoiceMouth
import io.github.ninbyo02.lami.tts.LiveVoiceOutput
import io.github.ninbyo02.lami.tts.LiveVoicePlayback
import io.github.ninbyo02.lami.ui.screens.settings.LiveConversationMicPreference
import io.github.ninbyo02.lami.ui.screens.settings.LiveReplyPreparationPreference
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** The actual Compose listening loop, scripted ASR and playback state. No recording, TTS or IR. */
@RunWith(AndroidJUnit4::class)
class LiveConversationTurnTakingInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val permission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)

    @Before fun showOnlyTheTestActivityWhileTheDeviceIsLocked() {
        compose.activity.runOnUiThread {
            compose.activity.setShowWhenLocked(true)
            compose.activity.setTurnScreenOn(true)
            compose.activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private class Capture(val callbacks: ChatLiveSpeechCallbacks) {
        val result = CompletableDeferred<ChatLiveSpeechResult>()
        @Volatile var closed = false
        fun begin(echoReady: Boolean) = runBlocking {
            callbacks.onListening()
            callbacks.audioFeedback.onEchoCancellationReady(echoReady)
            callbacks.onSpeechStart()
        }
        fun finish(text: String) {
            callbacks.onPartialTranscript(text)
            callbacks.onSpeechEnd()
            result.complete(ChatLiveSpeechResult.Recognized(text))
        }
    }

    private inner class ScriptedRecognition : ChatLiveSpeechRecognition {
        private val captures = Channel<Capture>(Channel.UNLIMITED)
        override suspend fun recognize(callbacks: ChatLiveSpeechCallbacks): ChatLiveSpeechResult {
            val capture = Capture(callbacks)
            captures.send(capture)
            return try { capture.result.await() } finally { capture.closed = true }
        }
        fun next(): Capture {
            var next: Capture? = null
            // Advance Compose frames while lifecycle, preferences and audio-route updates settle.
            compose.waitUntil(8_000) {
                while (true) {
                    val candidate = captures.tryReceive().getOrNull() ?: break
                    if (!candidate.closed) { next = candidate; break }
                }
                next != null
            }
            return checkNotNull(next)
        }
    }

    @Test fun theListeningLoopHandsOffOnlyTheConfirmedPreparedReply() {
        val recognition = ScriptedRecognition()
        val preference = LiveReplyPreparationPreference(compose.activity.applicationContext)
        val before = runBlocking { preference.enabled.first() }
        val route = GenieXRoute(GenieXModel("test.gguf", "/test.gguf", canRequestNpu = true), ComputeTarget.NPU)
        val kyoto = "京都の名物は何ですか"
        val nara = "奈良の名物は何ですか"
        val camera = LiveConversationCamera()
        fun turns(text: String) = listOf(GenieXTurn("user", text))
        var enabled by mutableStateOf(true)
        var answer by mutableStateOf<String?>(null)
        val started = mutableListOf<String>()
        val questions = mutableListOf<String>()
        val preparedTokens = mutableListOf<String>()

        runBlocking { preference.setEnabled(true) }
        compose.setContent {
            val scope = rememberCoroutineScope()
            MaterialTheme {
                ChatLiveConversationControls(ChatLiveConversationConfig(
                    enabled, false, LiveConversationMicPreference.AUTO,
                    camera = camera, answer = answer,
                    onQuestion = { _, question, request ->
                        questions.add(question)
                        answer = "受付済み"
                        request.preparedReply?.let { reply ->
                            scope.launch {
                                reply.consume(route, turns(question), {}, preparedTokens::add)
                            }
                        }
                        true
                    },
                    prepareReply = { question ->
                        started.add(question)
                        PreparedLiveReply(scope, route, turns(question), SystemClock::elapsedRealtime) { emit ->
                            emit(question)
                            GenieXReply(question, null, ComputeTarget.NPU)
                        }
                    },
                ), cameraReady = false, framesAt = { _, _ -> emptyList() }, recognition = recognition)
            }
        }
        fun Capture.startQuestion(question: String) {
            begin(true)
            runBlocking { callbacks.audioFeedback.onSpeechActivity(LiveSpeechActivity(speaking = true)) }
            callbacks.onPartialTranscript(question)
            runBlocking { callbacks.audioFeedback.onSpeechActivity(LiveSpeechActivity(speaking = false)) }
        }
        try {
            val first = recognition.next()
            compose.runOnIdle { first.startQuestion(kyoto) }
            compose.waitUntil(5_000) { started.size == 1 }
            compose.runOnIdle {
                assertTrue(questions.isEmpty())
                assertTrue(preparedTokens.isEmpty())
                first.finish("$kyoto？")
            }
            compose.waitUntil(5_000) { preparedTokens.size == 1 }

            val second = recognition.next()
            compose.runOnIdle { second.startQuestion(kyoto) }
            compose.waitUntil(5_000) { started.size == 2 }
            compose.runOnIdle {
                runBlocking { second.callbacks.audioFeedback.onSpeechActivity(LiveSpeechActivity(speaking = true)) }
                second.finish("$nara？")
            }
            compose.waitUntil(5_000) { questions.size == 2 }
            compose.runOnIdle {
                assertEquals(listOf("$kyoto?", "$nara?"), questions)
                assertEquals(listOf(kyoto), preparedTokens)
            }
        } finally {
            compose.runOnIdle { enabled = false }
            runBlocking { preference.setEnabled(before) }
        }
    }

    @Test fun theConfirmedReadingCommandStaysInTheConversationControls() {
        val recognition = ScriptedRecognition()
        val preferences = SettingsPreferences(compose.activity.applicationContext)
        val originalRequireAddress = runBlocking { preferences.liveConversationRequireAddressFlow.first() }
        runBlocking { preferences.setLiveConversationRequireAddress(true) }
        var enabled by mutableStateOf(true)
        var resumes = 0
        var newQuestions = 0
        val camera = LiveConversationCamera().apply { request(true) }
        compose.setContent {
            MaterialTheme {
                ChatLiveConversationControls(ChatLiveConversationConfig(
                    enabled = enabled, busy = false, microphone = LiveConversationMicPreference.AUTO,
                    camera = camera,
                    onResumeReading = { resumes++ },
                    onQuestion = { _, _, _ -> newQuestions++; true },
                ), cameraReady = false, framesAt = { _, _ -> emptyList() }, recognition = recognition)
            }
        }
        try {
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("「ラミィ」と呼びかけて", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            val unaddressed = recognition.next()
            compose.runOnIdle { unaddressed.begin(true); unaddressed.finish("続き読んで") }
            val addressed = recognition.next()
            compose.runOnIdle {
                assertEquals(0, resumes)
                addressed.begin(true)
                addressed.callbacks.onPartialTranscript("ラミィ、続き読んで")
                assertEquals(0, resumes)
                addressed.finish("ラミィ、続き読んで。")
            }
            compose.waitUntil(5_000) { resumes == 1 }
            compose.runOnIdle { assertEquals(0, newQuestions) }
        } finally {
            compose.runOnIdle { enabled = false }
            runBlocking { preferences.setLiveConversationRequireAddress(originalRequireAddress) }
        }
    }

    @Test fun userBackchannelsContinuePlaybackAndWaitInterruptsBeforeFinalRecognition() {
        val recognition = ScriptedRecognition()
        var busy by mutableStateOf(true)
        var speaking by mutableStateOf(true)
        var enabled by mutableStateOf(true)
        var stops = 0
        var interruptSpeechAt: Long? = null
        val questions = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                ChatLiveConversationControls(ChatLiveConversationConfig(
                    enabled, busy, LiveConversationMicPreference.AUTO,
                    onQuestion = { _, text, _ -> questions += text; busy = true; true },
                    speaking = speaking, answer = "京都なら嵐山がおすすめです。",
                    onInterrupt = { interruptSpeechAt = it; stops++; busy = false; speaking = false; true },
                ), cameraReady = true,
                    framesAt = { _, _ -> listOf(ChatLiveCameraFrame(byteArrayOf(1), SystemClock.elapsedRealtime())) },
                    recognition = recognition)
            }
        }
        try {
            val first = recognition.next() // A busy/speaking response must not disable the microphone loop.
            compose.runOnIdle {
                first.begin(true)
                first.callbacks.onPartialTranscript("ラミィ、そう")
                assertEquals(0, stops)
                first.finish("ラミィ、そうなんだ。")
            }
            val second = recognition.next()
            compose.runOnIdle { assertEquals(0, stops); assertTrue(speaking); assertTrue(questions.isEmpty()) }
            compose.runOnIdle {
                second.begin(true)
                runBlocking { second.callbacks.audioFeedback.onSpeechActivity(LiveSpeechActivity(speaking = true)) }
                second.callbacks.onPartialTranscript("待って")
            }
            compose.runOnIdle {
                assertEquals(1, stops); assertFalse(speaking); assertTrue(questions.isEmpty())
                assertNotNull(interruptSpeechAt)
            }
            compose.runOnIdle { second.finish("待って、違う、25度にして。") }
            compose.waitUntil(5_000) { questions.size == 1 }
            compose.runOnIdle { assertEquals(listOf("違う、25度にして。"), questions); assertEquals(1, stops) }
            val third = recognition.next()
            compose.runOnIdle { third.begin(true); third.finish("うん") }
            recognition.next()
            compose.runOnIdle { assertEquals(1, stops); assertEquals(1, questions.size) }
        } finally { compose.runOnIdle { enabled = false } }
    }

    @Test fun anOrdinaryQuestionYieldsPlaybackBeforeSendingOnlyItsFinalText() {
        val preferences = SettingsPreferences(compose.activity.applicationContext)
        val addressed = runBlocking { preferences.liveConversationRequireAddressFlow.first() }
        val recognition = ScriptedRecognition()
        val camera = LiveConversationCamera()
        val playback = LiveVoicePlayback()
        val voice = object : LiveConversationSpeech {
            override val isSpeaking = MutableStateFlow(true)
            override val offlineVoiceAvailable = MutableStateFlow<Boolean?>(true)
            override val playbackState = playback.state
            override fun speak(text: String) = Unit
            override fun stop() { playback.clear(); isSpeaking.value = false }
            override fun shutdown() = stop()
        }
        var enabled by mutableStateOf(true)
        var stops = 0
        val questions = mutableListOf<String>()
        val interruptedReadings = mutableListOf<Boolean>()
        fun Capture.beginWithActivity() {
            begin(true)
            runBlocking { callbacks.audioFeedback.onSpeechActivity(LiveSpeechActivity(speaking = true)) }
        }

        runBlocking { preferences.setLiveConversationRequireAddress(false) }
        try {
            compose.setContent {
                MaterialTheme {
                    val busy by voice.isSpeaking.collectAsState()
                    ChatLiveConversationControls(ChatLiveConversationConfig(
                        enabled, busy = busy, microphone = LiveConversationMicPreference.AUTO,
                        onQuestion = { _, text, request ->
                            questions += text
                            interruptedReadings += request.interruptedReading
                            true
                        },
                        backchannelVoice = voice, answer = "京都なら嵐山がおすすめです。", camera = camera,
                        onInterrupt = { stops++; voice.stop(); true },
                    ), cameraReady = false, framesAt = { _, _ -> emptyList() }, recognition = recognition)
                }
            }
            val duringCue = recognition.next()
            compose.runOnIdle {
                playback.begin(LiveVoiceOutput.CUE)?.present(LiveVoiceMouth.SMALL)
                duringCue.beginWithActivity()
                duringCue.callbacks.onPartialTranscript("具体例を一つ教えて")
            }
            compose.mainClock.advanceTimeBy(LIVE_INTERIM_QUESTION_STABILITY_MS + 100)
            compose.runOnIdle {
                assertEquals(0, stops)
                playback.begin(LiveVoiceOutput.PCM_REPLY)?.present(LiveVoiceMouth.OPEN)
                duringCue.finish("うん。")
            }
            val duringReply = recognition.next()
            compose.runOnIdle {
                assertEquals(0, stops)
                assertTrue(questions.isEmpty())
                duringReply.beginWithActivity()
                duringReply.callbacks.onPartialTranscript("具体例を一つ教えて")
            }
            compose.waitUntil(5_000) { stops == 1 }
            val finalText = "具体例を二つ教えてください。"
            compose.runOnIdle {
                assertTrue(questions.isEmpty())
                assertFalse(voice.isSpeaking.value)
                duringReply.finish(finalText)
            }
            compose.waitUntil(5_000) { questions.isNotEmpty() }
            compose.runOnIdle {
                assertEquals(listOf(finalText), questions)
                assertEquals(listOf(true), interruptedReadings)
                assertEquals(1, stops)
            }
        } finally {
            compose.runOnIdle { enabled = false }
            runBlocking { preferences.setLiveConversationRequireAddress(addressed) }
        }
    }

    @Test fun aCallAfterABroadcastSegmentStillReachesTheLiveConversation() {
        val preferences = SettingsPreferences(compose.activity.applicationContext)
        val previous = runBlocking { preferences.liveConversationRequireAddressFlow.first() }
        val recognition = ScriptedRecognition()
        val camera = LiveConversationCamera()
        var enabled by mutableStateOf(true)
        var answer by mutableStateOf<String?>(null)
        val questions = mutableListOf<Pair<String, LiveSpeechAddress>>()
        runBlocking { preferences.setLiveConversationRequireAddress(true) }
        try {
            compose.setContent {
                MaterialTheme {
                    ChatLiveConversationControls(ChatLiveConversationConfig(
                        enabled, busy = false, microphone = LiveConversationMicPreference.AUTO,
                        answer = answer, camera = camera,
                        onQuestion = { _, text, request ->
                            questions += text to request.address
                            answer = "はい、聞こえています。"
                            true
                        },
                    ), cameraReady = false, framesAt = { _, _ -> emptyList() }, recognition = recognition,
                        retainIntentRuntime = { null })
                }
            }
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("「ラミィ」と呼びかけて", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            val broadcast = recognition.next()
            compose.runOnIdle {
                broadcast.begin(true)
                broadcast.finish("今夜の番組をお伝えします。")
            }

            val mixed = recognition.next()
            compose.runOnIdle {
                assertTrue(questions.isEmpty())
                mixed.begin(true)
                val transcript = ChatLiveSpeechTranscript(preferAddressedSpeech = true)
                transcript.commit(listOf("続いてニュースです。"))?.let(mixed.callbacks.onPartialTranscript)
                transcript.update(listOf("ラミィ、聞こえますか"))?.let(mixed.callbacks.onPartialTranscript)
                assertTrue(questions.isEmpty())
                mixed.finish(checkNotNull(transcript.finish(listOf("続いてニュースです。ラミィ、聞こえていますか？"))))
            }
            compose.waitUntil(5_000) { questions.isNotEmpty() }
            compose.runOnIdle { assertEquals(listOf("聞こえていますか?" to LiveSpeechAddress.EXPLICIT), questions) }
        } finally {
            compose.runOnIdle { enabled = false }
            runBlocking { preferences.setLiveConversationRequireAddress(previous) }
        }
    }

    @Test fun aBriefAcknowledgmentAndPlaybackEchoKeepTheAnswerUntilAnExplicitStop() {
        val recognition = ScriptedRecognition()
        var speaking by mutableStateOf(true)
        var enabled by mutableStateOf(true)
        var stops = 0
        val questions = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                ChatLiveConversationControls(ChatLiveConversationConfig(
                    enabled, speaking, LiveConversationMicPreference.AUTO,
                    onQuestion = { _, text, _ -> questions += text; speaking = true; true },
                    speaking = speaking, answer = "京都なら嵐山がおすすめです。\nカメラはオンです。",
                    onInterrupt = { stops++; speaking = false; true },
                ), cameraReady = true,
                    framesAt = { _, _ -> listOf(ChatLiveCameraFrame(byteArrayOf(1), SystemClock.elapsedRealtime())) },
                    recognition = recognition)
            }
        }
        try {
            val acknowledgment = recognition.next()
            compose.runOnIdle {
                acknowledgment.begin(true)
                acknowledgment.callbacks.onPartialTranscript("ラミィ、ウン")
                acknowledgment.callbacks.onPartialTranscript("待って")
                assertEquals("A transient ASR rewrite must not interrupt an acknowledgment", 0, stops)
                acknowledgment.finish("ラミィ、うん、嵐山がおすすめです。")
            }
            val explicitStop = recognition.next()
            compose.runOnIdle {
                assertTrue(speaking)
                assertTrue(questions.isEmpty())
                explicitStop.begin(true)
                explicitStop.callbacks.onPartialTranscript("待って")
                assertEquals(1, stops)
                explicitStop.finish("待って")
            }
            val followUp = recognition.next()
            compose.runOnIdle {
                followUp.begin(true)
                followUp.finish("ラミィ、朝の支度の続きも教えて")
            }
            compose.waitUntil(5_000) { questions.size == 1 }
            compose.runOnIdle { assertEquals(listOf("朝の支度の続きも教えて"), questions) }
        } finally { compose.runOnIdle { enabled = false } }
    }

    @Test fun missedTurnsResumeListeningAndGreetingDoesNotWaitForCameraFrames() {
        val recognition = ScriptedRecognition()
        val camera = LiveConversationCamera().apply { request(true) }
        var answer by mutableStateOf<String?>(null)
        val questions = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                ChatLiveConversationControls(ChatLiveConversationConfig(
                    true, false, LiveConversationMicPreference.AUTO,
                    onQuestion = { frames, text, _ ->
                        assertTrue("A standalone greeting is audio-only", frames.isEmpty())
                        questions += text
                        when (questions.size) {
                            1 -> false // A previous turn is still being released.
                            2 -> true // A turn whose start never reaches the UI.
                            else -> { answer = "はい、聞こえています。"; true }
                        }
                    },
                    answer = answer, camera = camera,
                ), cameraReady = false, framesAt = { _, _ -> emptyList() }, recognition = recognition)
            }
        }
        val phrases = listOf("もしもし。", "こんにちは。", "もしもし?")
        for (phrase in phrases) {
            val capture = recognition.next()
            compose.runOnIdle { capture.begin(true); capture.finish(phrase) }
        }
        recognition.next()
        compose.runOnIdle { assertEquals(phrases, questions) }
        compose.onNodeWithTag("chat-live-conversation-answer").assertTextContains("はい、聞こえています。")
        compose.onNodeWithTag("chat-live-conversation-retry").assertDoesNotExist()
    }

    @Test fun unsafeSpeakerEchoIsIgnoredAndManualStopRevokesOldCallbacks() {
        val recognition = ScriptedRecognition()
        var busy by mutableStateOf(true)
        var speaking by mutableStateOf(true)
        var enabled by mutableStateOf(true)
        var stops = 0
        val questions = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                ChatLiveConversationControls(ChatLiveConversationConfig(
                    enabled, busy, LiveConversationMicPreference.AUTO,
                    onQuestion = { _, text, _ -> questions += text; busy = true; true },
                    speaking = speaking, answer = "照明をオンにしてと言われました。",
                    onInterrupt = { stops++; busy = false; speaking = false; true },
                ), cameraReady = true,
                    framesAt = { _, _ -> listOf(ChatLiveCameraFrame(byteArrayOf(1), SystemClock.elapsedRealtime())) },
                    recognition = recognition)
            }
        }
        try {
            val echo = recognition.next()
            compose.runOnIdle { echo.begin(false); echo.finish("照明をオンにして") }
            val cancelled = recognition.next()
            compose.runOnIdle { cancelled.begin(false); assertEquals(0, stops); assertTrue(questions.isEmpty()) }
            File(compose.activity.filesDir, "live-turn-taking-controls.png").outputStream().use {
                compose.onRoot().captureToImage().asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            compose.onNodeWithTag("chat-live-conversation-interrupt").assertIsDisplayed().performClick()
            val fresh = recognition.next()
            compose.runOnIdle {
                assertEquals(1, stops)
                busy = true
                speaking = true
            }
            // A delayed partial from a destroyed session must not stop this newer reply.
            compose.runOnIdle { cancelled.callbacks.onPartialTranscript("待って"); assertEquals(1, stops) }
            compose.runOnIdle { fresh.begin(true); fresh.finish("ラミィ、エアコンを25度にして") }
            compose.waitUntil(5_000) { questions.size == 1 }
            compose.runOnIdle { assertEquals(listOf("エアコンを25度にして"), questions); assertEquals(2, stops) }
        } finally { compose.runOnIdle { enabled = false } }
    }

    @Test fun androidRegexAndCorrectionParsingRejectContaminatedTemperatureRequests() {
        val policy = LiveConversationTurnTakingPolicy().apply { observe(true, true, true, "27度の設定です。") }
        assertEquals(LiveSpeechIntent.REQUEST, policy.decide("ラミィ、違う、25度", true, true).intent)
        assertEquals(LiveSpeechIntent.IGNORE, policy.decide("エアコンを25度にして", true, true).intent)
        val device = io.github.ninbyo02.lami.infrared.RemoteControlDeviceInfo(
            "ac", "エアコン", "エアコン", null, "r1", emptyList(), true)
        val corrected = resolveLiveConversationCorrection("違う、25度", "エアコンを暖房27度にして", listOf(device))
        assertEquals("エアコンを暖房、25.0度で運転して", corrected)
        val contaminated = "25度にして、今日のニュースです"
        assertEquals(contaminated, resolveLiveConversationCorrection(contaminated, "エアコンを27度にして", listOf(device)))
    }

    @Test fun compareAddressingModesWithTheSameScriptedBackgroundAndFollowUps() {
        val preferences = SettingsPreferences(compose.activity.applicationContext)
        val beforeAddress = runBlocking { preferences.liveConversationRequireAddressFlow.first() }
        val beforeFollowUp = runBlocking { preferences.liveConversationFollowUpFlow.first() }
        var recognition by mutableStateOf(ScriptedRecognition())
        var enabled by mutableStateOf(false)
        var speaking by mutableStateOf(false)
        var answer by mutableStateOf<String?>(null)
        var completedReply by mutableStateOf<LiveMemoryTurn?>(null)
        val camera = LiveConversationCamera()
        val startsPlayback = setOf("朝の支度の工夫を教えて", "準備は何から始めるとよいですか?")
        data class Accepted(val text: String, val address: LiveSpeechAddress, val delayMs: Long)
        val accepted = mutableListOf<Accepted>()
        var finalAt = 0L
        var stops = 0
        var cameraChanges = 0
        compose.setContent {
            MaterialTheme {
                ChatLiveConversationControls(ChatLiveConversationConfig(
                    enabled, speaking, LiveConversationMicPreference.AUTO,
                    onQuestion = { frames, text, request ->
                        if (request.address == LiveSpeechAddress.FOLLOW_UP) assertTrue(frames.isEmpty())
                        accepted += Accepted(text, request.address, SystemClock.elapsedRealtime() - finalAt)
                        speaking = text in startsPlayback
                        answer = "前日に準備しましょう。"
                        completedReply = LiveMemoryTurn("").takeIf { request.address != LiveSpeechAddress.NONE }
                        true
                    },
                    speaking = speaking, answer = answer, camera = camera, completedAddressedAnswer = completedReply,
                    onInterrupt = { stops++; speaking = false; answer = null; completedReply = null; true },
                    onCameraChanged = { cameraChanges++ },
                ), cameraReady = true,
                    framesAt = { _, _ -> listOf(ChatLiveCameraFrame(byteArrayOf(1), SystemClock.elapsedRealtime())) },
                    recognition = recognition, retainIntentRuntime = { null })
            }
        }

        fun hear(text: String) {
            val capture = recognition.next()
            compose.runOnIdle {
                capture.begin(true)
                finalAt = SystemClock.elapsedRealtime()
                capture.finish(text)
            }
            compose.waitUntil(5_000) { capture.closed }
            compose.waitForIdle()
        }

        try {
            for ((mode, requireAddress, followUp) in listOf(
                Triple("open", false, false), Triple("strict", true, false), Triple("follow_up", true, true),
            )) {
                runBlocking {
                    preferences.setLiveConversationRequireAddress(requireAddress)
                    preferences.setLiveConversationFollowUp(followUp)
                }
                compose.runOnIdle {
                    accepted.clear(); stops = 0; answer = null; completedReply = null
                    recognition = ScriptedRecognition(); enabled = true
                }
                if (requireAddress) {
                    val hint = if (followUp) "返答の直後は" else "「ラミィ」と呼びかけてから話してください。"
                    compose.waitUntil(5_000) { compose.onAllNodesWithText(hint, substring = true).fetchSemanticsNodes().isNotEmpty() }
                }

                hear("今夜は寒くなりそうです。")
                hear("ラミィ、朝の支度の工夫を教えて")
                hear("うん")
                hear("待って")
                val falseStops = compose.runOnIdle { stops }
                compose.runOnIdle { speaking = false }
                hear("ラミィ、準備は何から始めるとよいですか？")
                compose.runOnIdle { speaking = false }
                hear("今日のニュースです。")
                hear("照明をオンにして。")

                val beforeRefinements = compose.runOnIdle { accepted.toList() }
                val falseReplies = beforeRefinements.count { it.text !in startsPlayback }
                assertEquals(if (requireAddress) 0 else 3, falseReplies)
                assertEquals(if (followUp) 0 else 1, falseStops)
                assertEquals(2, beforeRefinements.count { it.address == LiveSpeechAddress.EXPLICIT })

                val refinements = listOf("もう少し短く", "じゃあ理由は？", "さっきの説明をもう一度")
                refinements.forEach(::hear)
                val conversational = compose.runOnIdle { accepted.drop(beforeRefinements.size) }
                assertEquals(if (requireAddress) 0 else refinements.size, conversational.size)
                assertTrue(conversational.all { it.address == LiveSpeechAddress.NONE })

                if (followUp) {
                    compose.onNodeWithText("声を確認できませんでした。", substring = true).assertExists()
                    hear("カメラをオンにして")
                    compose.runOnIdle { assertFalse(camera.enabled); assertEquals(0, cameraChanges) }
                    hear("ラミィ、カメラをオンにして")
                    compose.runOnIdle { assertTrue(camera.enabled); assertEquals(1, cameraChanges) }
                    hear("もう少し短く")
                    compose.runOnIdle { assertEquals(beforeRefinements.size, accepted.size) }
                    hear("ラミィ、朝の支度の工夫を教えて")
                    hear("ラミィ、待って")
                    compose.runOnIdle { assertEquals(1, stops); assertFalse(speaking) }
                }
                InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
                    putString("live_addressing_comparison", JSONObject().put("mode", mode)
                        .put("background_requests", 3).put("false_replies", falseReplies)
                        .put("background_stop_phrases", 1).put("false_stops", falseStops)
                        .put("follow_ups", refinements.size).put("missed_follow_ups", refinements.size - conversational.size)
                        .put("final_to_accept_ms", JSONArray(conversational.map { it.delayMs })).toString())
                })
                compose.runOnIdle { enabled = false }
            }
        } finally {
            compose.runOnIdle { enabled = false; camera.close() }
            runBlocking {
                preferences.setLiveConversationFollowUp(beforeFollowUp)
                preferences.setLiveConversationRequireAddress(beforeAddress)
            }
        }
    }

    @Test fun reportCaptureEffectsWithoutStartingARecording() {
        val rate = ChatLiveSpeechAudioSource.SAMPLE_RATE
        val minimum = android.media.AudioRecord.getMinBufferSize(rate,
            android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT)
        assertTrue(minimum > 0)
        val recorder = android.media.AudioRecord.Builder()
            .setAudioSource(android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioFormat(android.media.AudioFormat.Builder().setSampleRate(rate)
                .setChannelMask(android.media.AudioFormat.CHANNEL_IN_MONO)
                .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(minimum, 4_096)).build()
        var aec: android.media.audiofx.AcousticEchoCanceler? = null
        var ns: android.media.audiofx.NoiseSuppressor? = null
        try {
            assertEquals(android.media.AudioRecord.STATE_INITIALIZED, recorder.state)
            assertEquals(android.media.AudioRecord.RECORDSTATE_STOPPED, recorder.recordingState)
            val aecAvailable = android.media.audiofx.AcousticEchoCanceler.isAvailable()
            val nsAvailable = android.media.audiofx.NoiseSuppressor.isAvailable()
            if (aecAvailable) runCatching {
                aec = android.media.audiofx.AcousticEchoCanceler.create(recorder.audioSessionId)
                aec?.enabled = true
            }
            if (nsAvailable) runCatching {
                ns = android.media.audiofx.NoiseSuppressor.create(recorder.audioSessionId)
                ns?.enabled = true
            }
            val result = org.json.JSONObject().put("recording_started", false)
                .put("aec_available", aecAvailable).put("aec_enabled", aec?.enabled == true)
                .put("ns_available", nsAvailable).put("ns_enabled", ns?.enabled == true)
            File(compose.activity.filesDir, "live-turn-taking-capture-effects.json").writeText(result.toString(2))
        } finally {
            runCatching { aec?.release() }
            runCatching { ns?.release() }
            recorder.release()
        }
    }
}
