package io.github.ninbyo02.lami.ui.screens.home

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HaasLiveSpeechRecognitionTest {
    @Before fun setMainDispatcher() = Dispatchers.setMain(StandardTestDispatcher())
    @After fun resetMainDispatcher() = Dispatchers.resetMain()

    @Test fun quietHaasInputReceivesTheSameBoundedGainAcrossItsSamples() {
        val quiet = shortArrayOf(400, -400, 200, -200)
        val gain = normalizeHaasSpeechLevel(quiet)
        assertEquals(12.0, gain, 0.0)
        assertTrue(quiet.contentEquals(shortArrayOf(4800, -4800, 2400, -2400)))
    }

    @Test fun HaasInputGainPreservesSilenceAndDoesNotClipAnIsolatedPeak() {
        val silent = ShortArray(320) { 12 }
        assertEquals(1.0, normalizeHaasSpeechLevel(silent), 0.0)
        assertTrue(silent.all { it.toInt() == 12 })
        val input = ShortArray(320) { 100 }.also { it[0] = -20_000 }
        assertEquals(1.5, normalizeHaasSpeechLevel(input), 0.0)
        assertEquals(-30_000, input[0].toInt())
        assertEquals(150, input[1].toInt())
        val loud = shortArrayOf(8_000, -8_000)
        assertEquals(1.0, normalizeHaasSpeechLevel(loud), 0.0)
        assertTrue(loud.contentEquals(shortArrayOf(8_000, -8_000)))
    }

    @Test fun publishesAPauseHypothesisAndOnlyReturnsTheFinalTranscript() = runTest {
        val events = mutableListOf<String>()
        val source = Source { feedback, pcm ->
            speak(feedback, pcm)
            feedback.onSpeechActivity(LiveSpeechActivity(speaking = false))
        }
        var calls = 0
        HaasLiveSpeechRecognition(
            prepareEngine = {},
            transcribe = { if (++calls == 1) "これは何ですか？" else "これはどういう意味ですか？" },
            closeEngine = {}, openAudioSource = { source }, clock = { testScheduler.currentTime },
        ).use { recognizer ->
            val result = async { recognizer.recognize(callbacks(events)) }
            advanceTimeBy(400)
            runCurrent()
            assertEquals(listOf("listening", "speech", "partial:これは何ですか？"), events)
            assertFalse(result.isCompleted)
            advanceTimeBy(250)
            runCurrent()
            assertEquals(ChatLiveSpeechResult.Recognized("これはどういう意味ですか？", 0L), result.await())
            assertEquals("end", events.last())
            assertTrue(source.closed)
        }
    }

    @Test fun resumedSpeechDiscardsEvenALateNonCooperativeProbe() = runTest {
        val events = mutableListOf<String>()
        val source = Source { feedback, pcm ->
            speak(feedback, pcm)
            feedback.onSpeechActivity(LiveSpeechActivity(speaking = false))
            delay(400)
            speak(feedback, pcm)
            delay(100)
            feedback.onSpeechActivity(LiveSpeechActivity(speaking = false))
        }
        var calls = 0
        HaasLiveSpeechRecognition(
            prepareEngine = {},
            transcribe = {
                when (++calls) {
                    1 -> withContext(NonCancellable) {
                        delay(350)
                        "待って"
                    }
                    else -> "理由を教えてください。"
                }
            },
            closeEngine = {}, openAudioSource = { source }, clock = { testScheduler.currentTime },
        ).use { recognizer ->
            val result = recognizer.recognize(callbacks(events))
            assertEquals(ChatLiveSpeechResult.Recognized("理由を教えてください。", 500L), result)
            assertEquals(listOf("partial:理由を教えてください。"), events.filter { it.startsWith("partial:") })
            assertTrue(source.closed)
        }
    }

    @Test fun modelStartupFailureRequestsBackendFallbackWithoutOpeningTheMicrophone() = runTest {
        HaasLiveSpeechRecognition(
            prepareEngine = { throw IOException("model unavailable") },
            transcribe = { error("unexpected decode") }, closeEngine = {},
            openAudioSource = { error("unexpected microphone") },
        ).use { recognizer ->
            val failure = recognizer.recognize(callbacks()) as ChatLiveSpeechResult.Failed
            assertTrue(failure.backendUnavailable)
        }
    }

    @Test fun theFirstQuestionIsCapturedWhileTheColdModelIsPreparing() = runTest {
        val events = mutableListOf<String>()
        var prepared = false
        val source = Source { feedback, pcm ->
            speak(feedback, pcm)
            feedback.onSpeechActivity(LiveSpeechActivity(speaking = false))
        }
        HaasLiveSpeechRecognition(
            prepareEngine = { delay(30_000); prepared = true },
            transcribe = { assertTrue(prepared); "この画面を説明して" },
            closeEngine = {}, openAudioSource = { source }, clock = { testScheduler.currentTime },
        ).use { recognizer ->
            val result = async { recognizer.recognize(callbacks(events)) }
            advanceTimeBy(2_000)
            runCurrent()
            assertTrue(events.containsAll(listOf("listening", "speech", "end")))
            assertFalse(prepared)
            assertFalse(result.isCompleted)
            assertEquals(ChatLiveSpeechResult.Recognized("この画面を説明して", 0L), result.await())
            assertTrue(source.closed)
        }
    }

    @Test fun aBriefSpeechDetectionDoesNotDecodeNoiseIntoAQuestion() = runTest {
        val source = Source { feedback, pcm ->
            feedback.onSpeechActivity(LiveSpeechActivity(speaking = true))
            pcm(ByteArray(640), 640)
            feedback.onSpeechActivity(LiveSpeechActivity(speaking = false))
        }
        HaasLiveSpeechRecognition(
            prepareEngine = {}, transcribe = { error("Brief noise must not reach HAAS") },
            closeEngine = {}, openAudioSource = { source }, clock = { testScheduler.currentTime },
        ).use { recognizer ->
            assertEquals(ChatLiveSpeechResult.NoSpeech, recognizer.recognize(callbacks()))
            assertTrue(source.closed)
        }
    }

    @Test fun delayedSpeechConfirmationRetainsTheQuietBeginningAndTail() = runTest {
        val source = Source { feedback, pcm ->
            // The first syllable precedes speech confirmation by 600 ms.
            val beginning = ByteArray(19_200).also { it[1] = 0x20 }
            pcm(beginning, beginning.size)
            speak(feedback, pcm)
            feedback.onSpeechActivity(LiveSpeechActivity(speaking = false))
            // Preserve a trailing sound 300 ms after the VAD boundary.
            val tail = ByteArray(16_000).also { it[9_601] = 0xe0.toByte() }
            pcm(tail, tail.size)
        }
        var retainedBeginning = false
        var retainedTail = false
        HaasLiveSpeechRecognition(
            prepareEngine = {}, transcribe = { samples ->
                retainedBeginning = samples.any { it > 0 }
                retainedTail = samples.any { it < 0 }
                "この画面を説明して"
            }, closeEngine = {}, openAudioSource = { source }, clock = { testScheduler.currentTime },
        ).use { recognizer ->
            assertEquals(ChatLiveSpeechResult.Recognized("この画面を説明して", 0L), recognizer.recognize(callbacks()))
            assertTrue(retainedBeginning)
            assertTrue(retainedTail)
        }
    }

    @Test fun microphoneFailureKeepsTheSelectedBackendAndUsesNormalRecovery() = runTest {
        HaasLiveSpeechRecognition(
            prepareEngine = {}, transcribe = { error("unexpected decode") }, closeEngine = {},
            openAudioSource = { throw IOException("microphone unavailable") },
        ).use { recognizer ->
            val failure = recognizer.recognize(callbacks()) as ChatLiveSpeechResult.Failed
            assertFalse(failure.backendUnavailable)
            assertTrue(failure.retryable)
        }
    }

    @Test fun finalDecodeFailureNeverPromotesThePauseHypothesisToARequest() = runTest {
        val source = Source { feedback, pcm ->
            speak(feedback, pcm)
            feedback.onSpeechActivity(LiveSpeechActivity(speaking = false))
        }
        var calls = 0
        HaasLiveSpeechRecognition(
            prepareEngine = {}, transcribe = {
                if (++calls == 1) "これは何ですか？" else throw IOException("decoder failed")
            }, closeEngine = {}, openAudioSource = { source }, clock = { testScheduler.currentTime },
        ).use { recognizer ->
            val events = mutableListOf<String>()
            val failure = recognizer.recognize(callbacks(events)) as ChatLiveSpeechResult.Failed
            assertTrue(failure.backendUnavailable)
            assertTrue(events.contains("partial:これは何ですか？"))
            assertTrue(source.closed)
        }
    }

    @Test fun cancellationOfTheConversationDoesNotRequestBackendFallback() = runTest {
        HaasLiveSpeechRecognition(
            prepareEngine = { throw CancellationException("conversation closed") },
            transcribe = { error("unexpected decode") }, closeEngine = {},
            openAudioSource = { error("unexpected microphone") },
        ).use { recognizer ->
            val failure = runCatching { recognizer.recognize(callbacks()) }.exceptionOrNull()
            assertTrue(failure is CancellationException)
        }
    }

    private fun callbacks(events: MutableList<String> = mutableListOf()) = ChatLiveSpeechCallbacks(
        onListening = { events += "listening" }, onSpeechStart = { events += "speech" },
        onSpeechEnd = { events += "end" }, onPartialTranscript = { events += "partial:$it" },
        audioFeedback = ChatLiveSpeechAudioFeedback(),
    )

    private suspend fun speak(feedback: ChatLiveSpeechAudioFeedback, pcm: (ByteArray, Int) -> Unit) {
        feedback.onSpeechActivity(LiveSpeechActivity(speaking = true))
        val audio = ByteArray(25_600)
        pcm(audio, audio.size)
    }

    private class Source(
        private val script: suspend (ChatLiveSpeechAudioFeedback, (ByteArray, Int) -> Unit) -> Unit,
    ) : ChatLivePcmSource {
        private val ended = CompletableDeferred<Unit>()
        var closed = false
            private set

        override suspend fun stream(
            feedback: ChatLiveSpeechAudioFeedback?, onPcm: ((ByteArray, Int) -> Unit)?,
            onStarted: suspend () -> Unit,
        ) {
            onStarted()
            script(checkNotNull(feedback), checkNotNull(onPcm))
            ended.await()
        }

        override fun endInput() { ended.complete(Unit) }
        override fun close() {
            closed = true
            endInput()
        }
    }
}
