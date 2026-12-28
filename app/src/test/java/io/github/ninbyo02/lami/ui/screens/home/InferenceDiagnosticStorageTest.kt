package io.github.ninbyo02.lami.ui.screens.home

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class InferenceDiagnosticStorageTest {
    @get:Rule
    val cache = TemporaryFolder()

    @Test
    fun `NPU diagnostic metadata keeps classifications separate from the chat body`() {
        val marker = "PRIVATE_NATIVE_2941"
        // A line that looks like structured metadata can still be part of a response.
        val response = "A reply\nstatus=$marker"
        val result = NpuStandardRouteS1Result(
            status = "failure",
            reason = marker,
            rawOutput = response,
            sanitizedOutput = response,
            qualityClassification = "natural_japanese",
            runDecodeReached = true,
            npuBackendEvidence = "npu",
            fallbackUsed = false,
            timeout = false,
            freshCrash = false,
            inputPrompt = marker,
            displayText = response,
        )
        val diagnostics = result.storedDiagnosticSummary()
        val message = createAssistantMessage(
            chatId = 1,
            response = response,
            localSourceSummary = diagnostics,
            latestInferenceStats = result.toSharedInferenceStats(response),
        )

        assertEquals(response, message.message)
        assertTrue(message.localSourceSummary.orEmpty().contains("selected_backend=NPU"))
        assertTrue(message.localSourceSummary.orEmpty().contains("run_decode_reached=true"))
        assertFalse(message.localSourceSummary.orEmpty().contains(marker))
        assertEquals("error", message.finishReason)
    }

    @Test
    fun `stored GPU failure trace omits previews and paths and keeps timing`() {
        val trace = listOf(
            "stage=gpu_watchdog_timeout",
            "gpu_engine_create_duration_ms=250",
            "input_prompt=hello\\nstatus=PRIVATE_GPU_2941",
            "gpu_callback_last_text_head=PRIVATE_GPU_2941",
            "selected_model_file=/data/private/model",
        ).joinToString("\n")
        assertEquals(
            "stage=gpu_watchdog_timeout\ngpu_engine_create_duration_ms=250",
            storedLocalInferenceDiagnosticSummary(trace),
        )
    }

    @Test
    fun `native result files are removed after success and failure`() {
        val result = withNativeInferenceScratch(cache.root) { directory ->
            File(directory, "result.txt").apply { writeText("private native result") }.readText()
        }
        assertEquals("private native result", result)
        assertTrue(cache.root.listFiles().orEmpty().isEmpty())

        assertThrows(IllegalStateException::class.java) {
            withNativeInferenceScratch(cache.root) { directory ->
                File(directory, "diag.txt").writeText("private diagnostic")
                error("result parse failed")
            }
        }
        assertTrue(cache.root.listFiles().orEmpty().isEmpty())
    }
}
