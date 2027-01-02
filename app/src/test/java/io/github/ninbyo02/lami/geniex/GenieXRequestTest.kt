package io.github.ninbyo02.lami.geniex

import android.app.Application
import android.content.Intent
import java.io.RandomAccessFile
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GenieXRequestTest {
    @Test
    fun roundTripAcceptsTheMaximumTurnCountAndEscapedText() {
        val systemText = "\u0001".repeat(GenieXRequestLimits.MAX_TEXT_CHARS - GenieXRequestLimits.MAX_TURN_CHARS)
        val userText = "\u0002".repeat(GenieXRequestLimits.MAX_TURN_CHARS)
        val turns = listOf(GenieXTurn("system", systemText)) +
            List(GenieXRequestLimits.MAX_TURNS - 2) { GenieXTurn("assistant", "") } +
            GenieXTurn("user", userText)

        assertEquals(turns, decodeGenieXTurns(turns.toRequestJson()))
    }

    @Test
    fun senderAndReceiverBothRejectOversizedHistoryAndTooManyAttachments() {
        val maxTurn = GenieXTurn("user", "a".repeat(GenieXRequestLimits.MAX_TURN_CHARS))
        val remainingText = GenieXRequestLimits.MAX_TEXT_CHARS - maxTurn.text.length
        val tooManyTurns = List(GenieXRequestLimits.MAX_TURNS + 1) { GenieXTurn("user", "") }
        val frames = List(GenieXRequestLimits.MAX_IMAGES + 1) { "/frame$it.jpg" }
        val oversized = listOf(
            listOf(maxTurn.copy(text = maxTurn.text + "a")),
            listOf(maxTurn, GenieXTurn("user", "b".repeat(remainingText + 1))),
            tooManyTurns,
            listOf(
                GenieXTurn("user", "a", imagePaths = frames.dropLast(2)),
                GenieXTurn("user", "b", imagePaths = frames.takeLast(2)),
            ),
            listOf(GenieXTurn("user", "a", imagePaths = frames)),
            listOf(GenieXTurn("user", "a", audioPath = "/first.wav"), GenieXTurn("user", "b", audioPath = "/extra.wav")),
        )
        for (turns in oversized) {
            assertThrows(IllegalArgumentException::class.java) { turns.toRequestJson() }
            val wire = JSONArray(turns.map { turn ->
                JSONObject().put("role", turn.role).put("text", turn.text)
                    .put("audio", turn.audioPath).put("images", JSONArray(turn.imagePaths))
            }).toString()
            assertThrows(IllegalArgumentException::class.java) { decodeGenieXTurns(wire) }
        }
    }

    @Test
    fun encodingAlsoChecksTheSizeAfterJsonEscaping() {
        val path = "\u0001".repeat(GenieXRequestLimits.MAX_PATH_CHARS)
        val turn = GenieXTurn("user", "\u0002".repeat(GenieXRequestLimits.MAX_TURN_CHARS), imagePaths = listOf(path, path))
        val failure = assertThrows(IllegalArgumentException::class.java) { listOf(turn).toRequestJson() }
        assertEquals(GenieXRequestLimits.JSON_SIZE_ERROR, failure.message)
    }

    @Test
    fun binderRejectsOversizedWireBeforeParsingOrOpeningAModel() {
        val wire = " ".repeat(GenieXRequestLimits.MAX_JSON_CHARS + 1)
        val limit = assertThrows(IllegalArgumentException::class.java) { decodeGenieXTurns(wire) }
        assertEquals(GenieXRequestLimits.JSON_SIZE_ERROR, limit.message)

        withService { _, service ->
            val callback = FailureRecorder()
            service.generate(1L, "/unused.gguf", "", ComputeTarget.CPU.value, wire, 0L, 1, callback)
            assertEquals(GenieXRequestLimits.JSON_SIZE_ERROR to false, callback.failure.get(5, TimeUnit.SECONDS))
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun binderChecksTheAttachmentFileSizeBeforeOpeningAModel() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            withService { appService, service ->
                val image = appService.filesDir.resolve("chat_attachments/large.jpg")
                check(image.parentFile?.mkdirs() == true || image.parentFile?.isDirectory == true)
                RandomAccessFile(image, "rw").use { it.setLength(GenieXRequestLimits.MAX_IMAGE_BYTES + 1) }
                val wire = listOf(GenieXTurn("user", "test", imagePath = image.absolutePath)).toRequestJson()
                val callback = FailureRecorder()
                service.generate(1L, "/unused.gguf", "", ComputeTarget.CPU.value, wire, 0L, 1, callback)
                assertEquals(GenieXRequestLimits.IMAGE_SIZE_ERROR to false, callback.failure.get(5, TimeUnit.SECONDS))
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun withService(block: (GenieXService, IGenieXService) -> Unit) {
        val controller = Robolectric.buildService(GenieXService::class.java).create()
        try {
            val service = controller.get()
            block(service, IGenieXService.Stub.asInterface(service.onBind(Intent())))
        } finally {
            controller.destroy()
        }
    }

    private class FailureRecorder : IGenieXCallback.Stub() {
        val failure = CompletableFuture<Pair<String, Boolean>>()

        override fun onToken(text: String) {
            failure.completeExceptionally(AssertionError("Unexpected token"))
        }

        override fun onFinished(text: String, reason: String, input: Long, output: Long, duration: Long) {
            failure.completeExceptionally(AssertionError("Unexpected completion"))
        }

        override fun onError(message: String, gpuTextBackendFailed: Boolean) {
            failure.complete(message to gpuTextBackendFailed)
        }
    }
}
