package io.github.ninbyo02.lami.assistant

import io.github.ninbyo02.lami.assistant.core.AssistantAsrAdapter
import io.github.ninbyo02.lami.assistant.core.AssistantController
import io.github.ninbyo02.lami.assistant.core.AssistantConversationAudio
import io.github.ninbyo02.lami.assistant.core.AssistantResponseAdapter
import io.github.ninbyo02.lami.assistant.core.AssistantState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantControllerConcurrencyInstrumentedTest {
    @Test fun stopDuringAudioPreparationPreventsLateListening() = runBlocking {
        val preparation = SuspendedCall()
        val audio = FakeAudio { withContext(NonCancellable) { preparation.pause() } }
        val asr = FakeAsr()
        val controller = AssistantController(asr, FakeResponse(), audio)

        val starting = launch(start = CoroutineStart.UNDISPATCHED) { controller.start() }
        val stopping = launch(start = CoroutineStart.UNDISPATCHED) { controller.stop() }
        val stoppedBeforePreparationFinished = stopping.isCompleted
        preparation.resume()
        stopping.join()
        starting.join()

        assertEquals("ASR started after the stop request", 0, asr.starts)
        assertFalse(stoppedBeforePreparationFinished)
        assertTrue(starting.isCancelled)
        assertEquals(1, audio.stops)
        assertFalse(controller.conversationActive)
        assertEquals(AssistantState.IDLE, controller.state)

        controller.start()
        assertEquals(1, asr.starts)
        assertEquals(AssistantState.LISTENING, controller.state)
        controller.stop()
    }

    @Test fun stopWaitsForChildWorkStartedByTheAsrAdapter() = runBlocking {
        val driverReady = SuspendedCall()
        var recording = false
        val asr = FakeAsr(onStart = {
            CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
                withContext(NonCancellable) { driverReady.pause() }
                ensureActive()
                recording = true
            }
        })
        val controller = AssistantController(asr, FakeResponse())

        val starting = launch(start = CoroutineStart.UNDISPATCHED) { controller.start() }
        val stopping = launch(start = CoroutineStart.UNDISPATCHED) { controller.stop() }
        val stoppedBeforeChildFinished = stopping.isCompleted
        driverReady.resume()
        stopping.join()
        starting.join()

        assertFalse("A child of the stopped start operation began recording", recording)
        assertFalse(stoppedBeforeChildFinished)
        assertTrue(starting.isCancelled)
        assertEquals(1, asr.stops)
        assertEquals(AssistantState.IDLE, controller.state)
    }

    @Test fun stopWhileAsrIsClosingPreventsLateResponse() = runBlocking {
        val closingAsr = SuspendedCall()
        val asr = FakeAsr(onStop = { withContext(NonCancellable) { closingAsr.pause() } })
        val audio = FakeAudio()
        val response = FakeResponse()
        val controller = AssistantController(asr, response, audio)
        controller.start()

        val submitting = launch(start = CoroutineStart.UNDISPATCHED) { controller.submitTranscript("old turn") }
        val stopping = launch(start = CoroutineStart.UNDISPATCHED) { controller.stop() }
        val stoppedBeforeAsrClosed = stopping.isCompleted
        closingAsr.resume()
        stopping.join()
        submitting.join()

        assertEquals("Response started after the stop request", emptyList<String>(), response.transcripts)
        assertFalse(stoppedBeforeAsrClosed)
        assertEquals(0, response.stops)
        assertEquals(1, asr.stops)
        assertEquals(1, audio.stops)
        assertEquals(AssistantState.IDLE, controller.state)
    }

    @Test fun newListeningTurnWaitsForOldResponseCleanup() = runBlocking {
        val finishingResponse = SuspendedCall()
        val response = FakeResponse {
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { finishingResponse.pause() }
            }
        }
        val asr = FakeAsr()
        val audio = FakeAudio()
        val controller = AssistantController(asr, response, audio)
        controller.start()

        val submitting = launch(start = CoroutineStart.UNDISPATCHED) { controller.submitTranscript("old turn") }
        val stopping = launch(start = CoroutineStart.UNDISPATCHED) { controller.stop() }
        try {
            assertEquals(listOf("old turn"), response.transcripts)
            controller.start()
            assertEquals("ASR restarted before the previous response cleared", 1, asr.starts)
            assertFalse(stopping.isCompleted)
        } finally {
            finishingResponse.resume()
        }
        stopping.join()
        assertTrue(submitting.isCancelled)
        assertEquals(1, response.stops)
        assertEquals(1, audio.stops)

        controller.start()
        assertEquals(2, asr.starts)
        assertEquals(AssistantState.LISTENING, controller.state)
        controller.stop()
    }

    @Test fun concurrentStopsWaitForCleanupEvenWhenFirstCallerIsCancelled() = runBlocking {
        val closingAsr = SuspendedCall()
        val asr = FakeAsr(onStart = { awaitCancellation() }, onStop = { closingAsr.pause() })
        val audio = FakeAudio()
        val controller = AssistantController(asr, FakeResponse(), audio)

        val starting = launch(start = CoroutineStart.UNDISPATCHED) { controller.start() }
        val firstStop = launch(start = CoroutineStart.UNDISPATCHED) { controller.stop() }
        try {
            withTimeout(2_000) { closingAsr.entered.await() }
            val secondStop = launch(start = CoroutineStart.UNDISPATCHED) { controller.stop() }
            firstStop.cancel()
            assertFalse(firstStop.isCompleted)
            assertFalse(secondStop.isCompleted)
            closingAsr.resume()
            firstStop.join()
            secondStop.join()
        } finally {
            closingAsr.resume()
        }

        assertTrue(starting.isCancelled)
        assertEquals(1, asr.stops)
        assertEquals(1, audio.stops)
        assertFalse(controller.conversationActive)
        assertEquals(AssistantState.IDLE, controller.state)
    }

    @Test fun partiallyStartedAsrIsReleasedAndFailedCleanupCanBeRetried() = runBlocking {
        val startFailure = IllegalStateException("ASR failed after starting")
        val stopFailure = IllegalStateException("ASR failed to stop")
        var failStop = true
        val asr = FakeAsr(onStart = { throw startFailure }, onStop = { if (failStop) throw stopFailure })
        val audio = FakeAudio()
        val controller = AssistantController(asr, FakeResponse(), audio)

        assertSame(startFailure, runCatching { controller.start() }.exceptionOrNull())
        assertEquals(1, asr.stops)
        assertEquals(1, audio.stops)
        assertEquals(listOf(stopFailure), startFailure.suppressed.toList())
        assertFalse(controller.conversationActive)
        assertEquals(AssistantState.IDLE, controller.state)

        failStop = false
        controller.stop()
        assertEquals(2, asr.stops)
        assertEquals(1, audio.stops)
    }

    private class SuspendedCall {
        val entered = CompletableDeferred<Unit>()
        private val release = CompletableDeferred<Unit>()

        suspend fun pause() {
            entered.complete(Unit)
            release.await()
        }

        fun resume() {
            release.complete(Unit)
        }
    }

    private class FakeAsr(
        private val onStart: suspend () -> Unit = {},
        private val onStop: suspend () -> Unit = {},
    ) : AssistantAsrAdapter {
        var starts = 0
        var stops = 0

        override suspend fun startListening() {
            starts++
            onStart()
        }

        override suspend fun stopListening() {
            stops++
            onStop()
        }
    }

    private class FakeAudio(private val onStart: suspend () -> Unit = {}) : AssistantConversationAudio {
        var stops = 0

        override suspend fun startConversation() = onStart()

        override suspend fun stopConversation() {
            stops++
        }
    }

    private class FakeResponse(private val onRespond: suspend () -> Unit = {}) : AssistantResponseAdapter {
        val transcripts = mutableListOf<String>()
        var stops = 0

        override suspend fun respond(transcript: String) {
            transcripts += transcript
            onRespond()
        }

        override suspend fun stopResponse() {
            stops++
        }
    }
}
