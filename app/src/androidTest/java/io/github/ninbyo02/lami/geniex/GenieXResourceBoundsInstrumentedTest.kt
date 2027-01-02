package io.github.ninbyo02.lami.geniex

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.tts.QwenBenchmarkForeground
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Exercises the app's own GenieX service across its process boundary. */
class GenieXResourceBoundsInstrumentedTest {
    @Test
    fun oversizedRequestsAreRejectedBeforeModelLoad(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val connected = CompletableDeferred<IGenieXService>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                connected.complete(IGenieXService.Stub.asInterface(binder))
            }

            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        assertTrue(context.bindService(Intent(context, GenieXService::class.java), connection, Context.BIND_AUTO_CREATE))
        try {
            val service = withTimeout(10_000) { connected.await() }
            val oversizedJson = " ".repeat(GenieXRequestLimits.MAX_JSON_CHARS + 1)
            assertEquals(GenieXRequestLimits.JSON_SIZE_ERROR, service.rejectionOf(oversizedJson))

            val oversizedText = JSONArray().put(
                JSONObject().put("role", "user").put("text", "あ".repeat(GenieXRequestLimits.MAX_TURN_CHARS + 1)),
            ).toString()
            assertEquals(GenieXRequestLimits.TURN_SIZE_ERROR, service.rejectionOf(oversizedText))

            val attachments = context.filesDir.resolve("chat_attachments")
            check(attachments.isDirectory || attachments.mkdirs())
            val image = File.createTempFile("geniex-bounds-", ".jpg", attachments)
            try {
                RandomAccessFile(image, "rw").use { it.setLength(GenieXRequestLimits.MAX_IMAGE_BYTES + 1) }
                val turns = listOf(GenieXTurn("user", "test", imagePath = image.path))
                assertEquals(GenieXRequestLimits.IMAGE_SIZE_ERROR, service.rejectionOf(turns.toRequestJson()))
            } finally {
                image.delete()
            }
        } finally {
            context.unbindService(connection)
        }
    }

    @Test
    fun slowReadingAndMidstreamStopAllowACompleteFollowUp(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e genieXResourceBounds true", args.getString("genieXResourceBounds") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val modelName = requireNotNull(args.getString("genieXBoundsModel")) { "Pass -e genieXBoundsModel <staged GGUF filename>" }
        require(File(modelName).name == modelName && modelName.endsWith(".gguf"))
        val model = context.filesDir.resolve("local_models/geniex").resolve(modelName)
        check(model.isFile) { "Stage the GGUF in the test application's local_models/geniex directory" }
        val compute = ComputeTarget.entries.single { it.value == args.getString("genieXCompute", "npu") }
        val route = GenieXRoute(GenieXModel(model.name, model.path, canRequestNpu = compute == ComputeTarget.NPU), compute)
        val paragraphs = (1..25).joinToString("\n") { "$it. 山の朝は空気が澄み、木々の間から柔らかい光が差し込みます。" }
        val turns = listOf(GenieXTurn("user", "次の文章を改行と番号も含め最後までそのまま出力してください。\n\n$paragraphs"))
        val foreground = QwenBenchmarkForeground.launch(context)
        val client = GenieXClient(context)
        val received = StringBuilder()
        var chunks = 0
        try {
            withTimeout(180_000) {
                val firstChunk = CompletableDeferred<Unit>()
                val pending = async {
                    client.generateChatReplyTraced(route, turns, onRequestSubmitted = {}) {
                        if (it.isNotEmpty()) firstChunk.complete(Unit)
                    }
                }
                firstChunk.await()
                assertTrue("The request was still streaming when stopped", pending.isActive)
                pending.cancelAndJoin()
                assertTrue(pending.isCancelled)

                val answer = client.generateChatReplyTraced(route, turns, onRequestSubmitted = {}) { chunk ->
                    if (chunks++ == 0) Thread.sleep(1_200)
                    received.append(chunk)
                }
                assertEquals(compute, answer.compute)
                assertTrue("The stream supplied multiple chunks", chunks >= 16)
                assertTrue(answer.text.isNotBlank())
                assertEquals(answer.text, received.toString().trim())
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("geniex_bounds_compute", compute.value)
                    putInt("geniex_bounds_chunks", chunks)
                    putInt("geniex_bounds_chars", received.length)
                    putBoolean("geniex_bounds_cancelled", pending.isCancelled)
                })
            }
        } finally {
            foreground.close()
        }
    }

    private suspend fun IGenieXService.rejectionOf(history: String): String {
        val failure = CompletableDeferred<Pair<String, Boolean>>()
        val callback = object : IGenieXCallback.Stub() {
            override fun onToken(text: String) {
                failure.completeExceptionally(AssertionError("Rejected input returned a token"))
            }

            override fun onFinished(text: String, reason: String, input: Long, output: Long, duration: Long) {
                failure.completeExceptionally(AssertionError("Rejected input returned a completion"))
            }

            override fun onError(message: String, gpuTextBackendFailed: Boolean) {
                failure.complete(message to gpuTextBackendFailed)
            }
        }
        generate(SystemClock.elapsedRealtimeNanos(), "/unused.gguf", "", ComputeTarget.CPU.value, history, 0L, 1, callback)
        val (message, backendFailed) = withTimeout(10_000) { failure.await() }
        assertFalse(backendFailed)
        return message
    }
}
