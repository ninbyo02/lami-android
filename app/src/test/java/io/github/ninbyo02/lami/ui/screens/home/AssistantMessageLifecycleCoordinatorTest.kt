package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.db.dao.ChatUnavailableException
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.entity.MessageErrorCode
import io.github.ninbyo02.lami.db.entity.MessageStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AssistantMessageLifecycleCoordinatorTest {
    @Test
    fun `GPU acquisition timeout owns failure even if watchdog wakes before persistence`() = runTest {
        val fixture = gpuTimeoutFixture()
        launch {
            val result = runCancellableGpuOperation<Unit>(100, StandardTestDispatcher(testScheduler)) {
                awaitCancellation()
            }
            assertTrue(result.timedOut)
            assertTrue(fixture.timeout.claimOperationTimeout())
            assertTrue(fixture.timeout.rejectsCallbacks)
            delay(20)
            assertEquals(GpuRouteCompletionOwner.OPERATION_TIMEOUT, fixture.timeout.claimRunResult())
            assertTrue(fixture.persist(GpuRouteCompletionOwner.OPERATION_TIMEOUT, "engine_create_timeout"))
        }
        launch {
            delay(110)
            assertFalse(fixture.timeout.claimWatchdogTimeout())
            assertFalse(fixture.persist(GpuRouteCompletionOwner.WATCHDOG_TIMEOUT, "gpu_watchdog_timeout"))
        }
        advanceUntilIdle()
        fixture.assertFailed("engine_create_timeout")
    }

    @Test
    fun `GPU generation timeout saves the original row after a partial disables the watchdog`() = runTest {
        val fixture = gpuTimeoutFixture()
        var receivedPartial = false
        launch {
            delay(100)
            if (!receivedPartial && fixture.timeout.claimWatchdogTimeout()) {
                fixture.persist(GpuRouteCompletionOwner.WATCHDOG_TIMEOUT, "gpu_watchdog_timeout")
            }
        }
        launch {
            val result = runCancellableGpuOperation<Unit>(120, StandardTestDispatcher(testScheduler)) {
                delay(20)
                assertTrue(fixture.lifecycle.checkpoint(fixture.messageId, "partial"))
                receivedPartial = true
                awaitCancellation()
            }
            assertTrue(result.timedOut)
            assertTrue(fixture.timeout.claimOperationTimeout())
            assertEquals(GpuRouteCompletionOwner.OPERATION_TIMEOUT, fixture.timeout.claimRunResult())
            assertTrue(fixture.persist(GpuRouteCompletionOwner.OPERATION_TIMEOUT, "first_token_timeout"))
        }
        advanceUntilIdle()
        assertTrue(receivedPartial)
        assertTrue(fixture.timeout.rejectsCallbacks)
        assertFalse(fixture.lifecycle.checkpoint(fixture.messageId, "late partial"))
        fixture.assertFailed("first_token_timeout")
    }

    @Test
    fun `GPU watchdog owns failure while the operation returns a late timeout`() = runTest {
        val fixture = gpuTimeoutFixture()
        launch {
            delay(100)
            assertTrue(fixture.timeout.claimWatchdogTimeout())
            delay(30)
            assertTrue(fixture.persist(GpuRouteCompletionOwner.WATCHDOG_TIMEOUT, "gpu_watchdog_timeout"))
        }
        launch {
            val result = runCancellableGpuOperation<Unit>(120, StandardTestDispatcher(testScheduler)) {
                awaitCancellation()
            }
            assertTrue(result.timedOut)
            assertFalse(fixture.timeout.claimOperationTimeout())
            assertEquals(GpuRouteCompletionOwner.WATCHDOG_TIMEOUT, fixture.timeout.claimRunResult())
            assertFalse(fixture.persist(GpuRouteCompletionOwner.OPERATION_TIMEOUT, "engine_create_timeout"))
        }
        advanceUntilIdle()
        assertTrue(fixture.timeout.watchdogOwnsTimeout)
        fixture.assertFailed("gpu_watchdog_timeout")
    }

    @Test
    fun `simultaneous GPU timeouts persist exactly one failure in either scheduling order`() = runTest {
        val owners = listOf(GpuRouteCompletionOwner.OPERATION_TIMEOUT, GpuRouteCompletionOwner.WATCHDOG_TIMEOUT)
        for (order in listOf(owners, owners.reversed())) {
            val fixture = gpuTimeoutFixture()
            for (owner in order) {
                launch {
                    delay(100)
                    val claimed = fixture.claim(owner)
                    delay(10)
                    assertEquals(claimed, fixture.persist(owner, owner.name))
                }
            }
            advanceUntilIdle()
            fixture.assertFailed(order.first().name)
            assertFalse(fixture.persist(order.first(), "duplicate timeout"))
            fixture.assertFailed(order.first().name)
        }
    }

    @Test
    fun `stop before GPU timeout persistence leaves the original row cancelled`() = runTest {
        for (owner in listOf(GpuRouteCompletionOwner.OPERATION_TIMEOUT, GpuRouteCompletionOwner.WATCHDOG_TIMEOUT)) {
            val fixture = gpuTimeoutFixture()
            launch {
                delay(100)
                assertTrue(fixture.claim(owner))
                delay(50)
                assertFalse(fixture.persist(owner, owner.name))
            }
            launch {
                delay(110)
                assertTrue(fixture.stop().terminalTransitionApplied)
            }
            advanceUntilIdle()
            assertEquals(MessageStatus.CANCELLED, fixture.store.messages.getValue(fixture.messageId).status)
            assertEquals(MessageErrorCode.USER_CANCELLED, fixture.store.messages.getValue(fixture.messageId).errorCode)
            assertEquals(1, fixture.store.messages.size)
            assertEquals(0, fixture.store.calls.count { it == "fail:${fixture.messageId}" })
        }
    }

    @Test
    fun `stop during GPU timeout persistence cannot interrupt the winning terminal write`() = runTest {
        for (owner in listOf(GpuRouteCompletionOwner.OPERATION_TIMEOUT, GpuRouteCompletionOwner.WATCHDOG_TIMEOUT)) {
            val fixture = gpuTimeoutFixture()
            val writerEntered = CompletableDeferred<Unit>()
            val writer = launch {
                assertTrue(fixture.claim(owner))
                fixture.persist(owner, owner.name) {
                    writerEntered.complete(Unit)
                    delay(50)
                }
            }
            writerEntered.await()
            writer.cancel()
            val cancellation = async { fixture.stop() }
            advanceUntilIdle()
            assertTrue(writer.isCancelled)
            assertEquals(AssistantMessageLifecycleExecutionOutcome.KEPT_EXISTING, cancellation.await().outcome)
            fixture.assertFailed(owner.name)
        }
    }

    @Test
    fun `accepted GPU result closes the watchdog race before ordinary completion`() = runTest {
        val fixture = gpuTimeoutFixture()
        assertEquals(GpuRouteCompletionOwner.RUN_RESULT, fixture.timeout.claimRunResult())
        delay(100)
        assertFalse(fixture.timeout.claimWatchdogTimeout())
        assertFalse(fixture.timeout.claimOperationTimeout())
        assertFalse(fixture.timeout.rejectsCallbacks)
        assertFalse(fixture.persist(GpuRouteCompletionOwner.WATCHDOG_TIMEOUT, "late timeout"))
        assertTrue(fixture.lifecycle.complete(fixture.messageId, message(text = "answer")).terminalTransitionApplied)
        assertEquals(MessageStatus.COMPLETED, fixture.store.messages.getValue(fixture.messageId).status)
        assertEquals("answer", fixture.store.messages.getValue(fixture.messageId).message)
        assertEquals(1, fixture.store.messages.size)
    }

    private suspend fun gpuTimeoutFixture(): GpuTimeoutFixture {
        val store = FakeAssistantMessageLifecycleStore()
        val lifecycle = AssistantMessageLifecycleCoordinator(store)
        val placeholder = lifecycle.upsertPlaceholder(null, message(text = ""), nowEpochMs = 200L)
        return GpuTimeoutFixture(store, lifecycle, requireNotNull(placeholder.messageId))
    }

    private class GpuTimeoutFixture(
        val store: FakeAssistantMessageLifecycleStore,
        val lifecycle: AssistantMessageLifecycleCoordinator,
        val messageId: Int,
    ) {
        private val mutex = Mutex()
        private var current = true
        val timeout = GpuRouteTimeoutController(messageId, mutex)

        fun claim(owner: GpuRouteCompletionOwner): Boolean = when (owner) {
            GpuRouteCompletionOwner.OPERATION_TIMEOUT -> timeout.claimOperationTimeout()
            GpuRouteCompletionOwner.WATCHDOG_TIMEOUT -> timeout.claimWatchdogTimeout()
            GpuRouteCompletionOwner.RUN_RESULT -> error("Not a timeout owner")
        }

        suspend fun persist(owner: GpuRouteCompletionOwner, reason: String, beforeWrite: suspend () -> Unit = {}): Boolean =
            timeout.persistTimeout(owner, isCurrent = { current }) { id ->
                beforeWrite()
                val payload = store.messages.getValue(id).copy(
                    message = GPU_EXPERIMENTAL_TIMEOUT_MESSAGE,
                    localSourceSummary = reason,
                )
                val result = lifecycle.fail(id, payload, nowEpochMs = 300L)
                assertEquals(AssistantMessageLifecycleExecutionOutcome.APPLIED, result.outcome)
            }

        suspend fun stop(): AssistantMessageLifecycleExecutionResult {
            current = false
            return mutex.withLock { lifecycle.cancel(messageId) }
        }

        fun assertFailed(reason: String) {
            val saved = store.messages.getValue(messageId)
            assertEquals(MessageStatus.FAILED, saved.status)
            assertEquals(MessageErrorCode.GENERATION_FAILED, saved.errorCode)
            assertEquals(GPU_EXPERIMENTAL_TIMEOUT_MESSAGE, saved.message)
            assertEquals(reason, saved.localSourceSummary)
            assertEquals(1, store.messages.size)
            assertEquals(1, store.calls.count { it == "fail:$messageId" })
        }
    }

    @Test
    fun `late callbacks for a deleted chat lose ownership without saving another row`() = runBlocking {
        val store = FakeAssistantMessageLifecycleStore().apply { chatExists = false }
        val coordinator = AssistantMessageLifecycleCoordinator(store)

        val placeholder = coordinator.upsertPlaceholder(null, message(text = "partial"), nowEpochMs = 200L)
        val completed = coordinator.complete(null, message(text = "late answer"))
        val failed = coordinator.fail(null, message(text = "late failure"), nowEpochMs = 300L)

        for (result in listOf(placeholder, completed, failed)) {
            assertEquals(AssistantMessageLifecycleExecutionOutcome.LOST_RACE, result.outcome)
            assertNull(result.messageId)
            assertFalse(result.mutationApplied)
        }
        assertTrue(store.messages.isEmpty())
    }

    @Test
    fun `server requests after native completion keep separate preparation failures streaming and final answers`() = runBlocking {
        val store = FakeAssistantMessageLifecycleStore()
        val coordinator = AssistantMessageLifecycleCoordinator(store)
        val controller = AssistantGenerationSessionController()
        controller.start(100L, 1)
        controller.setStreamingOwner(AssistantGenerationSession.StreamingOwner.NPU_NATIVE)
        val nativeInitial = coordinator.upsertPlaceholder(null, message(text = ""), nowEpochMs = 200L)
        val nativeId = requireNotNull(nativeInitial.messageId)
        controller.claimMessage(nativeId)
        controller.beginFinalizing()
        coordinator.complete(nativeId, message(text = "native answer").copy(completionTokens = 27))
        controller.complete(nativeId)
        val nativeSaved = requireNotNull(store.messages[nativeId])

        // A server failure can occur before its placeholder has been prepared. It must not
        // resolve to the previous NPU request's completed row merely because the chat is shared.
        controller.start(101L, 1)
        assertTrue(controller.session?.genericUiOwnsPersistence == true)
        assertTrue(controller.acceptsStreamingUpdate(101L))
        assertNull(controller.messageIdForFinalization(1, null))
        val failed = coordinator.fail(controller.messageIdForFinalization(1, null),
            message(text = "server preparation failed"), nowEpochMs = 300L)
        val failedId = requireNotNull(failed.messageId)
        assertTrue(failedId != nativeId)
        assertEquals(MessageStatus.FAILED, store.messages[failedId]?.status)
        assertEquals(nativeSaved, store.messages[nativeId])

        // The following server request claims its own placeholder and can persist streaming
        // updates through the ordinary GENERIC_UI owner before completing that same new row.
        controller.start(102L, 1)
        val prepared = coordinator.upsertPlaceholder(null, message(text = ""), nowEpochMs = 400L)
        val serverId = requireNotNull(prepared.messageId)
        controller.claimMessage(serverId)
        assertTrue(controller.session?.genericUiOwnsPersistence == true)
        assertTrue(controller.acceptsStreamingUpdate(102L))
        val partial = coordinator.upsertPlaceholder(serverId, message(text = "server partial"), nowEpochMs = 500L)
        assertTrue(partial.placeholderOwnershipReady)
        val answer = coordinator.complete(controller.messageIdForFinalization(1, serverId),
            message(text = "server answer").copy(completionTokens = 5))
        assertEquals(serverId, answer.messageId)
        assertEquals("server answer", store.messages[serverId]?.message)
        assertEquals(5, store.messages[serverId]?.completionTokens)
        assertEquals(nativeSaved, store.messages[nativeId])
        assertEquals("server preparation failed", store.messages[failedId]?.message)
        assertEquals(3, store.messages.size)
        assertEquals(3, store.calls.count { it == "insert" })
    }

    @Test
    fun `native completion keeps one row and original statistics after UI ownership release and later finalizers`() = runBlocking {
        val store = FakeAssistantMessageLifecycleStore()
        val coordinator = AssistantMessageLifecycleCoordinator(store)
        val controller = AssistantGenerationSessionController()
        controller.start(requestId = 90L, chatId = 1)
        controller.setStreamingOwner(AssistantGenerationSession.StreamingOwner.NPU_NATIVE)
        val placeholder = coordinator.upsertPlaceholder(null, message(text = ""), nowEpochMs = 200L)
        val id = requireNotNull(placeholder.messageId)
        controller.claimMessage(id)
        assertFalse(controller.session?.genericUiOwnsPersistence == true)
        controller.beginFinalizing()
        val native = coordinator.complete(
            controller.messageIdForFinalization(1, id),
            message(text = "native answer").copy(completionTokens = 27, generationTimeMs = 1_200L,
                tokensPerSecond = 2.25, localSourceSummary = "native source"),
        )
        controller.complete(requireNotNull(native.messageId))
        val saved = requireNotNull(store.messages[id])
        assertEquals(27, saved.completionTokens)
        assertEquals(1_200L, saved.generationTimeMs)
        assertEquals(2.25, requireNotNull(saved.tokensPerSecond), 0.0)

        // The streaming UI has released its ID, but the generation still owns the completed row.
        val legacy = coordinator.complete(controller.messageIdForFinalization(1, null),
            message(text = "native answer").copy(completionTokens = 99))
        val cleanupFailure = coordinator.fail(controller.messageIdForFinalization(1, null),
            message(text = "cleanup failed"), nowEpochMs = 300L)
        assertEquals(AssistantMessageLifecycleExecutionOutcome.KEPT_EXISTING, legacy.outcome)
        assertEquals(AssistantMessageLifecycleExecutionOutcome.KEPT_EXISTING, cleanupFailure.outcome)
        assertEquals(saved, store.messages[id])
        assertEquals(1, store.messages.size)
        assertEquals(1, store.calls.count { it == "insert" })
        assertEquals(1, store.calls.count { it == "complete:$id" })
        assertFalse(controller.acceptsStreamingUpdate(90L))
        val late = coordinator.upsertPlaceholder(controller.messageIdForFinalization(1, null),
            message(text = "late partial"), nowEpochMs = 400L)
        assertFalse(late.placeholderOwnershipReady)
        assertEquals(saved, store.messages[id])
        assertEquals(1, store.messages.size)
    }

    @Test
    fun `new native request can persist the same answer while other chats never inherit its completed row`() = runBlocking {
        val store = FakeAssistantMessageLifecycleStore()
        val coordinator = AssistantMessageLifecycleCoordinator(store)
        val controller = AssistantGenerationSessionController()
        val ids = mutableListOf<Int>()
        repeat(2) { request ->
            controller.start(requestId = request.toLong(), chatId = 1)
            controller.setStreamingOwner(AssistantGenerationSession.StreamingOwner.NPU_NATIVE)
            assertNull(controller.messageIdForFinalization(1, null))
            val initial = coordinator.upsertPlaceholder(null, message(text = ""), nowEpochMs = 200L + request)
            val id = requireNotNull(initial.messageId)
            controller.claimMessage(id)
            controller.beginFinalizing()
            val complete = coordinator.complete(controller.messageIdForFinalization(1, id), message(text = "same answer"))
            controller.complete(requireNotNull(complete.messageId))
            ids += id
        }
        assertEquals(2, ids.distinct().size)
        assertEquals(2, store.messages.size)
        assertTrue(store.messages.values.all { it.message == "same answer" && it.status == MessageStatus.COMPLETED })
        assertNull(controller.messageIdForFinalization(2, null))
        assertEquals(99, controller.messageIdForFinalization(2, 99))
    }

    @Test
    fun `new placeholder is inserted and promoted to generating`() = runBlocking {
        val store = FakeAssistantMessageLifecycleStore()
        val coordinator = AssistantMessageLifecycleCoordinator(store)

        val result = coordinator.upsertPlaceholder(
            existingMessageId = null,
            placeholderPayload = message(text = "partial"),
            nowEpochMs = 200L,
        )

        assertEquals(AssistantMessageLifecycleAction.INSERT_PENDING, result.action)
        assertEquals(AssistantMessageLifecycleExecutionOutcome.APPLIED, result.outcome)
        assertTrue(result.placeholderOwnershipReady)
        assertEquals("partial", result.persistedText)
        assertEquals(MessageStatus.GENERATING, store.messages[result.messageId]?.status)
        assertEquals(listOf("insert", "mark-generating:${result.messageId}"), store.calls)
    }

    @Test
    fun `existing generating placeholder is reusable lifecycle ownership`() = runBlocking {
        val store = FakeAssistantMessageLifecycleStore().apply {
            messages[9] = message(id = 9, text = "", status = MessageStatus.GENERATING)
        }
        val coordinator = AssistantMessageLifecycleCoordinator(store)

        val result = coordinator.upsertPlaceholder(
            existingMessageId = 9,
            placeholderPayload = message(text = ""),
            nowEpochMs = 180L,
        )

        assertEquals(AssistantMessageLifecycleAction.KEEP_EXISTING, result.action)
        assertEquals(AssistantMessageLifecycleExecutionOutcome.KEPT_EXISTING, result.outcome)
        assertTrue(result.placeholderOwnershipReady)
        assertFalse(shouldRecoverAssistantPlaceholderOwnership(9, result))
        assertEquals(MessageStatus.GENERATING, result.existingStatus)
        assertEquals(listOf("get:9"), store.calls)
    }

    @Test
    fun `existing pending placeholder is promoted even when text is unchanged`() = runBlocking {
        val store = FakeAssistantMessageLifecycleStore().apply {
            messages[10] = message(id = 10, text = "", status = MessageStatus.PENDING)
        }
        val coordinator = AssistantMessageLifecycleCoordinator(store)

        val result = coordinator.upsertPlaceholder(
            existingMessageId = 10,
            placeholderPayload = message(text = ""),
            nowEpochMs = 190L,
        )

        assertEquals(AssistantMessageLifecycleAction.UPDATE_IN_FLIGHT, result.action)
        assertEquals(AssistantMessageLifecycleExecutionOutcome.APPLIED, result.outcome)
        assertTrue(result.placeholderOwnershipReady)
        assertEquals(MessageStatus.GENERATING, store.messages[10]?.status)
        assertEquals(listOf("get:10", "mark-generating:10", "update-generating:10"), store.calls)
    }

    @Test
    fun `terminal placeholder cannot be reused as lifecycle ownership`() = runBlocking {
        val store = FakeAssistantMessageLifecycleStore().apply {
            messages[11] = message(id = 11, text = "", status = MessageStatus.COMPLETED)
        }
        val coordinator = AssistantMessageLifecycleCoordinator(store)

        val result = coordinator.upsertPlaceholder(
            existingMessageId = 11,
            placeholderPayload = message(text = ""),
            nowEpochMs = 195L,
        )

        assertEquals(AssistantMessageLifecycleExecutionOutcome.KEPT_EXISTING, result.outcome)
        assertFalse(result.placeholderOwnershipReady)
        assertTrue(shouldRecoverAssistantPlaceholderOwnership(11, result))
        assertEquals(MessageStatus.COMPLETED, result.existingStatus)
    }

    @Test
    fun `placeholder start failure is terminalized by the coordinator`() = runBlocking {
        val store = FakeAssistantMessageLifecycleStore().apply {
            markGeneratingResult = false
        }
        val coordinator = AssistantMessageLifecycleCoordinator(store)

        val result = coordinator.upsertPlaceholder(
            existingMessageId = null,
            placeholderPayload = message(text = "partial"),
            nowEpochMs = 200L,
        )

        assertEquals(AssistantMessageLifecycleExecutionOutcome.START_FAILED, result.outcome)
        assertFalse(result.placeholderOwnershipReady)
        assertEquals("Failed to start local generation", result.persistedText)
        val stored = store.messages[result.messageId]
        assertEquals(MessageStatus.FAILED, stored?.status)
        assertEquals(MessageErrorCode.GENERATION_FAILED, stored?.errorCode)
        assertEquals("Failed to start local generation", stored?.message)
    }

    @Test
    fun `stream update losing the terminal race does not overwrite the row`() = runBlocking {
        val store = FakeAssistantMessageLifecycleStore().apply {
            messages[10] = message(id = 10, text = "partial", status = MessageStatus.GENERATING)
            updateGeneratingResult = false
        }
        val coordinator = AssistantMessageLifecycleCoordinator(store)

        val result = coordinator.upsertPlaceholder(
            existingMessageId = 10,
            placeholderPayload = message(text = "late partial"),
            nowEpochMs = 300L,
        )

        assertEquals(AssistantMessageLifecycleExecutionOutcome.LOST_RACE, result.outcome)
        assertFalse(result.mutationApplied)
        assertEquals("partial", store.messages[10]?.message)
        assertEquals(MessageStatus.GENERATING, store.messages[10]?.status)
    }

    @Test
    fun `completion executes transition and overlays inference metadata`() = runBlocking {
        val store = FakeAssistantMessageLifecycleStore().apply {
            messages[20] = message(id = 20, text = "partial", status = MessageStatus.GENERATING)
        }
        val coordinator = AssistantMessageLifecycleCoordinator(store)
        val payload = message(text = "answer").copy(
            completionTokens = 8,
            tokensPerSecond = 16.0,
            finishReason = "stop",
        )

        val result = coordinator.complete(
            existingMessageId = 20,
            finalPayload = payload,
        )

        assertEquals(AssistantMessageLifecycleExecutionOutcome.APPLIED, result.outcome)
        assertTrue(result.terminalTransitionApplied)
        val stored = store.messages[20]
        assertEquals(MessageStatus.COMPLETED, stored?.status)
        assertNull(stored?.errorCode)
        assertEquals("answer", stored?.message)
        assertEquals(8, stored?.completionTokens)
        assertEquals(16.0, stored?.tokensPerSecond ?: 0.0, 0.0)
        assertEquals("stop", stored?.finishReason)
        assertTrue(store.calls.contains("complete:20"))
        assertTrue(store.calls.contains("update:20"))
    }

    @Test
    fun `terminal completion is kept without any persistence mutation`() = runBlocking {
        val store = FakeAssistantMessageLifecycleStore().apply {
            messages[30] = message(id = 30, text = "terminal", status = MessageStatus.COMPLETED)
        }
        val coordinator = AssistantMessageLifecycleCoordinator(store)

        val result = coordinator.complete(
            existingMessageId = 30,
            finalPayload = message(text = "late answer"),
        )

        assertEquals(AssistantMessageLifecycleExecutionOutcome.KEPT_EXISTING, result.outcome)
        assertFalse(result.terminalTransitionApplied)
        assertEquals("terminal", result.persistedText)
        assertEquals(listOf("get:30"), store.calls)
        assertEquals("terminal", store.messages[30]?.message)
    }

    @Test
    fun `failure executes one terminal transition and overlays diagnostics`() = runBlocking {
        val store = FakeAssistantMessageLifecycleStore().apply {
            messages[40] = message(id = 40, text = "partial", status = MessageStatus.PENDING)
        }
        val coordinator = AssistantMessageLifecycleCoordinator(store)
        val payload = message(text = "Generation failed").copy(
            finishReason = "empty_after_sanitize",
            localSourceSummary = "route_family=npu_standard",
        )

        val result = coordinator.fail(
            existingMessageId = 40,
            failurePayload = payload,
            nowEpochMs = 500L,
        )

        assertEquals(AssistantMessageLifecycleExecutionOutcome.APPLIED, result.outcome)
        assertTrue(result.terminalTransitionApplied)
        val stored = store.messages[40]
        assertEquals(MessageStatus.FAILED, stored?.status)
        assertEquals(MessageErrorCode.GENERATION_FAILED, stored?.errorCode)
        assertEquals("Generation failed", stored?.message)
        assertEquals("empty_after_sanitize", stored?.finishReason)
        assertEquals("route_family=npu_standard", stored?.localSourceSummary)
    }

    @Test
    fun `cancellation transitions an in flight row and preserves its text`() = runBlocking {
        val store = FakeAssistantMessageLifecycleStore().apply {
            messages[44] = message(id = 44, text = "partial", status = MessageStatus.GENERATING)
        }
        val coordinator = AssistantMessageLifecycleCoordinator(store)
        val result = coordinator.cancel(existingMessageId = 44)
        assertEquals(AssistantMessageLifecycleAction.CANCEL_IN_FLIGHT, result.action)
        assertEquals(AssistantMessageLifecycleExecutionOutcome.APPLIED, result.outcome)
        assertTrue(result.terminalTransitionApplied)
        assertEquals("partial", result.persistedText)
        assertEquals(MessageStatus.CANCELLED, store.messages[44]?.status)
        assertEquals(MessageErrorCode.USER_CANCELLED, store.messages[44]?.errorCode)
        assertTrue(store.calls.contains("cancel:44"))
    }

    @Test
    fun `cancellation of a terminal row is kept without mutation`() = runBlocking {
        val store = FakeAssistantMessageLifecycleStore().apply {
            messages[45] = message(id = 45, text = "done", status = MessageStatus.COMPLETED)
        }
        val coordinator = AssistantMessageLifecycleCoordinator(store)
        val result = coordinator.cancel(existingMessageId = 45)
        assertEquals(AssistantMessageLifecycleExecutionOutcome.KEPT_EXISTING, result.outcome)
        assertFalse(result.terminalTransitionApplied)
        assertEquals(listOf("get:45"), store.calls)
        assertEquals(MessageStatus.COMPLETED, store.messages[45]?.status)
    }

    @Test
    fun `coordinator serializes concurrent terminal persistence`() = runBlocking {
        val store = FakeAssistantMessageLifecycleStore().apply {
            messages[45] = message(id = 45, text = "partial-a", status = MessageStatus.GENERATING)
            messages[46] = message(id = 46, text = "partial-b", status = MessageStatus.GENERATING)
            terminalTransitionDelayMs = 40L
        }
        val coordinator = AssistantMessageLifecycleCoordinator(store)

        coroutineScope {
            listOf(
                async {
                    coordinator.complete(
                        existingMessageId = 45,
                        finalPayload = message(text = "answer-a"),
                    )
                },
                async {
                    coordinator.complete(
                        existingMessageId = 46,
                        finalPayload = message(text = "answer-b"),
                    )
                },
            ).awaitAll()
        }

        assertEquals(1, store.maxConcurrentTerminalTransitions)
        assertEquals(MessageStatus.COMPLETED, store.messages[45]?.status)
        assertEquals(MessageStatus.COMPLETED, store.messages[46]?.status)
    }

    @Test
    fun `missing terminal row is reported after an applied transition`() = runBlocking {
        val store = FakeAssistantMessageLifecycleStore().apply {
            messages[50] = message(id = 50, text = "partial", status = MessageStatus.GENERATING)
            removeRowAfterCompletion = true
        }
        val coordinator = AssistantMessageLifecycleCoordinator(store)

        val result = coordinator.complete(
            existingMessageId = 50,
            finalPayload = message(text = "answer"),
        )

        assertEquals(AssistantMessageLifecycleExecutionOutcome.TERMINAL_ROW_MISSING, result.outcome)
        assertTrue(result.terminalTransitionApplied)
        assertEquals(50, result.messageId)
        assertEquals("answer", result.persistedText)
    }

    private class FakeAssistantMessageLifecycleStore : AssistantMessageLifecycleStore {
        val messages = linkedMapOf<Int, Message>()
        val calls = mutableListOf<String>()
        var nextId = 100
        var chatExists = true
        var markGeneratingResult = true
        var updateGeneratingResult = true
        var completeResult = true
        var cancelResult = true
        var failResult = true
        var removeRowAfterCompletion = false
        var terminalTransitionDelayMs = 0L
        var activeTerminalTransitions = 0
        var maxConcurrentTerminalTransitions = 0

        override suspend fun getMessageById(messageId: Int): Message? {
            calls += "get:$messageId"
            return messages[messageId]
        }

        override suspend fun insertAssistantMessage(message: Message): Int {
            calls += "insert"
            if (!chatExists) throw ChatUnavailableException(message.chatId)
            val id = if (message.messageID > 0) message.messageID else nextId++
            messages[id] = message.copy(messageID = id)
            return id
        }

        override suspend fun markAssistantMessageGenerating(messageId: Int): Boolean {
            calls += "mark-generating:$messageId"
            if (!markGeneratingResult) return false
            val existing = messages[messageId] ?: return false
            if (existing.status !in MessageStatus.IN_FLIGHT) return false
            messages[messageId] = existing.copy(status = MessageStatus.GENERATING)
            return true
        }

        override suspend fun updateGeneratingAssistantMessageContent(
            messageId: Int,
            message: String,
        ): Boolean {
            calls += "update-generating:$messageId"
            if (!updateGeneratingResult) return false
            val existing = messages[messageId] ?: return false
            if (existing.status != MessageStatus.GENERATING) return false
            messages[messageId] = existing.copy(message = message)
            return true
        }

        override suspend fun completeAssistantMessage(messageId: Int, message: String, originalResponse: String?): Boolean {
            calls += "complete:$messageId"
            if (!completeResult) return false
            val existing = messages[messageId] ?: return false
            if (existing.status !in MessageStatus.IN_FLIGHT) return false
            activeTerminalTransitions += 1
            maxConcurrentTerminalTransitions = maxOf(
                maxConcurrentTerminalTransitions,
                activeTerminalTransitions,
            )
            try {
                if (terminalTransitionDelayMs > 0L) delay(terminalTransitionDelayMs)
                messages[messageId] = existing.copy(
                    message = message,
                    originalResponse = originalResponse,
                    status = MessageStatus.COMPLETED,
                    errorCode = null,
                )
                if (removeRowAfterCompletion) messages.remove(messageId)
                return true
            } finally {
                activeTerminalTransitions -= 1
            }
        }

        override suspend fun cancelAssistantMessage(messageId: Int): Boolean {
            calls += "cancel:$messageId"
            if (!cancelResult) return false
            val existing = messages[messageId] ?: return false
            if (existing.status !in MessageStatus.IN_FLIGHT) return false
            messages[messageId] = existing.copy(
                status = MessageStatus.CANCELLED,
                errorCode = MessageErrorCode.USER_CANCELLED,
            )
            return true
        }

        override suspend fun failAssistantMessage(messageId: Int, message: String?): Boolean {
            calls += "fail:$messageId"
            if (!failResult) return false
            val existing = messages[messageId] ?: return false
            if (existing.status !in MessageStatus.IN_FLIGHT) return false
            messages[messageId] = existing.copy(
                message = message ?: existing.message,
                status = MessageStatus.FAILED,
                errorCode = MessageErrorCode.GENERATION_FAILED,
            )
            return true
        }

        override suspend fun updateMessage(message: Message) {
            calls += "update:${message.messageID}"
            messages[message.messageID] = message
        }
    }

    private fun message(
        id: Int = 0,
        text: String,
        status: String = MessageStatus.COMPLETED,
    ): Message = Message(
        messageID = id,
        chatId = 1,
        message = text,
        isSendbyMe = false,
        status = status,
        createdAtEpochMs = 100L,
        updatedAtEpochMs = 100L,
    )
}
