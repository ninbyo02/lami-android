package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import io.github.ninbyo02.lami.ui.screens.settings.LiveConversationMicPreference
import io.github.ninbyo02.lami.tts.LiveConversationSpeech
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Real dialog and listening loop with scripted ASR and a lifecycle-counted preview. No recording or CameraX binding. */
@RunWith(AndroidJUnit4::class)
class LiveConversationAudioCameraInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val permissions: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)

    private class Capture(val callbacks: ChatLiveSpeechCallbacks, val epoch: Long) {
        val result = CompletableDeferred<ChatLiveSpeechResult>()
        @Volatile var closed = false
        fun say(text: String, echoSafe: Boolean = true) = runBlocking {
            callbacks.onListening(); callbacks.audioFeedback.onEchoCancellationReady(echoSafe); callbacks.onSpeechStart()
            callbacks.onPartialTranscript(text); callbacks.onSpeechEnd()
            result.complete(ChatLiveSpeechResult.Recognized(text))
        }
    }
    private inner class Recognition(val epoch: () -> Long) : ChatLiveSpeechRecognition {
        val started = mutableListOf<Capture>()
        val captures = Channel<Capture>(Channel.UNLIMITED)
        override suspend fun recognize(callbacks: ChatLiveSpeechCallbacks): ChatLiveSpeechResult {
            val capture = Capture(callbacks, epoch()); started += capture; captures.send(capture)
            return try { capture.result.await() } finally { capture.closed = true }
        }
        fun next(): Capture {
            var capture: Capture? = null
            compose.waitUntil(8_000) {
                while (true) {
                    val next = captures.tryReceive().getOrNull() ?: break
                    if (!next.closed && !next.result.isCompleted) { capture = next; break }
                }
                capture != null
            }
            return checkNotNull(capture)
        }
    }
    private class NoticeVoice : LiveConversationSpeech {
        override val isSpeaking = MutableStateFlow(false)
        override val offlineVoiceAvailable = MutableStateFlow<Boolean?>(true)
        val queued = mutableListOf<String>()
        val prepared = mutableListOf<String>()
        val playing = mutableListOf<Int>()
        val released = mutableListOf<Int>()
        var stops = 0
        override fun speak(text: String) { queued += text }
        override suspend fun prepareAnnouncement(text: String): FloatArray? {
            if (text in listOf("オンです。", "オフです。", "オンにしますか？", "使えません。")) prepared += text
            return when (text) {
            "オンです。" -> floatArrayOf(1f)
            "オフです。" -> floatArrayOf(2f)
            else -> null
        } }
        override suspend fun playBackchannel(samples: FloatArray) {
            val id = samples.first().toInt(); playing += id
            try { awaitCancellation() } finally { released += id }
        }
        override fun stop() { stops++ }
        override fun shutdown() = Unit
    }
    private inner class Fixture(val cameraAvailable: Boolean = true, initiallyBusy: Boolean = false,
        val noticeVoice: LiveConversationSpeech? = null) {
        val camera = LiveConversationCamera()
        val recognition = Recognition { camera.epoch }
        val requests = mutableListOf<Pair<String, List<ChatLiveCameraFrame>>>()
        val transitions = mutableListOf<Boolean>()
        var enabled by mutableStateOf(true)
        var busy by mutableStateOf(initiallyBusy)
        var speaking by mutableStateOf(false)
        var answer by mutableStateOf<String?>(null)
        var error by mutableStateOf<String?>(null)
        var binds = 0; var releases = 0; var interrupts = 0
        fun show() {
            compose.activity.runOnUiThread { compose.activity.setShowWhenLocked(true); compose.activity.setTurnScreenOn(true) }
            compose.setContent {
                MaterialTheme {
                    ChatLiveCameraDialog(onDismiss = { enabled = false }, onFramesSelected = {}, maxFrames = 1,
                        conversation = ChatLiveConversationConfig(enabled, busy, LiveConversationMicPreference.AUTO,
                            onQuestion = { frames, text, _ ->
                                requests += text to frames
                                error = null
                                answer = "音声だけの回答です。"
                                true
                            },
                            answer = answer, turnError = error, speaking = speaking, camera = camera, cameraAvailable = cameraAvailable, backchannelVoice = noticeVoice,
                            onCameraChanged = { transitions += it }, onInterrupt = { interrupts++; busy = false; true }),
                        recognition = recognition,
                        previewContent = {
                            val owner = camera.epoch
                            DisposableEffect(owner) {
                                binds++; camera.offer(ChatLiveCameraFrame(byteArrayOf(binds.toByte()), SystemClock.elapsedRealtime()), owner)
                                onDispose { releases++; camera.clearFrames(owner) }
                            }
                            Text("試験用プレビュー")
                        })
                }
            }
        }
        fun say(text: String, echoSafe: Boolean = true) { val capture = recognition.next(); compose.runOnIdle { capture.say(text, echoSafe) } }
        fun close() { compose.runOnIdle { enabled = false; camera.close() } }
    }

    @Test fun startsWithoutCameraAndDeliversSpeechWithNoFrames() {
        val f = Fixture(cameraAvailable = false); f.show()
        try {
            f.say("こんにちは")
            compose.waitUntil(5_000) { f.requests.size == 1 }
            compose.onNodeWithTag("live-camera-state").assertTextContains("音声のみ", substring = true)
            compose.onNodeWithTag("chat-live-camera-preview").assertDoesNotExist()
            compose.runOnIdle { assertEquals(0, f.binds); assertTrue(f.requests.single().second.isEmpty()) }
            File(compose.activity.filesDir, "live-audio-only.png").outputStream().use {
                compose.onNodeWithTag("chat-live-conversation-panel").captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        } finally { f.close() }
    }

    @Test fun aFailedAnswerKeepsListeningWithoutSendingStandaloneUn() {
        val f = Fixture(cameraAvailable = false)
        f.error = LIVE_ANSWER_FAILED
        f.show()
        try {
            compose.onNodeWithText(LIVE_ANSWER_FAILED).assertIsDisplayed()
            f.say("うん。")
            f.say("次のニュースを教えて")
            compose.waitUntil(5_000) { f.requests.isNotEmpty() }
            compose.runOnIdle { assertEquals(listOf("次のニュースを教えて"), f.requests.map { it.first }) }
            compose.onNodeWithText(LIVE_ANSWER_FAILED).assertDoesNotExist()
            compose.onNodeWithText("音声だけの回答です。").assertIsDisplayed()
        } finally { f.close() }
    }

    @Test fun turningOffCancelsTheOldOnNoticeAndItsEchoCannotBecomeAQuestion() {
        val voice = NoticeVoice(); val f = Fixture(noticeVoice = voice); f.show()
        try {
            f.say("カメラをつけて")
            compose.waitUntil(5_000) { voice.queued.isNotEmpty() || 1 in voice.playing }
            compose.runOnIdle { assertTrue("Camera status must not enter the reply queue", voice.queued.isEmpty()) }
            f.say("オンです。")
            f.say("オフです。")
            compose.runOnIdle { assertTrue("Spoken camera status must not be sent to the model", f.requests.isEmpty()) }
            val old = f.recognition.next()
            compose.onNodeWithTag("live-camera-toggle").performClick()
            compose.waitUntil(5_000) { 1 in voice.released && !f.camera.enabled }
            compose.runOnIdle { old.result.complete(ChatLiveSpeechResult.Recognized("カメラをつけて")) }
            compose.waitUntil(5_000) { f.recognition.started.last() !== old }
            compose.onNodeWithTag("live-camera-state").assertTextContains("OFF", substring = true)
            compose.runOnIdle {
                assertEquals(listOf(true, false), f.transitions)
                assertFalse(f.camera.enabled); assertTrue(f.requests.isEmpty())
                assertTrue(voice.queued.isEmpty()); assertEquals(0, voice.stops)
                assertEquals(listOf(1), voice.playing)
            }
        } finally { f.close() }
    }

    @Test fun voiceOffWorksWhileAnOnNoticeIsPlayingWithoutEchoCancellation() {
        val voice = NoticeVoice(); val f = Fixture(noticeVoice = voice); f.show()
        try {
            f.say("カメラをつけて")
            compose.waitUntil(5_000) { 1 in voice.playing }
            f.say("ラミィ、カメラをオフにして", echoSafe = false)
            compose.waitUntil(5_000) { !f.camera.enabled && 1 in voice.released }
            compose.onNodeWithTag("live-camera-state").assertTextContains("OFF", substring = true)
            compose.runOnIdle {
                assertEquals(listOf(true, false), f.transitions)
                assertTrue(f.requests.isEmpty()); assertEquals(0, voice.stops)
            }
        } finally { f.close() }
    }

    @Test fun leavingTheAppCancelsItsCameraNoticeWithoutStoppingReplySpeech() {
        val voice = NoticeVoice(); val f = Fixture(noticeVoice = voice); f.show()
        try {
            f.say("カメラをつけて")
            compose.waitUntil(5_000) { 1 in voice.playing }
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            compose.waitUntil(5_000) { 1 in voice.released }
            assertEquals(listOf(1), voice.playing)
            assertEquals(listOf(1), voice.released)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.runOnIdle { assertEquals(0, voice.stops); assertEquals(listOf(1), voice.playing) }
        } finally {
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            f.close()
        }
    }

    @Test fun voiceControlsDoNotInterruptTheAnswerAndOffRevokesThePreview() {
        val f = Fixture(initiallyBusy = true); f.show()
        try {
            f.say("カメラをつけて")
            compose.waitUntil(5_000) { f.camera.ready }
            val old = f.camera.epoch
            f.say("ラミィ、カメラを切って")
            compose.waitUntil(5_000) { !f.camera.enabled && f.releases == 1 }
            compose.runOnIdle {
                f.camera.offer(ChatLiveCameraFrame(byteArrayOf(2), SystemClock.elapsedRealtime()), old)
                assertTrue(f.camera.frames(0, SystemClock.elapsedRealtime()).isEmpty())
                assertEquals(listOf(true, false), f.transitions); assertEquals(0, f.interrupts); assertTrue(f.requests.isEmpty())
                assertTrue("A changed camera generation must not start a disposable extra recognizer", f.recognition.started.groupBy { it.epoch }.values.all { it.size == 1 })
            }
        } finally { f.close() }
    }

    @Test fun cameraFailureStillAcceptsVoiceAndHasAnAudioOnlyExit() {
        val f = Fixture(); f.show()
        try {
            compose.onNodeWithTag("live-camera-toggle").performClick()
            compose.waitUntil(5_000) { f.camera.ready }
            compose.runOnIdle { f.camera.fail("カメラを利用できませんでした。", f.camera.epoch) }
            compose.onNodeWithTag("live-camera-continue-audio").assertIsDisplayed()
            f.say("カメラを切って")
            compose.waitUntil(5_000) { !f.camera.enabled }
            f.say("今日の予定を相談したい")
            compose.waitUntil(5_000) { f.requests.size == 1 }
            compose.runOnIdle { assertTrue(f.requests.single().second.isEmpty()) }
        } finally { f.close() }
    }

    @Test fun ambiguousVisualRequestRequiresConsentAndQuotesCannotReactivateCamera() {
        val f = Fixture(); f.show()
        try {
            f.say("これ何？")
            compose.onNodeWithTag("live-camera-notice").assertTextContains("オンにして見ますか", substring = true)
            compose.runOnIdle { assertFalse(f.camera.enabled); assertEquals(0, f.binds); assertTrue(f.requests.isEmpty()) }
            f.say("はい")
            compose.waitUntil(5_000) { f.camera.ready }
            compose.onNodeWithTag("live-camera-toggle").performClick()
            compose.waitUntil(5_000) { !f.camera.enabled }
            f.say("『カメラをつけて』と言って")
            compose.waitUntil(5_000) { f.requests.isNotEmpty() }
            compose.runOnIdle { assertFalse(f.camera.enabled); assertEquals(1, f.binds) }
        } finally { f.close() }
    }

    @Test fun switchingCameraRevokesAnOldUtteranceAndUsesOnlyTheNewFrames() {
        val f = Fixture(); f.show()
        try {
            compose.onNodeWithTag("live-camera-toggle").performClick()
            compose.waitUntil(5_000) { f.camera.ready }
            val old = f.recognition.next()
            compose.runOnIdle {
                old.callbacks.onSpeechStart(); old.callbacks.onSpeechEnd()
            }
            compose.onNodeWithTag("live-camera-toggle").performClick()
            compose.onNodeWithTag("live-camera-toggle").performClick()
            compose.waitUntil(5_000) { f.camera.ready && f.binds == 2 }
            compose.runOnIdle { old.result.complete(ChatLiveSpeechResult.Recognized("古い画像の質問")) }
            f.say("今の画像を説明して")
            compose.waitUntil(5_000) { f.requests.size == 1 }
            compose.runOnIdle {
                assertEquals("今の画像を説明して", f.requests.single().first)
                assertArrayEquals(byteArrayOf(2), f.requests.single().second.single().jpeg)
            }
        } finally { f.close() }
    }

    @Test fun textOnlyModelsRejectCameraOnWithoutLosingTheVoiceSession() {
        val f = Fixture(cameraAvailable = false); f.show()
        try {
            f.say("カメラをつけて")
            compose.onNodeWithTag("live-camera-notice").assertTextContains("このモデルではカメラ入力を使えません", substring = true)
            f.say("音声で質問します")
            compose.waitUntil(5_000) { f.requests.size == 1 }
            compose.runOnIdle { assertEquals(0, f.binds); assertFalse(f.camera.enabled) }
        } finally { f.close() }
    }

    @Test fun manualTogglesKeepTheMicrophoneSessionAndNeverSpeakAfterAnswers() {
        val voice = NoticeVoice(); val f = Fixture(noticeVoice = voice); f.show()
        try {
            val capture = f.recognition.next()
            repeat(5) {
                compose.onNodeWithTag("live-camera-toggle").performClick()
                compose.waitUntil(5_000) { f.camera.ready }
                compose.runOnIdle { f.busy = true; f.speaking = true }
                compose.runOnIdle { f.busy = false; f.speaking = false }
                compose.onNodeWithTag("live-camera-toggle").performClick()
            }
            compose.runOnIdle {
                assertFalse(capture.closed); assertEquals(1, f.recognition.started.size)
                assertTrue(voice.prepared.isEmpty()); assertTrue(voice.playing.isEmpty())
            }
            compose.runOnIdle { capture.say("今日の予定を相談したい") }
            compose.waitUntil(5_000) { f.requests.size == 1 }
            compose.runOnIdle { assertTrue(f.requests.single().second.isEmpty()) }
        } finally { f.close() }
    }

    @Test fun freshSpeechAfterAManualSwitchWorksButEarlierCommandsCannotUndoIt() {
        val f = Fixture(); f.show()
        try {
            val first = f.recognition.next() // Keep the microphone opened while camera was OFF.
            compose.onNodeWithTag("live-camera-toggle").performClick()
            compose.waitUntil(5_000) { f.camera.ready }
            compose.runOnIdle { first.say("カメラを切って") }
            compose.waitUntil(5_000) { !f.camera.enabled }
            val earlier = f.recognition.next()
            compose.runOnIdle { earlier.callbacks.onSpeechStart() }
            compose.onNodeWithTag("live-camera-toggle").performClick()
            compose.waitUntil(5_000) { f.camera.ready }
            compose.onNodeWithTag("live-camera-toggle").performClick()
            compose.runOnIdle { earlier.result.complete(ChatLiveSpeechResult.Recognized("カメラをつけて")) }
            compose.waitUntil(5_000) { f.recognition.started.last() !== earlier }
            compose.runOnIdle { assertFalse(f.camera.enabled); assertTrue(f.requests.isEmpty()) }
            f.say("カメラをつけて")
            compose.waitUntil(5_000) { f.camera.ready }
            f.say("カメラを切って")
            compose.waitUntil(5_000) { !f.camera.enabled }
        } finally { f.close() }
    }

    @Test fun aVoiceControlDuringAnAnswerCannotAddADelayedStatusAfterIt() {
        val voice = NoticeVoice(); val f = Fixture(initiallyBusy = true, noticeVoice = voice); f.show()
        try {
            compose.runOnIdle { f.speaking = true }
            f.say("カメラをつけて")
            compose.waitUntil(5_000) { f.camera.ready }
            compose.runOnIdle { f.busy = false; f.speaking = false }
            repeat(3) {
                compose.runOnIdle { f.busy = true; f.speaking = true }
                compose.runOnIdle { f.busy = false; f.speaking = false }
            }
            compose.runOnIdle { assertTrue(voice.prepared.isEmpty()); assertTrue(voice.playing.isEmpty()) }
        } finally { f.close() }
    }

    @Test fun anAnnouncedVoiceControlDoesNotRepeatAfterTtsOrPreviewRecovery() {
        val voice = NoticeVoice(); val f = Fixture(noticeVoice = voice); f.show()
        try {
            f.say("カメラをつけて")
            compose.waitUntil(5_000) { 1 in voice.playing }
            compose.runOnIdle { f.busy = true; f.speaking = true }
            compose.waitUntil(5_000) { 1 in voice.released }
            compose.runOnIdle { f.busy = false; f.speaking = false }
            compose.runOnIdle {
                f.camera.clearFrames(f.camera.epoch)
                f.camera.offer(ChatLiveCameraFrame(byteArrayOf(2), SystemClock.elapsedRealtime()), f.camera.epoch)
            }
            compose.runOnIdle { assertEquals(listOf(1), voice.playing); assertEquals(listOf("オンです。"), voice.prepared) }
        } finally { f.close() }
    }

    @Test fun transientRecognitionFailuresRecoverTwiceAndThenOfferManualRetry() {
        val f = Fixture(); f.show()
        try {
            repeat(3) {
                val capture = f.recognition.next()
                compose.runOnIdle { capture.result.complete(ChatLiveSpeechResult.Failed("一時的な認識エラー", true)) }
            }
            compose.onNodeWithTag("chat-live-conversation-retry").assertIsDisplayed()
            compose.onNodeWithTag("live-camera-toggle").performClick()
            compose.runOnIdle { assertEquals(3, f.recognition.started.size) }
            compose.onNodeWithTag("chat-live-conversation-retry").performClick()
            f.say("カメラを切って")
            f.say("音声で質問します")
            compose.waitUntil(5_000) { f.requests.size == 1 }
        } finally { f.close() }
    }

    @Test fun throttledRecognitionRecoversAcrossSeveralTurnsInTheSameConversation() {
        val f = Fixture(); f.show()
        try {
            val questions = listOf("朝の散歩について教えて", "歩きやすい靴を教えて", "雨の日はどうしたらいいですか")
            val throttled = ChatLiveSpeechRecognizer.errorResult(android.speech.SpeechRecognizer.ERROR_TOO_MANY_REQUESTS)
            for ((index, question) in questions.withIndex()) {
                val capture = f.recognition.next()
                compose.runOnIdle { capture.result.complete(throttled) }
                compose.onNodeWithTag("chat-live-conversation-retry").assertDoesNotExist()
                f.say(question)
                compose.waitUntil(5_000) { f.requests.size == index + 1 }
            }
            compose.runOnIdle { assertEquals(questions, f.requests.map { it.first }) }
        } finally { f.close() }
    }

    @Test fun permanentRecognitionFailuresDoNotAutomaticallyRetry() {
        val f = Fixture(); f.show()
        try {
            val capture = f.recognition.next()
            compose.runOnIdle { capture.result.complete(ChatLiveSpeechResult.Failed("マイクの許可が必要です。")) }
            compose.onNodeWithTag("chat-live-conversation-retry").assertIsDisplayed()
            compose.runOnIdle { assertEquals(1, f.recognition.started.size) }
        } finally { f.close() }
    }
}
