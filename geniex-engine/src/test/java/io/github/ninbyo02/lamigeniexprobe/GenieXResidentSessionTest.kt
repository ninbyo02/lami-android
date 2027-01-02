package io.github.ninbyo02.lamigeniexprobe

import com.geniex.sdk.bean.LlmStreamResult
import com.geniex.sdk.bean.ProfilingData
import java.io.File
import java.nio.file.attribute.FileTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GenieXResidentSessionTest {
    @Test fun confirmedStopDropsLateTokensAndWaitsForTheProducerBeforeReuse() = runTest {
        val nativeReturn = CompletableDeferred<Unit>()
        val engine = FakeEngine()
        engine.answer = {
            flow {
                emit(LlmStreamResult.Token("first"))
                engine.stopCalled.await()
                emit(LlmStreamResult.Token("late"))
                emit(FINISHED)
                nativeReturn.await()
            }
        }
        val session = session(engine)
        val stop = CompletableDeferred<Unit>()
        val chunks = mutableListOf<String>()
        val request = async { session.generate(stop) { chunks.add(it) } }
        runCurrent()
        stop.complete(Unit)
        runCurrent()

        engine.answer = ::completedAnswer
        val next = async { session.generate() }
        runCurrent()
        assertEquals(listOf("first"), chunks)
        assertEquals(1, engine.stopCalls)
        assertEquals(0, engine.resets)
        assertFalse(request.isCompleted)

        nativeReturn.complete(Unit)
        assertTrue(runCatching { request.await() }.exceptionOrNull() is CancellationException)
        val result = next.await()
        assertTrue(result.modelReused)
        assertEquals("next", result.text)
        assertEquals(1, engine.resets)
        assertEquals(0, engine.closes)
    }

    @Test fun failedStopDelaysDisposalUntilNativeReturnAndLoadsAFreshEngine() = runTest {
        val stopFailure = IllegalStateException("stop returned failure")
        val closing = CompletableDeferred<Unit>()
        val nativeReturn = CompletableDeferred<Unit>()
        val engine = FakeEngine(stop = { Result.failure(stopFailure) }).apply {
            answer = {
                flow {
                    try {
                        emit(LlmStreamResult.Token("first"))
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) {
                            closing.complete(Unit)
                            nativeReturn.await()
                        }
                    }
                }
            }
        }
        val session = session(engine, FakeEngine())
        val stop = CompletableDeferred<Unit>()
        val request = async { session.generate(stop) }
        runCurrent()
        stop.complete(Unit)
        closing.await()

        val next = async { session.generate() }
        runCurrent()
        assertEquals(0, engine.closes)
        assertFalse(next.isCompleted)

        nativeReturn.complete(Unit)
        val failure = runCatching { request.await() }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertTrue(failure.diagnostics().any { it === stopFailure })
        assertEquals(1, engine.closes)
        assertEquals(0, engine.resets)
        val result = next.await()
        assertFalse(result.modelReused)
        assertEquals("next", result.text)
    }

    @Test fun thrownSdkStopAndCloseErrorsStillDetachTheEngine() = runTest {
        val stopFailure = IllegalArgumentException("SDK stop threw")
        val closeFailure = IllegalStateException("SDK close threw")
        val engine = FakeEngine(stop = { throw stopFailure }, closeFailure = closeFailure).apply {
            answer = { flow { awaitCancellation() } }
        }
        val session = session(engine, FakeEngine())
        val stop = CompletableDeferred<Unit>()
        val request = async { session.generate(stop) }
        runCurrent()
        stop.complete(Unit)
        val failure = runCatching { request.await() }.exceptionOrNull()

        assertTrue(failure is CancellationException)
        assertTrue(failure.diagnostics().any { it === stopFailure })
        assertTrue(failure.diagnostics().any { it === closeFailure })
        assertEquals(1, engine.closes)
        assertEquals(0, engine.resets)
        assertFalse(session.generate().modelReused)
    }

    @Test fun sdkErrorDuringCancellationInvalidatesTheEngine() = runTest {
        val sdkFailure = IllegalStateException("SDK generation failed")
        val engine = FakeEngine().apply {
            answer = {
                flow {
                    stopCalled.await()
                    emit(LlmStreamResult.Error(sdkFailure))
                }
            }
        }
        val session = session(engine, FakeEngine())
        val stop = CompletableDeferred<Unit>()
        val request = async { session.generate(stop) }
        runCurrent()
        stop.complete(Unit)
        val failure = runCatching { request.await() }.exceptionOrNull()

        assertTrue(failure is CancellationException)
        assertTrue(failure.diagnostics().any { it === sdkFailure })
        assertEquals(1, engine.closes)
        assertFalse(session.generate().modelReused)
    }

    @Test fun acceptedStopWithoutTerminalCallbackInvalidatesTheEngine() = runTest {
        val engine = FakeEngine().apply { answer = { flow { awaitCancellation() } } }
        val session = session(engine, FakeEngine())
        val stop = CompletableDeferred<Unit>()
        val request = async { session.generate(stop) }
        runCurrent()
        stop.complete(Unit)
        advanceUntilIdle()
        val failure = runCatching { request.await() }.exceptionOrNull()

        assertTrue(failure is CancellationException)
        assertTrue(failure.diagnostics().any { it is TimeoutCancellationException })
        assertEquals(1, engine.closes)
        assertFalse(session.generate().modelReused)
    }

    @Test fun cancellingTheCallerAlsoStopsAndDiscardsTheEngine() = runTest {
        val engine = FakeEngine().apply { answer = { flow { awaitCancellation() } } }
        val session = session(engine, FakeEngine())
        val request = async { session.generate() }
        runCurrent()
        request.cancelAndJoin()

        assertEquals(1, engine.stopCalls)
        assertEquals(1, engine.closes)
        assertFalse(session.generate().modelReused)
    }

    @Test fun replacingAFileAtTheSamePathOpensTheVerifiedVersionAgain() = runTest {
        val engine = FakeEngine()
        var version = MODEL_VERSION
        val session = session(engine, FakeEngine(), findModel = { verifiedModel(version) { version } })

        assertFalse(session.generate().modelReused)
        assertTrue(session.generate().modelReused)
        version = version.copy(inode = 2)

        assertFalse(session.generate().modelReused)
        assertEquals(1, engine.closes)
    }

    @Test fun aModelChangedDuringNativeOpenIsDiscardedBeforeStreaming() = runTest {
        val engine = FakeEngine().apply { answer = { error("An outdated session must not generate") } }
        var version = MODEL_VERSION
        val session = session(engine, FakeEngine(), findModel = { verifiedModel(version) { version } }) {
            version = version.copy(inode = 2)
        }

        val failure = runCatching { session.generate() }.exceptionOrNull()
        assertTrue(failure is GenieXResidentSession.MissingModelException)
        assertEquals(1, engine.closes)
        assertFalse(session.generate().modelReused)
    }

    private fun Throwable?.diagnostics(): Sequence<Throwable> =
        generateSequence(this) { it.cause }.flatMap { sequenceOf(it) + it.suppressed.asSequence() }

    private fun TestScope.session(
        vararg engines: FakeEngine,
        findModel: suspend (() -> Unit) -> Lfm3ModelPolicy.VerifiedModel? = { verifiedModel() },
        onOpen: () -> Unit = {},
    ): GenieXResidentSession {
        val available = engines.iterator()
        return GenieXResidentSession(
            openEngine = { _, _ ->
                onOpen()
                available.next()
            },
            findModel = findModel,
            dispatcher = StandardTestDispatcher(testScheduler),
            nowMs = { testScheduler.currentTime },
        )
    }

    private suspend fun GenieXResidentSession.generate(
        stop: CompletableDeferred<Unit> = CompletableDeferred(),
        onChunk: (String) -> Unit = {},
    ) = generate(ComputeTarget.CPU, listOf(TURN), 8, stop, onChunk)

    private class FakeEngine(
        private val stop: () -> Result<Unit> = { Result.success(Unit) },
        private val closeFailure: Throwable? = null,
    ) : GenieXResidentSession.Engine {
        var answer: () -> Flow<LlmStreamResult> = ::completedAnswer
        val stopCalled = CompletableDeferred<Unit>()
        var resets = 0
            private set
        var stopCalls = 0
            private set
        var closes = 0
            private set

        override suspend fun reset() { resets++ }

        override suspend fun stream(turns: List<GenieXResidentSession.Turn>, maxTokens: Int) = answer()

        override suspend fun stopStream(): Result<Unit> {
            stopCalls++
            stopCalled.complete(Unit)
            return stop()
        }

        override fun close() {
            closes++
            closeFailure?.let { throw it }
        }
    }

    private companion object {
        val MODEL_VERSION = FileTime.fromMillis(1_000).let { Lfm3ModelPolicy.FileVersion(1, 1, 10, it, it) }
        val TURN = GenieXResidentSession.Turn("user", "Short test prompt")
        val FINISHED = LlmStreamResult.Completed(ProfilingData(0.0, 0.0, 0.0, 0.0, 1, 1, 0.0, 0.0, 0, 0, "eos"))

        fun completedAnswer() = flowOf(LlmStreamResult.Token("next"), FINISHED)

        fun verifiedModel(
            version: Lfm3ModelPolicy.FileVersion = MODEL_VERSION,
            currentVersion: () -> Lfm3ModelPolicy.FileVersion = { version },
        ) = Lfm3ModelPolicy.VerifiedModel(File("test-model.gguf"), version, currentVersion)
    }
}
