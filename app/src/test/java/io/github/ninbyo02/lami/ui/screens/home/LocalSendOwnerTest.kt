package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LocalSendOwnerTest {
    @Test
    fun `repeat send cannot reserve while the first send is starting`() = runTest {
        val owner = LocalSendOwner()
        val accepted = request(1L)
        val saved = mutableListOf<LocalSendRequest>()
        val started = mutableListOf<LocalSendRequest>()

        assertTrue(owner.reserve(accepted))
        val job = owner.createJob(this, accepted, onFinished = {}) {
            owner.awaitInferenceStart(accepted, { accepted.destination }) { saved += accepted }
            started += accepted
        }
        assertFalse(owner.reserve(request(2L)))
        job.start()
        runCurrent()

        assertSame(accepted, owner.request)
        assertEquals(listOf(accepted), saved)
        assertTrue(started.isEmpty())
        assertFalse(owner.reserve(request(3L)))

        advanceTimeBy(50)
        runCurrent()

        assertEquals(listOf(accepted), saved)
        assertEquals(listOf(accepted), started)
        assertNull(owner.request)
    }

    @Test
    fun `switching chats during startup preserves the recorded input and prevents inference`() = runTest {
        val owner = LocalSendOwner()
        val accepted = request(1L, chatId = 10)
        var destination = accepted.destination
        val savedChats = mutableListOf<Int>()
        val answerChats = mutableListOf<Int>()
        assertTrue(owner.reserve(accepted))
        val job = owner.createJob(this, accepted, onFinished = {}) {
            owner.awaitInferenceStart(accepted, { destination }) { savedChats += accepted.chatId }
            answerChats += accepted.chatId
        }
        job.start()
        runCurrent()

        // The current destination changes before the Compose cancellation effect is scheduled.
        destination = destination.copy(chatId = 20)
        advanceTimeBy(50)
        runCurrent()

        assertTrue(job.isCancelled)
        assertEquals(listOf(10), savedChats)
        assertTrue(answerChats.isEmpty())
        assertNull(owner.request)
    }

    @Test
    fun `changing models cancels the request and holds ownership until cleanup completes`() = runTest {
        val owner = LocalSendOwner()
        val accepted = request(1L)
        val replacement = request(2L, modelPath = "other.task")
        val cleanedUp = CompletableDeferred<Unit>()
        assertTrue(owner.reserve(accepted))
        val job = owner.createJob(this, accepted, onFinished = {}) {
            try {
                owner.awaitInferenceStart(accepted, { accepted.destination }) { }
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { cleanedUp.await() }
            }
        }
        job.start()
        runCurrent()

        assertSame(job, owner.cancelUnless(replacement.destination))
        runCurrent()
        assertTrue(job.isCancelled)
        assertFalse(owner.isCurrent(accepted, accepted.destination))
        assertFalse(owner.reserve(replacement))

        cleanedUp.complete(Unit)
        runCurrent()
        assertTrue(owner.reserve(replacement))
    }

    @Test
    fun `a late callback cannot update a later request in the same chat and model`() = runTest {
        val owner = LocalSendOwner()
        val first = request(1L)
        val second = request(2L)
        assertTrue(owner.reserve(first))
        owner.createJob(this, first, onFinished = {}) {}.start()
        runCurrent()

        assertTrue(owner.reserve(second))
        val job = owner.createJob(this, second, onFinished = {}) { awaitCancellation() }
        job.start()
        runCurrent()

        assertFalse(owner.isCurrent(first, second.destination))
        assertTrue(owner.isCurrent(second, second.destination))
        job.cancel()
        runCurrent()
    }

    private fun request(id: Long, chatId: Int = 10, modelPath: String = "model.task") = LocalSendRequest(
        id = id,
        destination = LocalSendDestination(
            chatId,
            LocalSendModel(
                composerPath = modelPath,
                selectedPath = modelPath,
                npuPath = null,
                fallbackPath = modelPath,
                backend = PreferredBackendDryRunSetting.GPU,
                npuRoute = NpuStandardRouteMode.OFF,
            ),
        ),
        draft = "question",
        prompt = "question",
        history = emptyList(),
    )
}
