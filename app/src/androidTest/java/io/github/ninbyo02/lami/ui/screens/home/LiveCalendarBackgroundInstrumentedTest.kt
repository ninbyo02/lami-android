package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import io.github.ninbyo02.lami.skills.calendar.CalendarAgenda
import io.github.ninbyo02.lami.skills.calendar.CalendarAgendaEntry
import io.github.ninbyo02.lami.skills.calendar.GoogleCalendar
import io.github.ninbyo02.lami.skills.calendar.GoogleCalendarReader
import io.github.ninbyo02.lami.tts.LiveConversationSpeech
import io.github.ninbyo02.lami.ui.screens.settings.LiveConversationMicPreference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LiveCalendarBackgroundInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val permission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)

    @Before fun showActivity() = compose.activity.runOnUiThread {
        compose.activity.setShowWhenLocked(true)
        compose.activity.setTurnScreenOn(true)
        compose.activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private class Capture(val callbacks: ChatLiveSpeechCallbacks) {
        val result = CompletableDeferred<ChatLiveSpeechResult>()
        @Volatile var closed = false

        fun start(text: String) = runBlocking {
            callbacks.audioFeedback.onEchoCancellationReady(true)
            callbacks.onSpeechStart()
            callbacks.onPartialTranscript(text)
        }

        fun finish(text: String) {
            result.complete(ChatLiveSpeechResult.Recognized(text))
        }
    }

    private class Voice : LiveConversationSpeech {
        override val isSpeaking = MutableStateFlow(false)
        override val offlineVoiceAvailable = MutableStateFlow<Boolean?>(true)
        val spoken = mutableStateListOf<String>()

        override fun speak(text: String) {
            spoken += text
            isSpeaking.value = true
        }

        override fun stop() { isSpeaking.value = false }
        override fun shutdown() = stop()
    }

    private inner class Fixture {
        private val captures = Channel<Capture>(Channel.UNLIMITED)
        private val recognition = ChatLiveSpeechRecognition { callbacks ->
            val capture = Capture(callbacks)
            captures.send(capture)
            try { capture.result.await() } finally { capture.closed = true }
        }
        private val camera = LiveConversationCamera()
        val readFinished = CompletableDeferred<Unit>()
        val voice = Voice()
        val questions = mutableStateListOf<String>()
        val history = mutableStateListOf<CalendarAgenda>()
        var interrupts = 0
        var busy by mutableStateOf(false)
        var answer by mutableStateOf<String?>(null)
        lateinit var reading: CalendarReadingConversation

        fun show() {
            compose.setContent {
                val scope = rememberCoroutineScope()
                reading = remember {
                    CalendarReadingConversation(scope, GoogleCalendarReader { query ->
                        readFinished.await()
                        val start = query.start.atTime(9, 30).atZone(query.zone)
                        CalendarAgenda(query, 1, listOf(CalendarAgendaEntry(1,
                            GoogleCalendar(1, "予定", "test@example.invalid"), "打ち合わせ",
                            start.toInstant().toEpochMilli(), start.plusMinutes(30).toInstant().toEpochMilli())))
                    }, CalendarMessagePorts(user = { _, _, _ -> }, assistant = { _, _ -> error("Unexpected immediate reply") },
                        recordReadHistory = { _, _, agenda -> history += agenda }), { true })
                }
                DisposableEffect(reading) { onDispose { reading.close() } }
                val speaking by voice.isSpeaking.collectAsState()
                MaterialTheme {
                    ChatLiveConversationControls(ChatLiveConversationConfig(
                        enabled = true,
                        busy = busy || speaking,
                        microphone = LiveConversationMicPreference.AUTO,
                        onQuestion = { _, text, _ ->
                            questions += text
                            busy = true
                            answer = null
                            true
                        },
                        answer = answer,
                        speaking = speaking,
                        backchannelVoice = voice,
                        camera = camera,
                        onInterrupt = {
                            interrupts++
                            voice.stop()
                            busy = false
                            true
                        },
                        onCalendarQuestion = { text, intent, _ -> reading.submit(7, text, intent, deferReply = true) },
                        calendarRead = LiveCalendarReadControls(reading.pending, onDeliver = { id ->
                            reading.takeReadyReply(id)?.let { result ->
                                answer = result.text
                                voice.speak(result.speech)
                            }
                        }, onCancel = { reading.cancel(it) }),
                    ), cameraReady = true, framesAt = { _, _ -> emptyList() }, recognition = recognition,
                        retainIntentRuntime = { null })
                }
            }
        }

        fun nextCapture(): Capture {
            var result: Capture? = null
            compose.waitUntil(8_000) {
                while (true) {
                    val capture = captures.tryReceive().getOrNull() ?: break
                    if (!capture.closed) { result = capture; break }
                }
                result != null
            }
            return checkNotNull(result)
        }

        fun say(text: String) {
            val capture = nextCapture()
            val addressed = "ラミィ、$text"
            compose.runOnIdle {
                capture.start(addressed)
                capture.callbacks.onSpeechEnd()
                capture.finish(addressed)
            }
        }

        fun playOtherAnswer() = compose.runOnIdle {
            answer = "旅行には充電器を持っていきましょう。"
            voice.speak(checkNotNull(answer))
            busy = false
        }
    }

    @Test fun aDifferentQuestionGetsItsAnswerBeforeTheCalendarResultIsSpokenOnce() {
        val fixture = Fixture()
        fixture.show()
        fixture.say("来週の予定を教えて")
        compose.waitUntil(8_000) { fixture.reading.pending?.stage == CalendarReadingStage.READING }
        val other = fixture.nextCapture()
        val question = "ラミィ、旅行の持ち物を教えて"
        compose.runOnIdle { other.start(question); fixture.readFinished.complete(Unit) }
        compose.waitUntil(8_000) { fixture.reading.pending?.stage == CalendarReadingStage.READY }
        compose.runOnIdle {
            assertTrue(fixture.voice.spoken.isEmpty())
            other.callbacks.onSpeechEnd()
        }
        compose.onNodeWithText("予定の案内待ち").assertIsDisplayed()
        compose.runOnIdle {
            assertTrue(fixture.voice.spoken.isEmpty())
            other.finish(question)
        }
        compose.waitUntil(8_000) { fixture.questions.size == 1 }
        fixture.playOtherAnswer()
        compose.runOnIdle {
            assertEquals(1, fixture.voice.spoken.size)
            assertEquals(CalendarReadingStage.READY, fixture.reading.pending?.stage)
            fixture.voice.stop()
        }
        compose.waitUntil(8_000) { fixture.voice.spoken.size == 2 && fixture.history.size == 1 }
        compose.runOnIdle { fixture.voice.stop() }
        compose.runOnIdle {
            assertTrue(fixture.voice.spoken.last().contains("打ち合わせ"))
            assertEquals(2, fixture.voice.spoken.size)
        }
    }

    @Test fun aSpokenCancellationDropsTheWaitingCalendarResultWithoutStoppingTheOtherReply() {
        val fixture = Fixture()
        fixture.show()
        fixture.say("来週の予定を教えて")
        compose.waitUntil(8_000) { fixture.reading.pending?.stage == CalendarReadingStage.READING }
        fixture.say("旅行の持ち物を教えて")
        compose.waitUntil(8_000) { fixture.questions.size == 1 }
        fixture.playOtherAnswer()
        compose.runOnIdle { fixture.readFinished.complete(Unit) }
        compose.waitUntil(8_000) { fixture.reading.pending?.stage == CalendarReadingStage.READY }
        fixture.say("予定の確認をやめて")
        compose.waitUntil(8_000) { fixture.reading.pending == null }
        compose.runOnIdle {
            assertEquals(0, fixture.interrupts)
            assertTrue(fixture.voice.isSpeaking.value)
            fixture.voice.stop()
        }
        compose.runOnIdle {
            assertEquals(1, fixture.questions.size)
            assertEquals(1, fixture.voice.spoken.size)
            assertTrue(fixture.history.isEmpty())
        }
    }
}
