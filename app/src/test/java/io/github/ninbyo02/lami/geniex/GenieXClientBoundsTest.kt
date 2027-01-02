package io.github.ninbyo02.lami.geniex

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GenieXClientBoundsTest {
    private val route = GenieXRoute(GenieXModel("test.gguf", "/test.gguf", canRequestNpu = false), ComputeTarget.CPU)
    private val turns = listOf(GenieXTurn("user", "test"))

    @Test
    fun aFullBurstKeepsEveryChunkAndCompletionEvenBeforeTheReaderStarts() = runBlocking {
        val chunks = List(GenieXOutputBudget.MAX_CHUNKS) {
            it.toString().padStart(GenieXOutputBudget.MAX_OUTPUT_CHARS / GenieXOutputBudget.MAX_CHUNKS, '0')
        }
        val responseText = chunks.joinToString("")
        val binding = RequestBinding { callback ->
            chunks.forEach(callback::onToken)
            callback.onFinished(responseText, "eos", 1, chunks.size.toLong(), 1)
        }
        val received = mutableListOf<String>()

        val reply = GenieXClient(binding).generateChatReplyTraced(route, turns, {}) { received += it }

        assertEquals(chunks, received)
        assertEquals(responseText, reply.text)
        assertEquals("eos", reply.completion?.finishReason)
        assertEquals(emptyList<Long>(), binding.cancelled)
        assertEquals(1, binding.unbinds)
    }

    @Test
    fun exceedingAnyStreamLimitSurfacesAnErrorAndCancelsTheRequest() {
        val oversizedStreams: List<(IGenieXCallback) -> Unit> = listOf(
            { it.onToken("x".repeat(GenieXOutputBudget.MAX_CHUNK_CHARS + 1)) },
            { callback -> repeat(GenieXOutputBudget.MAX_CHUNKS + 1) { callback.onToken("x") } },
            { callback ->
                val chunk = "x".repeat(GenieXOutputBudget.MAX_CHUNK_CHARS)
                repeat(GenieXOutputBudget.MAX_OUTPUT_CHARS / chunk.length) { callback.onToken(chunk) }
                callback.onToken("x")
            },
            { it.onFinished("x".repeat(GenieXOutputBudget.MAX_OUTPUT_CHARS + 1), "eos", 1, 1, 1) },
        )
        for (emit in oversizedStreams) {
            val binding = RequestBinding { callback ->
                emit(callback)
                callback.onFinished("late", "eos", 1, 1, 1)
            }
            assertThrows(GenieXOutputLimitExceeded::class.java) {
                runBlocking { GenieXClient(binding).generate(route, turns) {} }
            }
            assertEquals(listOf(binding.requestId), binding.cancelled)
            assertEquals(1, binding.unbinds)
        }
    }

    @Test
    fun stoppingAfterTheFirstChunkCancelsAndUnbindsOnce() = runBlocking {
        val binding = RequestBinding { it.onToken("途中") }
        val received = CompletableDeferred<String>()
        withTimeout(5_000L) {
            val reply = async { GenieXClient(binding).generate(route, turns) { received.complete(it) } }
            assertEquals("途中", received.await())
            reply.cancelAndJoin()
        }
        assertEquals(listOf(binding.requestId), binding.cancelled)
        assertEquals(Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT, binding.bindFlags)
        assertEquals(1, binding.unbinds)
    }

    private class RequestBinding(emit: (IGenieXCallback) -> Unit) : ContextWrapper(RuntimeEnvironment.getApplication()) {
        var requestId: Long? = null
        val cancelled = mutableListOf<Long>()
        var bindFlags = 0
        var unbinds = 0
        private val binder = object : IGenieXService.Stub() {
            override fun generate(
                id: Long, model: String, projector: String, compute: String,
                history: String, owner: Long, tokens: Int, callback: IGenieXCallback,
            ) {
                requestId = id
                emit(callback)
            }

            override fun cancel(id: Long) { cancelled += id }
            override fun getLoadedContextTokens(modelPath: String) = 0
            override fun probeToolCalling(id: Long, model: String, compute: String, callback: IGenieXCallback) = Unit
            override fun prepareResident(owner: Long, model: String, projector: String, compute: String) = Unit
            override fun releaseResident(owner: Long) = Unit
        }

        override fun bindService(service: Intent, connection: ServiceConnection, flags: Int): Boolean {
            bindFlags = flags
            connection.onServiceConnected(requireNotNull(service.component), binder)
            return true
        }

        override fun unbindService(connection: ServiceConnection) { unbinds++ }
    }
}
