package io.github.ninbyo02.lami.ui.screens.home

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
