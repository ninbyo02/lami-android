package io.github.ninbyo02.lami.geniex

import com.geniex.sdk.bean.LlmStreamResult
import com.geniex.sdk.bean.ProfilingData
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GenieXStreamingTest {
    @Test fun exceedingTheOutputBudgetStopsTheSdkProducer() = runBlocking {
        var stopped = false
        val budget = GenieXOutputBudget()
        val result = runCatching {
            consumeGenieXStream(flow {
                emit(LlmStreamResult.Token("x".repeat(GenieXOutputBudget.MAX_CHUNK_CHARS + 1)))
                awaitCancellation()
            }, GENIEX_DEFAULT_MAX_OUTPUT_TOKENS, { stopped = true }, budget::recordChunk)
        }
        assertTrue(result.exceptionOrNull() is GenieXOutputLimitExceeded)
        assertTrue(stopped)
    }

    @Test fun sdkBurstLongerThanTheOldLimitDoesNotDropTokensWithASlowConsumer() = runBlocking {
        var stopped = false
        val output = StringBuilder()
        val profile = ProfilingData(10.0, 0.0, 10.0, 20.0, 900, 1100, 1.0, 1.0, 0, 0, "eos")
        val result = consumeGenieXStream(callbackFlow {
            repeat(1100) { check(trySend(LlmStreamResult.Token("$it,")).isSuccess) }
            check(trySend(LlmStreamResult.Completed(profile)).isSuccess)
            close()
            awaitClose {}
        }, GENIEX_CHAT_MAX_OUTPUT_TOKENS, { stopped = true }) {
            delay(1)
            output.append(it)
        }
        assertEquals((0 until 1100).joinToString("", postfix = "") { "$it," }, output.toString())
        assertEquals(profile, result)
        assertFalse(stopped)
    }

    @Test fun tokensReachTheCallerBeforeTheCompletionEvent() = runBlocking {
        val gotToken = CompletableDeferred<Unit>()
        val mayFinish = CompletableDeferred<Unit>()
        val task = async {
            consumeGenieXStream(flow {
                emit(LlmStreamResult.Token("最初の文。"))
                mayFinish.await()
                emit(LlmStreamResult.Completed(ProfilingData(0.0, 0.0, 0.0, 0.0, 1, 1, 0.0, 0.0, 0, 0, "eos")))
            }, GENIEX_CHAT_MAX_OUTPUT_TOKENS, {}) { gotToken.complete(Unit) }
        }
        gotToken.await()
        assertFalse(task.isCompleted)
        mayFinish.complete(Unit)
        task.await()
        assertTrue(task.isCompleted)
    }

    @Test fun cancellingALongReplyStillStopsTheNativeStream() = runBlocking {
        var stopped = false
        val gotToken = CompletableDeferred<Unit>()
        val task = async {
            consumeGenieXStream(flow {
                emit(LlmStreamResult.Token("途中"))
                CompletableDeferred<Unit>().await()
            }, GENIEX_CHAT_MAX_OUTPUT_TOKENS, { stopped = true }) { gotToken.complete(Unit) }
        }
        gotToken.await()
        task.cancelAndJoin()
        assertTrue(stopped)
    }
}
