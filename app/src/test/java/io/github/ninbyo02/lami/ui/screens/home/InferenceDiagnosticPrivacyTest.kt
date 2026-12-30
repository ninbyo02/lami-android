package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.BuildConfig
import io.github.ninbyo02.lami.ui.model.InferenceStats
import io.github.ninbyo02.lami.ui.screens.settings.InferenceStatsDisplayMode
import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InferenceDiagnosticPrivacyTest {
    @Test
    fun failureDiagnosticsKeepClassesAndMeasurementsInBothModes() {
        val input = LocalInferenceFailureCompactInput(
            inputPrompt = "",
            preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
            failureExceptionClass = "IllegalStateException",
            failureCauseClass = "UnsatisfiedLinkError",
            failureExceptionMessage = "PRIVATE_2949_NAKED_EXCEPTION_TEXT",
            gpuGenerateExceptionMessageRaw = "PRIVATE_2949_RAW_NATIVE_TEXT",
            gpuModelPath = "/data/user/0/lami/files/PRIVATE_2949_MODEL",
            gpuEngineConfigCacheDir = "cache/PRIVATE_2949_CACHE",
        )

        for (developerMode in listOf(false, true)) {
            val text = buildLocalInferenceFailureCompactDiagnosticsText(input, includeDeveloperDetails = developerMode)
            assertTrue(text.contains("failure_exception_class=IllegalStateException"))
            assertTrue(text.contains("failure_cause_class=UnsatisfiedLinkError"))
            assertTrue(text.contains("model_exists=false"))
            assertFalse(text.contains("PRIVATE_2949"))
        }
    }

    @Test
    fun copyFromSavedDiagnosticsFiltersFieldsAndKeepsTiming() {
        val stats = InferenceStats(
            modelName = "Model at /data/app/PRIVATE_2949",
            timeToFirstTokenMs = 420,
            notes = "PRIVATE_2949",
        )
        val text = buildInferenceStatsFullCopyText(
            stats, InferenceStatsDisplayMode.DETAILED, emptyList(), emptyList(),
            includeDeveloperDetails = false,
        )
        assertFalse(text.contains("PRIVATE_2949"))
        assertTrue(text.contains("420 ms"))

        val developerFull = buildInferenceStatsFullCopyText(
            stats, InferenceStatsDisplayMode.DEVELOPER, emptyList(),
            listOf(InferenceStatsSectionUi("diagnostics", listOf(
                InferenceStatItemUi("Failure", "native_error_message=PRIVATE_2949_EXCEPTION\nelapsed_ms=48"),
            ))),
            includeDeveloperDetails = true,
        )
        assertFalse(developerFull.contains("PRIVATE_2949"))
        assertEquals(BuildConfig.DEBUG, developerFull.contains("elapsed_ms=48"))

        val developer = buildDiagnosticKeyCopyText(
            "NPU diagnostics", listOf("native_error_message", "selected_model_path", "decode_ms"),
            mapOf(
                "native_error_message" to "PRIVATE_2949_EXCEPTION",
                "selected_model_path" to "content://PRIVATE_2949",
                "decode_ms" to "1234",
            ),
        )
        assertFalse(developer.contains("PRIVATE_2949"))
        assertTrue(developer.contains("decode_ms=1234"))
    }

    @Test
    fun logcatMessageKeepsTimingInputsAndCauseTypes() {
        val modelPath = "/data/app/PRIVATE_2949_FILE"
        val error = IllegalStateException(
            "PRIVATE_2949_OUTER",
            UnsatisfiedLinkError("PRIVATE_2949_INNER"),
        )
        val message = NpuEngineLogcatDiagnostics.buildMessage(
            event = "engine_initialize_failure", route = "AcceleratorProbe", probeName = "npu",
            modelPath = modelPath, modelFileSizeBytes = 4096, backendRequested = "NPU",
            maxOutputTokens = 128, memorySnapshot = null, detail = "elapsed_ms=48", throwable = error,
        )
        assertTrue(message.contains("exception_class=java.lang.IllegalStateException"))
        assertTrue(message.contains("root_exception_class=java.lang.UnsatisfiedLinkError"))
        assertTrue(message.contains("model_file_size_bytes=4096"))
        assertTrue(message.contains("max_output_tokens=128"))
        assertTrue(message.contains("elapsed_ms=48"))
        assertFalse(message.contains("PRIVATE_2949"))
    }
}
