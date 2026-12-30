package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.BuildConfig
import io.github.ninbyo02.lami.ui.model.InferenceStats
import io.github.ninbyo02.lami.ui.screens.settings.InferenceStatsDisplayMode
import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseInferenceDiagnosticPrivacyTest {
    @Test
    fun `release failure diagnostics omit prompt response and private paths`() {
        assertFalse(BuildConfig.DEBUG)
        val prompt = "PRIVATE_PROMPT_2814"
        val reply = "PRIVATE_REPLY_2814"
        val path = "/data/user/0/io.github.ninbyo02.lami/local_models/PRIVATE_FILE_2814"
        val diagnostics = buildLocalInferenceFailureCompactDiagnosticsText(
            LocalInferenceFailureCompactInput(
                inputPrompt = prompt,
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                failureExceptionMessage = "$reply $path",
                gpuGenerateActualPrompt = prompt,
                gpuCallbackLastTextHead = reply,
                gpuModelPath = path,
                modelFile = path,
            ),
        )
        assertTrue(diagnostics.contains("selected_backend=GPU"))
        assertTrue(diagnostics.contains("status=failure"))
        for (secret in listOf(prompt, reply, path)) assertFalse(diagnostics.contains(secret))
    }

    @Test
    fun `release clipboard excludes historical debug details and disables developer mode`() {
        assertFalse(BuildConfig.DEBUG)
        val marker = "PRIVATE_DIAGNOSTIC_2814"
        val path = "/data/user/0/io.github.ninbyo02.lami/$marker"
        val oldSections = listOf(InferenceStatsSectionUi("diagnostics", listOf(InferenceStatItemUi("raw", marker))))
        val mode = InferenceStatsDisplayMode.DEVELOPER
        assertEquals(InferenceStatsDisplayMode.DETAILED, allowedInferenceStatsMode(mode))
        assertEquals(InferenceStatsDisplayMode.DETAILED, allowedInferenceStatsMode(mode, developerDetails = true))
        val copy = buildInferenceStatsFullCopyText(
            stats = InferenceStats(modelName = path, notes = marker, localSourceSummary = "input_prompt=$marker",
                inputTokens = 11, outputTokens = 7),
            displayMode = mode,
            sections = oldSections,
            detailSections = oldSections,
            npuS1PersistentCustomJniState = NpuS1PersistentCustomJniProbeState(finalPromptTailPreview = marker),
            includeDeveloperDetails = true,
        )
        assertTrue(copy.contains("推論統計"))
        assertFalse(copy.contains(marker))
        assertFalse(copy.contains(path))
    }
}
