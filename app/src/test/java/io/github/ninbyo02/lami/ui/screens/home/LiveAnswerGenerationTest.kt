package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.viewmodels.RemoteResponseException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveAnswerGenerationTest {
    private val timeouts = LiveAnswerTimeouts(firstTextMs = 100, nextTextMs = 40, totalMs = 200)

    @Test fun aFailureBeforeTextRetriesOnceWithTheSameInput() = runTest {
        val question = "今日のニュースを教えて"
        val prompts = mutableListOf<String>()
        val reply = generateLiveAnswer(isCurrent = { true }) {
            prompts += question
            if (prompts.size == 1) throw IOException("empty response")
            "今日のニュースです。"
        }
        assertEquals(listOf(question, question), prompts)
        assertEquals("今日のニュースです。", reply)
    }

    @Test fun aBackendReconnectConsumesTheSameRetry() = runTest {
        var launches = 0
        val terminalFailure = IOException("reconnect failed")
        val failed = runCatching {
            generateLiveAnswer<String>(isCurrent = { true }) { attempt ->
                launches++
                assertTrue(attempt.retryAfter(IOException("disconnected")))
                assertFalse(attempt.retryAfter(terminalFailure))
                throw terminalFailure
            }
        }
        assertEquals(1, launches)
        val failure = failed.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(terminalFailure.message, failure?.message)
    }

    @Test fun firstTextTimeoutCancelsBothAttemptsAndTheNextTurnCanAnswer() = runTest {
        val attempts = mutableListOf<LiveAnswerAttempt>()
        var cancelled = 0
        val failure = runCatching {
            generateLiveAnswer<String>(
                isCurrent = { true }, timeouts = timeouts, cancelGeneration = { cancelled++ },
            ) { attempt ->
                attempts += attempt
                awaitCancellation()
            }
        }.exceptionOrNull() as LiveAnswerTimeoutException
        assertEquals(LiveAnswerWait.FIRST_TEXT, failure.wait)
        assertEquals(200L, currentTime)
        assertEquals(2, cancelled)
        assertEquals(2, attempts.size)
        assertTrue(attempts.none { it.publishText() })
        assertEquals("次の回答", generateLiveAnswer(isCurrent = { true }) { "次の回答" })
    }

    @Test fun aStallAfterVisibleTextEndsTheTurnWithoutRetry() = runTest {
        var retries = 0
        val failure = runCatching {
            generateLiveAnswer<String>(
                isCurrent = { true }, timeouts = timeouts, onRetry = { retries++ },
            ) { attempt ->
                delay(80)
                assertTrue(attempt.publishText())
                delay(30)
                assertTrue(attempt.publishText())
                awaitCancellation()
            }
        }.exceptionOrNull() as LiveAnswerTimeoutException
        assertEquals(LiveAnswerWait.NEXT_TEXT, failure.wait)
        assertEquals(150L, currentTime)
        assertEquals(0, retries)
    }

    @Test fun continuousTextStillHasACompletionDeadline() = runTest {
        val failure = runCatching {
            generateLiveAnswer<String>(isCurrent = { true }, timeouts = timeouts) { attempt ->
                repeat(21) {
                    delay(10)
                    attempt.publishText()
                }
                "too late"
            }
        }.exceptionOrNull() as LiveAnswerTimeoutException
        assertEquals(LiveAnswerWait.COMPLETION, failure.wait)
        assertEquals(200L, currentTime)
    }

    @Test fun aColdRemoteVisionModelCanStartAfterTheOrdinaryLiveDeadline() = runTest {
        var requests = 0
        val answer = generateLiveAnswer(
            isCurrent = { true }, timeouts = LiveAnswerTimeouts.forRemote(hasMedia = true),
        ) { attempt ->
            requests++
            delay(140_000)
            assertTrue(attempt.publishText())
            "音量設定です。"
        }
        assertEquals("音量設定です。", answer)
        assertEquals(1, requests)
        assertEquals(140_000L, currentTime)
    }

    @Test fun anExplicitBusyResponseDoesNotSubmitAnotherRequest() = runTest {
        val busy = RemoteResponseException(RemoteResponseException.Reason.GPU_BUSY, 409)
        var requests = 0
        val failure = runCatching {
            generateLiveAnswer<String>(
                isCurrent = { true },
                shouldRetry = { (it as? RemoteResponseException)?.reason != RemoteResponseException.Reason.GPU_BUSY },
            ) {
                requests++
                throw busy
            }
        }.exceptionOrNull() as RemoteResponseException
        assertEquals(RemoteResponseException.Reason.GPU_BUSY, failure.reason)
        assertEquals(409, failure.httpStatus)
        assertEquals(1, requests)
    }

    @Test fun reasoningProgressCanContinueBeyondTheFirstTextDeadline() = runTest {
        val result = generateLiveAnswer(isCurrent = { true }, timeouts = timeouts) { attempt ->
            repeat(5) {
                delay(30)
                assertTrue(attempt.reportProgress())
            }
            delay(20)
            assertTrue(attempt.publishText())
            "画面に明るさの設定があります。"
        }
        assertEquals("画面に明るさの設定があります。", result)
        assertEquals(170L, currentTime)
    }

    @Test fun aStalledReasoningStreamCanRetryBeforeAnyVisibleText() = runTest {
        var attempts = 0
        val result = generateLiveAnswer(isCurrent = { true }, timeouts = timeouts) { attempt ->
            if (++attempts == 1) {
                delay(30)
                assertTrue(attempt.reportProgress())
                awaitCancellation()
            }
            "再試行の回答"
        }
        assertEquals("再試行の回答", result)
        assertEquals(2, attempts)
        assertEquals(70L, currentTime)
    }

    @Test fun cancellationAndSupersededTurnsDoNotRetry() = runTest {
        var retries = 0
        val cancelled = runCatching {
            generateLiveAnswer<String>(isCurrent = { true }, onRetry = { retries++ }) {
                throw CancellationException("会話を終了")
            }
        }
        assertTrue(cancelled.exceptionOrNull() is CancellationException)
        var current = true
        val superseded = runCatching {
            generateLiveAnswer<String>(isCurrent = { current }, onRetry = { retries++ }) { attempt ->
                current = false
                assertFalse(attempt.publishText())
                throw IOException("old turn")
            }
        }
        assertTrue(superseded.isFailure)
        assertEquals(0, retries)
    }
}
