package io.github.ninbyo02.lami.ui.screens.home

import android.os.SystemClock
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Message
import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LocalOfficialStreamingCancellationTest {
    @Test
    fun successfulGenerationClosesConversationBeforeEngineWithoutCancelling() = runTest {
        val engine = FakeEngine { flowOf(Message.model("途中"), Message.model("です")) }
        val partials = mutableListOf<String>()

        val result = requireNotNull(runStreaming(engine, onPartial = partials::add))

        assertEquals(listOf("途中", "途中です"), partials)
        assertEquals("途中です", result.response)
        assertEquals(2, result.partialCount)
        assertEquals(
            startCalls + listOf("conversation.close", "engine.close"),
            engine.calls,
        )
        val closeSummary = requireNotNull(result.closeLifecycleSummary)
        assertTrue(closeSummary.successReturned)
        assertEquals("success", closeSummary.conversationOutcome?.status)
        assertEquals("success", closeSummary.engineOutcome?.status)
    }

    @Test
    fun userCancellationRejectsEvenANonCooperativeLateNativeChunk() = runTest {
        var lateChunkAttempts = 0
        val engine = FakeEngine {
            // Simulate a native producer that still delivers a chunk while its own
            // callback context is active, even after the owning request was cancelled.
            object : Flow<Message> {
                override suspend fun collect(collector: FlowCollector<Message>) {
                    collector.emit(Message.model("途中"))
                    try {
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) {
                            lateChunkAttempts++
                            collector.emit(Message.model("遅延"))
                        }
                    }
                }
            }
        }
        val partials = mutableListOf<String>()
        val request = launch { runStreaming(engine, onPartial = partials::add) }

        runCurrent()
        assertEquals(listOf("途中"), partials)
        request.cancelAndJoin()

        assertTrue(request.isCancelled)
        assertEquals(1, lateChunkAttempts)
        assertEquals(listOf("途中"), partials)
        assertEquals(startCalls + cancelAndCloseCalls, engine.calls)
    }

    @Test
    fun cancellationStillCleansUpWhenNativeFlowReturnsNormallyAfterStop() = runTest {
        val engine = FakeEngine {
            object : Flow<Message> {
                override suspend fun collect(collector: FlowCollector<Message>) {
                    collector.emit(Message.model("途中"))
                    try {
                        awaitCancellation()
                    } catch (_: CancellationException) {
                        // The native producer may finish quietly after a stop request.
                    }
                }
            }
        }
        val partials = mutableListOf<String>()
        val request = launch { runStreaming(engine, onPartial = partials::add) }

        runCurrent()
        assertEquals(listOf("途中"), partials)
        request.cancelAndJoin()

        assertTrue(request.isCancelled)
        assertEquals(listOf("途中"), partials)
        assertEquals(startCalls + cancelAndCloseCalls, engine.calls)
    }

    @Test
    fun timeoutCancelsAndClosesBeforeReturning() = runTest {
        val engine = FakeEngine {
            flow {
                emit(Message.model("途中"))
                awaitCancellation()
            }
        }
        val partials = mutableListOf<String>()

        val result = runStreaming(engine, timeoutMs = 100, onPartial = partials::add)

        assertNull(result)
        assertEquals(100L, testScheduler.currentTime)
        assertEquals(listOf("途中"), partials)
        assertEquals(startCalls + cancelAndCloseCalls, engine.calls)
    }

    @Test
    fun exceptionFromNativeFlowCancelsAndClosesBothResources() = runTest {
        val engine = FakeEngine {
            flow {
                emit(Message.model("途中"))
                error("native stream failed")
            }
        }
        val partials = mutableListOf<String>()
        val traces = mutableListOf<String>()

        val result = runStreaming(engine, onPartial = partials::add, appendTrace = traces::add)

        assertNull(result)
        assertEquals(listOf("途中"), partials)
        assertEquals(startCalls + cancelAndCloseCalls, engine.calls)
        assertTrue(traces.any { it == "UPSTREAM official-direct failed IllegalStateException" })
    }

    @Test
    fun exceptionStartingGenerationCancelsAndClosesBothResources() = runTest {
        val engine = FakeEngine { error("sendMessageAsync failed") }
        val partials = mutableListOf<String>()

        assertNull(runStreaming(engine, onPartial = partials::add))
        assertTrue(partials.isEmpty())
        assertEquals(startCalls + cancelAndCloseCalls, engine.calls)
    }

    @Test
    fun exceptionDeliveringPartialCancelsAndClosesBothResources() = runTest {
        val engine = FakeEngine { flowOf(Message.model("途中"), Message.model("続き")) }
        val partials = mutableListOf<String>()

        val result = runStreaming(engine, onPartial = {
            partials += it
            error("UI callback failed")
        })

        assertNull(result)
        assertEquals(listOf("途中"), partials)
        assertEquals(startCalls + cancelAndCloseCalls, engine.calls)
    }

    @Test
    fun cancellationExceptionPropagatesEvenWhenCancelAndConversationCloseThrow() = runTest {
        val engine = FakeEngine(
            cancelFailure = IllegalStateException("cancel failed"),
            conversationCloseFailure = IllegalStateException("conversation close failed"),
        ) {
            throw CancellationException("native stop")
        }
        val traces = mutableListOf<String>()

        val failure = runCatching {
            runStreaming(engine, appendTrace = traces::add)
        }.exceptionOrNull()

        assertTrue(failure is CancellationException)
        assertEquals("native stop", failure?.message)
        assertEquals(startCalls + cancelAndCloseCalls, engine.calls)
        assertTrue(traces.any { it.startsWith("UPSTREAM official-direct cancelProcess failed") })
        assertTrue(traces.any { it.contains("label=conversation status=failed") })
        assertTrue(traces.any { it.contains("label=engine status=success") })
    }

    @Test
    fun cancellationDuringImagePrefillClosesResourcesWithoutSending() = runTest {
        lateinit var request: Job
        val engine = FakeEngine(onConversationCreated = { request.cancel() }) {
            error("a cancelled prefill must not start generation")
        }

        request = launch { runStreaming(engine, imageFilePaths = listOf("/fake-image.jpg")) }
        request.join()

        assertTrue(request.isCancelled)
        assertEquals(startCalls.dropLast(1) + cancelAndCloseCalls, engine.calls)
    }

    @Test
    fun imageInitializationFailureDoesNotCloseUninitializedEngine() = runTest {
        val engine = FakeEngine(initializeFailure = IllegalStateException("init failed")) {
            error("initialization must complete before sending")
        }

        assertNull(runStreaming(engine, imageFilePaths = listOf("/fake-image.jpg")))
        assertEquals(listOf("engine.create", "engine.initialize"), engine.calls)
    }

    private suspend fun TestScope.runStreaming(
        engine: FakeEngine,
        timeoutMs: Long = 60_000,
        imageFilePaths: List<String> = emptyList(),
        onPartial: (String) -> Unit = {},
        appendTrace: (String) -> Unit = {},
    ): LocalOfficialFlowStreamingResult? {
        val runner = DefaultLocalStreamingRunner<LocalOfficialFlowStreamingResult?>(
            timeoutMs = timeoutMs,
            dispatcher = StandardTestDispatcher(testScheduler),
        ) { prompt, modelPath, _, _, cacheDirPath, context, initialTurns, partial ->
            runOfficialLiteRtLmDirect(
                prompt = prompt,
                localImageFilePaths = imageFilePaths,
                modelPath = requireNotNull(modelPath),
                cacheDirPath = requireNotNull(cacheDirPath),
                mediaPipeProbeContext = context,
                preferredBackendDryRunSetting = PreferredBackendDryRunSetting.CPU,
                initialTurns = initialTurns,
                startElapsedMs = SystemClock.elapsedRealtime(),
                onPartial = partial,
                appendTrace = appendTrace,
                createEngine = {
                    engine.calls += "engine.create"
                    engine
                },
            )
        }
        return runner.run(
            prompt = "test",
            localBaseModelFilePath = "/fake-model.litertlm",
            localBaseModelDisplayName = "fake model",
            cacheDirPath = "/fake-cache",
            onPartial = onPartial,
        )
    }

    private val startCalls = listOf(
        "engine.create",
        "engine.initialize",
        "conversation.create",
        "conversation.send",
    )
    private val cancelAndCloseCalls = listOf(
        "conversation.cancel",
        "conversation.close",
        "engine.close",
    )

    private class FakeEngine(
        private val initializeFailure: Throwable? = null,
        private val onConversationCreated: () -> Unit = {},
        private val cancelFailure: Throwable? = null,
        private val conversationCloseFailure: Throwable? = null,
        private val messages: () -> Flow<Message>,
    ) : LocalOfficialStreamingEngine {
        val calls = mutableListOf<String>()
        private var initialized = false

        override val resource = AutoCloseable { calls += "engine.close" }

        override fun initialize() {
            calls += "engine.initialize"
            initializeFailure?.let { throw it }
            initialized = true
        }

        override fun isInitialized(): Boolean = initialized

        override fun createConversation(config: ConversationConfig): LocalOfficialStreamingConversation {
            calls += "conversation.create"
            onConversationCreated()
            return object : LocalOfficialStreamingConversation {
                override val resource = AutoCloseable {
                    calls += "conversation.close"
                    conversationCloseFailure?.let { throw it }
                }

                override fun sendMessageAsync(prompt: String, imageFilePaths: List<String>): Flow<Message> {
                    calls += "conversation.send"
                    return messages()
                }

                override fun cancelProcess() {
                    calls += "conversation.cancel"
                    cancelFailure?.let { throw it }
                }
            }
        }
    }
}
