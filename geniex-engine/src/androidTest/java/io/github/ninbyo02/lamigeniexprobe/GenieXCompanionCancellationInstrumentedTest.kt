package io.github.ninbyo02.lamigeniexprobe

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lamigeniexprobe.ipc.GenieXEngineService
import io.github.ninbyo02.lamigeniexprobe.ipc.IGenieXCallback
import io.github.ninbyo02.lamigeniexprobe.ipc.IGenieXEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GenieXCompanionCancellationInstrumentedTest {
    @Test fun nextInferenceWorksAfterStopAndAfterServiceDestruction() = runBlocking {
        withTimeout(120_000) {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val interruptedByUnbind = Generation()
            Binding(context).use { binding ->
                val engine = binding.connected.await()
                assumeTrue("Install the pinned LFM3 GGUF before running the native test", engine.isModelReady())

                val stopped = Generation()
                engine.generate(1, LONG_PROMPT, 512, stopped)
                stopped.firstToken.await()
                engine.stop(1)
                assertEquals("CANCELLED", stopped.errorCode())

                val resumed = Generation()
                engine.generate(2, SHORT_PROMPT, 32, resumed)
                val metrics = resumed.result.await().getOrThrow()
                assertTrue(metrics.getInt("output_chars") > 0)
                assertTrue(metrics.getBoolean("model_reused"))

                engine.generate(3, LONG_PROMPT, 512, interruptedByUnbind)
                interruptedByUnbind.firstToken.await()
            }
            assertEquals("CANCELLED", interruptedByUnbind.errorCode())

            Binding(context).use { binding ->
                val fresh = Generation()
                binding.connected.await().generate(4, SHORT_PROMPT, 32, fresh)
                val metrics = fresh.result.await().getOrThrow()
                assertTrue(metrics.getInt("output_chars") > 0)
                assertFalse(metrics.getBoolean("model_reused"))
            }
        }
    }

    private fun IGenieXEngine.generate(id: Int, prompt: String, maxTokens: Int, callback: Generation) {
        val turns = JSONArray().put(JSONObject().put("role", "user").put("content", prompt))
        startGeneration(id, "cpu", turns.toString(), maxTokens, callback)
    }

    private class Failure(val code: String, message: String) : Exception(message)

    private class Generation : IGenieXCallback.Stub() {
        val firstToken = CompletableDeferred<Unit>()
        val result = CompletableDeferred<Result<JSONObject>>()

        override fun onToken(requestId: Int, text: String) {
            firstToken.complete(Unit)
        }

        override fun onComplete(requestId: Int, metricsJson: String) {
            firstToken.completeExceptionally(AssertionError("GenieX completed without a token"))
            result.complete(runCatching { JSONObject(metricsJson) })
        }

        override fun onError(requestId: Int, code: String, message: String) {
            val failure = Failure(code, message)
            firstToken.completeExceptionally(failure)
            result.complete(Result.failure(failure))
        }

        suspend fun errorCode() = (result.await().exceptionOrNull() as? Failure)?.code
    }

    private class Binding(private val context: Context) : ServiceConnection, AutoCloseable {
        val connected = CompletableDeferred<IGenieXEngine>()

        init {
            val intent = Intent(context, GenieXEngineService::class.java)
            check(context.bindService(intent, this, Context.BIND_AUTO_CREATE)) { "Could not bind GenieX Engine" }
        }

        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            connected.complete(IGenieXEngine.Stub.asInterface(service))
        }

        override fun onServiceDisconnected(name: ComponentName) {
            connected.completeExceptionally(IllegalStateException("GenieX Engine disconnected"))
        }

        override fun close() = context.unbindService(this)
    }

    private companion object {
        const val LONG_PROMPT = "Write the integers from 1 to 200, one per line. Start with 1."
        const val SHORT_PROMPT = "Reply with a short greeting."
    }
}
