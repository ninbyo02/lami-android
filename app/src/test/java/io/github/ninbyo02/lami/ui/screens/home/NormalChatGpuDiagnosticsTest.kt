package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NormalChatGpuDiagnosticsTest {
    @Test
    fun `GPU default normal chat config is already text only null modalities`() {
        val experimentMode = resolveGpuDiagnosticExperimentModeForBackend("GPU")
        val diagnostics = buildGpuRouteConfigDiagnostics(
            modelPath = "/models/gemma-4-E2B-it.litertlm",
            cacheDirPath = "/cache",
            preferredBackend = "GPU",
            experimentMode = experimentMode,
        )

        assertEquals(GPU_EXPERIMENT_MODE_EDGE_GALLERY_LIKE, experimentMode)
        assertEquals(GPU_ENGINE_CONFIG_PROFILE_EDGE_GALLERY_LIKE, diagnostics.normalChatEngineConfigStyle)
        assertEquals("GPU", diagnostics.backend)
        assertEquals("null", diagnostics.visionBackend)
        assertEquals("null", diagnostics.audioBackend)
        assertEquals("4096", diagnostics.edgeGalleryAllowlistMaxTokens)
        assertEquals(
            if (diagnostics.maxTokens == "4096") {
                "matches_edge_gallery_e2b_allowlist"
            } else {
                "differs_from_edge_gallery_e2b_allowlist"
            },
            diagnostics.maxTokensAlignment,
        )
        if (diagnostics.maxTokens == "1024") {
            assertEquals("differs_from_edge_gallery_e2b_allowlist", diagnostics.maxTokensAlignment)
        }
        assertEquals(
            GPU_RECOMMENDED_NEXT_CONFIG_NONE_ALREADY_TEXT_ONLY,
            diagnostics.recommendedNextConfigVariant,
        )
        assertFalse(
            shouldUseNormalChatGpuTextOnlyNullModalities(
                preferredBackend = PreferredBackendDryRunSetting.CPU,
                experimentMode = GPU_EXPERIMENT_MODE_TEXT_ONLY_NULL_MODALITIES,
            ),
        )
    }

    @Test
    fun `experimental GPU text only null modalities variant is selectable`() {
        val diagnostics = buildGpuRouteConfigDiagnostics(
            modelPath = "/models/gemma-4-E2B-it.litertlm",
            cacheDirPath = "/cache",
            preferredBackend = "GPU",
            experimentMode = GPU_EXPERIMENT_MODE_TEXT_ONLY_NULL_MODALITIES,
        )

        assertTrue(
            shouldUseNormalChatGpuTextOnlyNullModalities(
                preferredBackend = PreferredBackendDryRunSetting.GPU,
                experimentMode = GPU_EXPERIMENT_MODE_TEXT_ONLY_NULL_MODALITIES,
            ),
        )
        assertEquals(
            GPU_ENGINE_CONFIG_PROFILE_TEXT_ONLY_NULL_MODALITIES,
            diagnostics.normalChatEngineConfigStyle,
        )
        assertEquals("GPU", diagnostics.backend)
        assertEquals("null", diagnostics.visionBackend)
        assertEquals("null", diagnostics.audioBackend)
    }

    @Test
    fun `experimental GPU max tokens 4096 variant keeps Edge Gallery like settings`() {
        val diagnostics = buildGpuRouteConfigDiagnostics(
            modelPath = "/models/gemma-4-E2B-it.litertlm",
            cacheDirPath = "/cache",
            preferredBackend = "GPU",
            experimentMode = GPU_EXPERIMENT_MODE_MAX_TOKENS_4096,
        )

        assertEquals(GPU_EXPERIMENT_MODE_MAX_TOKENS_4096, diagnostics.experimentMode)
        assertEquals("4096", diagnostics.maxTokens)
        assertEquals("matches_edge_gallery_e2b_allowlist", diagnostics.maxTokensAlignment)
        assertEquals("null", diagnostics.cacheDir)
        assertEquals("false", diagnostics.cacheDirPresent)
        assertEquals("true", diagnostics.samplerConfigEnabled)
        assertEquals("64", diagnostics.samplerTopK)
        assertEquals("0.95", diagnostics.samplerTopP)
        assertEquals("1.0", diagnostics.samplerTemperature)
        assertEquals("null", diagnostics.visionBackend)
        assertEquals("null", diagnostics.audioBackend)
    }

    @Test
    fun `compact diagnostics include normal chat GPU failure fields`() {
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            includeDeveloperDetails = true,
            stage = "engine_create_exception",
            context = buildLocalRouteDiagnosticContext(
                selectedModelName = "gemma",
                selectedModelFile = "/models/gemma.litertlm",
                selectedModelPath = "/models/gemma.litertlm",
                selectedModelSlot = "generic_fallback",
                genericFallbackModelConfigured = true,
                preferredBackend = "GPU",
                npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
                shouldEnterNpuS1 = false,
                localRouteEntered = true,
            ),
            flags = LocalRouteDiagnosticFlags(
                heldEngineExists = false,
                heldEngineReused = false,
                engineConfigBuildStarted = true,
                engineConfigBuildFinished = true,
                engineCreateStarted = true,
                engineCreateFinished = false,
                failureStage = "engine-create",
                gpuConfigDiagnostics = buildGpuRouteConfigDiagnostics(
                    modelPath = "/models/gemma.litertlm",
                    cacheDirPath = "/cache",
                    preferredBackend = "GPU",
                ),
            ),
            elapsedMs = 14_000L,
        ) + "\n" +
            "normal_chat_engine_create_stage=engine-create\n" +
            "normal_chat_held_engine_reused=false\n" +
            "normal_chat_selected_model_slot=generic_fallback\n" +
            "normal_chat_model_path=/models/gemma.litertlm\n" +
            "normal_chat_requested_preferred_backend=GPU\n" +
            "normal_chat_applied_preferred_backend=GPU\n" +
            "normal_chat_engine_config_style=edge_gallery_like_text_only\n" +
            "normal_chat_recommended_next_gpu_config_variant=$GPU_RECOMMENDED_NEXT_CONFIG_NONE_ALREADY_TEXT_ONLY\n" +
            "normal_chat_exception_class=java.lang.IllegalStateException\n" +
            "normal_chat_exception_message=create failed\n" +
            "normal_chat_exception_cause_chain=java.lang.IllegalStateException:create failed"

        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            input = buildLocalInferenceFailureCompactInputFromTrace(
                inputPrompt = "hello",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                npuStandardRouteMode = NpuStandardRouteMode.OFF,
                trace = LocalInferenceTrace(localFailureDiagnosticsText = routeDiagnostics),
            ),
            includeDeveloperDetails = true,
        )

        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("gpu_selected_model_slot", "generic_fallback")
        compactFields.assertValue("gpu_normal_chat_engine_config_style", "edge_gallery_like_text_only")
        compactFields.assertValue("gpu_recommended_next_config_variant", GPU_RECOMMENDED_NEXT_CONFIG_NONE_ALREADY_TEXT_ONLY)
        compactFields.assertValue("normal_chat_engine_create_stage", "engine-create")
        compactFields.assertValue("normal_chat_held_engine_reused", "false")
        compactFields.assertValue("normal_chat_selected_model_slot", "generic_fallback")
        compactFields.assertValue("normal_chat_model_path", "unavailable")
        compactFields.assertValue("normal_chat_requested_preferred_backend", "GPU")
        compactFields.assertValue("normal_chat_applied_preferred_backend", "GPU")
        compactFields.assertValue("normal_chat_exception_class", "java.lang.IllegalStateException")
        compactFields.assertValue("normal_chat_exception_message", "unavailable")
        compactFields.assertValue("normal_chat_exception_cause_chain", "java.lang.IllegalStateException")
    }
}
