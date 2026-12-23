package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.lang.reflect.InvocationTargetException
import java.nio.file.Files

class LocalInferenceFailureCompactDiagnosticsTest {
    @Test
    fun `CPU failure builds local compact diagnostics`() {
        val text = buildFailureText(PreferredBackendDryRunSetting.CPU)

        assertEquals("[DEV診断: Local inference failure compact]", text.lineSequence().first())
        assertFalse("[DEV診断: NPU S1 compact]" in text.lineSequence())
        val textFields = DiagnosticFields.parse(text)
        textFields.assertValue("selected_backend", "CPU")
        textFields.assertValue("requested_backend", "CPU")
        textFields.assertValue("effective_backend", "CPU")
        textFields.assertValue("route_family", "local_cpu")
        textFields.assertValue("backend_evidence", "cpu_route")

        textFields.assertAbsent("qairt244_gpu_prefill_preinvoke_kotlin_bridge_call_result")
    }

    @Test
    fun `compact backend contract rejects removed renamed repeated and incorrect fields`() {
        val text = buildFailureText(PreferredBackendDryRunSetting.CPU)
        DiagnosticFields.parse(text).assertValue("selected_backend", "CPU")

        val variants = listOf(
            text.lineSequence().filterNot { it.startsWith("selected_backend=") }.joinToString("\n"),
            text.replace("\nselected_backend=CPU", "\nprevious_selected_backend=CPU"),
            text + "\nselected_backend=CPU",
            text.replace("\nselected_backend=CPU", "\nselected_backend=CPU_extra"),
        )
        variants.forEach { invalid ->
            assertThrows(AssertionError::class.java) {
                DiagnosticFields.parse(invalid).assertValue("selected_backend", "CPU")
            }
        }
    }

    @Test
    fun `compact probe defaults retain measured fields and release privacy filtering`() {
        val privatePrompt = "private diagnostic prompt"
        val input = LocalInferenceFailureCompactInput(
            inputPrompt = privatePrompt,
            preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
            gpuEngineInitializeInternalErrorDetected = "true",
            gpuPrefillProbeDiagnostics = mapOf("probe_enabled" to "true"),
        )
        val dev = DiagnosticFields.parse(
            buildLocalInferenceFailureCompactDiagnosticsText(input, includeDeveloperDetails = true),
        )
        dev.assertValue("gpu_engine_initialize_internal_error_detected", "true")
        dev.assertValue("input_prompt", privatePrompt)

        val releaseText = buildLocalInferenceFailureCompactDiagnosticsText(input, includeDeveloperDetails = false)
        val release = DiagnosticFields.parse(releaseText)
        release.assertValue("gpu_engine_initialize_internal_error_detected", "true")
        release.assertValue("selected_backend", "GPU")
        release.assertAbsent("input_prompt")
        assertFalse(releaseText.contains(privatePrompt))
    }

    @Test
    fun `CPU route compiled model invoke failure emits CPU diagnostics`() {
        val routeContext = buildLocalRouteDiagnosticContext(
            selectedModelName = "gemma-local",
            selectedModelFile = "/data/user/0/io.github.ninbyo02.lami.gpustandardminimal/files/local_models/gemma-4-E2B-it.litertlm",
            selectedModelPath = "/data/user/0/io.github.ninbyo02.lami.gpustandardminimal/files/local_models/gemma-4-E2B-it.litertlm",
            preferredBackend = "CPU",
            npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
            shouldEnterNpuS1 = false,
            localRouteEntered = true,
        )
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "generate_exception",
            context = routeContext,
            flags = LocalRouteDiagnosticFlags(
                heldEngineExists = true,
                heldEngineReused = false,
                generateStarted = true,
                firstTokenReceived = false,
                failureStage = "cpu_generate_compiled_model_invoke_failed",
                fallbackUsed = false,
                gpuGenerateExceptionSeen = true,
                gpuGenerateExceptionClass = "com.google.ai.edge.litertlm.LiteRtLmJniException",
                gpuGenerateExceptionMessageSanitized = "Status_Code:_13._Message:_ERROR:_Failed_to_invoke_the_compiled_model",
                gpuGenerateExceptionStatusCode = "13",
                gpuGenerateExceptionErrorFile = "runtime/executor/llm_litert_compiled_model_executor.cc",
                gpuGenerateExceptionErrorLine = "756",
                liteRtLmErrorKind = "compiled_model_invoke_failed",
                liteRtLmErrorStatusCode = "13",
                liteRtLmErrorPrimaryFile = "runtime/executor/llm_litert_compiled_model_executor.cc",
                liteRtLmErrorPrimaryLine = "756",
                cpuRouteDiagnostics = mapOf(
                    "cpu_route_selected" to "true",
                    "cpu_engine_config_backend" to "CPU",
                    "cpu_selected_model_name" to "gemma-local",
                    "cpu_selected_model_file" to "gemma-4-E2B-it.litertlm",
                    "cpu_selected_model_path_tail" to "gemma-4-E2B-it.litertlm",
                    "cpu_model_size_bytes" to "2583085056",
                    "cpu_generate_started" to "true",
                    "cpu_generate_finished" to "false",
                    "cpu_generate_failed_before_first_token" to "true",
                    "cpu_generate_call_entered" to "true",
                    "cpu_generate_call_returned" to "true",
                    "cpu_callback_invoked_count" to "0",
                    "cpu_callback_non_empty_text_count" to "0",
                    "cpu_first_non_empty_text_elapsed_ms" to "unavailable",
                    "cpu_first_token_received" to "false",
                    "cpu_generate_exception_class" to "com.google.ai.edge.litertlm.LiteRtLmJniException",
                    "cpu_generate_exception_message_sanitized" to
                        "Status_Code:_13._Message:_ERROR:_Failed_to_invoke_the_compiled_model",
                    "cpu_generate_exception_status_code" to "13",
                    "cpu_generate_exception_error_file" to "runtime/executor/llm_litert_compiled_model_executor.cc",
                    "cpu_generate_exception_error_line" to "756",
                    "cpu_generate_exception_summary" to "failed_to_invoke_compiled_model",
                    "cpu_failure_stage" to "cpu_generate_compiled_model_invoke_failed",
                    "cpu_failure_interpretation" to "compiled_model_invoke_failed_during_cpu_generate",
                    "cpu_holder_reused" to "false",
                    "cpu_holder_reuse_block_reason" to "backend_changed",
                    "cpu_previous_holder_backend" to "GPU",
                    "cpu_route_probe_enabled" to "true",
                    "cpu_route_probe_result" to "failure",
                    "cpu_route_probe_failure_stage" to "cpu_generate_compiled_model_invoke_failed",
                    "cpu_route_probe_callback_count" to "0",
                ),
            ),
            elapsedMs = 1_234L,
        )
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            buildLocalInferenceFailureCompactInputFromTrace(
                inputPrompt = "こんにちは",
                preferredBackendSetting = PreferredBackendDryRunSetting.CPU,
                npuStandardRouteMode = NpuStandardRouteMode.OFF,
                trace = LocalInferenceTrace(localFailureDiagnosticsText = routeDiagnostics),
            ),
        )

        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("failure_stage", "cpu_generate_compiled_model_invoke_failed")
        compactFields.assertValue("cpu_failure_stage", "cpu_generate_compiled_model_invoke_failed")
        compactFields.assertValue("cpu_route_selected", "true")
        compactFields.assertValue("cpu_engine_config_backend", "CPU")
        compactFields.assertValue("cpu_generate_started", "true")
        compactFields.assertValue("cpu_generate_finished", "false")
        compactFields.assertValue("cpu_generate_failed_before_first_token", "true")
        compactFields.assertValue("cpu_callback_invoked_count", "0")
        compactFields.assertValue("cpu_callback_non_empty_text_count", "0")
        compactFields.assertValue("cpu_generate_exception_status_code", "13")
        compactFields.assertValue("cpu_generate_exception_error_line", "756")
        compactFields.assertValue("cpu_generate_exception_summary", "failed_to_invoke_compiled_model")
        compactFields.assertValue("cpu_failure_interpretation", "compiled_model_invoke_failed_during_cpu_generate")
        compactFields.assertValue("cpu_holder_reuse_block_reason", "backend_changed")
        compactFields.assertValue("cpu_previous_holder_backend", "GPU")
        compactFields.assertValue("cpu_route_probe_result", "failure")
        compactFields.assertValue("selected_model_backend_constraint_hint", "not_detected_by_path")
    }

    @Test
    fun `GPU failure builds local compact diagnostics`() {
        val text = buildFailureText(PreferredBackendDryRunSetting.GPU)

        assertEquals("[DEV診断: Local inference failure compact]", text.lineSequence().first())
        assertFalse("[DEV診断: NPU S1 compact]" in text.lineSequence())
        val textFields = DiagnosticFields.parse(text)
        textFields.assertValue("selected_backend", "GPU")
        textFields.assertValue("requested_backend", "GPU")
        textFields.assertValue("effective_backend", "GPU")
        textFields.assertValue("route_family", "local_gpu")
        textFields.assertValue("backend_evidence", "gpu_route")

        assertQairt244GpuNativeMarkerBridgeFieldsPresent(text)
    }

    @Test
    fun `GPU failure compact surfaces native prefill preinvoke diagnostics when present`() {
        val nativeLine =
            "07-02 12:00:00.000 I/native: qairt244_gpu_prefill_preinvoke_v1 " +
                "event=before_compiled_model_prefill_invoke " +
                "executor_backend=LiteRT_Compiled_Model settings_backend=GPU sampler_backend=UNSPECIFIED " +
                "signature=prefill_128 runner=prefill_128 async=true prompt_token_length=7 " +
                "prefill_effective_token_length=6 prefill_start_position=0 prefill_end_position=5 " +
                "current_step=6 prefill_input_tensor_count=3 " +
                "prefill_input_tensors=tokens:shape=[1,128]:bytes=512:type=Int32 " +
                "run_input_tensor_count=35 " +
                "run_input_tensors=tokens:shape=[1,128]:bytes=512:type=Int32 " +
                "input_kv_cache_tensor_count=32 " +
                "input_kv_cache_tensors=kv0:shape=[1,2,3]:bytes=6:type=Int8 " +
                "output_kv_cache_tensor_count=32 " +
                "output_kv_cache_tensors=kv0:shape=[1,2,3]:bytes=6:type=Int8 " +
                "run_output_tensor_count=32 " +
                "run_output_tensors=kv0:shape=[1,2,3]:bytes=6:type=Int8"
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            buildLocalInferenceFailureCompactInputFromTrace(
                inputPrompt = "こんにちは",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                npuStandardRouteMode = NpuStandardRouteMode.OFF,
                trace = LocalInferenceTrace(localFailureDiagnosticsText = nativeLine),
            ),
        )

        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("gpu_native_prefill_preinvoke_marker", "qairt244_gpu_prefill_preinvoke_v1")
        compactFields.assertValue("gpu_native_prefill_preinvoke_event", "before_compiled_model_prefill_invoke")
        compactFields.assertValue("gpu_native_prefill_preinvoke_settings_backend", "GPU")
        compactFields.assertValue("gpu_native_prefill_preinvoke_signature", "prefill_128")
        compactFields.assertValue("gpu_native_prefill_preinvoke_prompt_token_length", "7")
        compactFields.assertValue("gpu_native_prefill_preinvoke_prefill_effective_token_length", "6")
        compactFields.assertValue("gpu_native_prefill_preinvoke_prefill_start_position", "0")
        compactFields.assertValue("gpu_native_prefill_preinvoke_prefill_end_position", "5")
        compactFields.assertValue("gpu_native_prefill_preinvoke_input_kv_cache_tensor_count", "32")
        compactFields.assertValue("gpu_native_prefill_preinvoke_output_kv_cache_tensor_count", "32")
        compactFields.assertValue("gpu_native_prefill_preinvoke_input_kv_cache_tensors", "kv0:shape=[1,2,3]:bytes=6:type=Int8")
    }

    @Test
    fun `Automatic failure builds local compact diagnostics`() {
        val text = buildFailureText(PreferredBackendDryRunSetting.DEFAULT)

        assertEquals("[DEV診断: Local inference failure compact]", text.lineSequence().first())
        assertFalse("[DEV診断: NPU S1 compact]" in text.lineSequence())
        val textFields = DiagnosticFields.parse(text)
        textFields.assertValue("selected_backend", "Automatic")
        textFields.assertValue("requested_backend", "Automatic")
        textFields.assertValue("effective_backend", "Automatic")
        textFields.assertValue("route_family", "local_default")
        textFields.assertValue("backend_evidence", "local_default")
        textFields.assertAbsent("qairt244_gpu_prefill_preinvoke_kotlin_bridge_call_result")
    }

    @Test
    fun `GPU watchdog timeout details are copied into local failure compact`() {
        val routeContext = buildLocalRouteDiagnosticContext(
            selectedModelName = "gemma-4-E2B-it",
            selectedModelFile = "/models/gemma-4-E2B-it.litertlm",
            preferredBackend = "GPU",
            npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
            shouldEnterNpuS1 = false,
            localRouteEntered = true,
        )
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "timeout_failure",
            context = routeContext,
            flags = LocalRouteDiagnosticFlags(
                heldEngineExists = false,
                heldEngineReused = false,
                engineCreateStarted = true,
                engineCreateFinished = false,
                conversationCreateStarted = false,
                conversationCreateFinished = false,
                generateStarted = false,
                firstTokenReceived = false,
                failureStage = "gpu_watchdog_timeout",
                fallbackUsed = false,
                staleCallbackIgnored = true,
            ),
            elapsedMs = 60_001L,
        )
        val text = buildLocalInferenceFailureCompactDiagnosticsText(
            buildLocalInferenceFailureCompactInputFromTrace(
                inputPrompt = "こんにちは",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                npuStandardRouteMode = NpuStandardRouteMode.OFF,
                trace = LocalInferenceTrace(
                    localModelDisplayName = "gemma-4-E2B-it",
                    mediaPipeProbeModelPath = "/models/gemma-4-E2B-it.litertlm",
                    requestedPreferredBackend = "GPU",
                    appliedPreferredBackend = "GPU",
                    preferredBackendApplyResult = "timeout",
                    localFailureDiagnosticsText = routeDiagnostics,
                ),
                reason = "gpu_watchdog_timeout",
                routeContext = routeContext,
                timeout = true,
            ),
        )

        assertEquals("[DEV診断: Local inference failure compact]", text.lineSequence().first())
        val textFields = DiagnosticFields.parse(text)
        textFields.assertValue("route_family", "local_gpu")
        textFields.assertValue("failure_stage", "gpu_watchdog_timeout")
        textFields.assertValue("gpu_watchdog_timeout_ms", "60000")
        textFields.assertValue("gpu_watchdog_mode", "extended_dev_60s")
        textFields.assertValue("gpu_timeout_stage", "engine_constructor")
        textFields.assertValue("gpu_timeout_elapsed_ms", "60001")
        textFields.assertValue("gpu_engine_create_duration_ms", "60001")
        textFields.assertValue("gpu_engine_create_started", "true")
        textFields.assertValue("gpu_engine_create_finished", "false")
        textFields.assertValue("gpu_engine_create_timeout_suspected", "true")
        textFields.assertValue("guard_recommendation", "switch_to_cpu_or_npu")
        textFields.assertValue("gpu_compatibility_mode", "edge_gallery_like")
        textFields.assertValue("gpu_engine_config_profile", "edge_gallery_like_text_only")
        textFields.assertValue("gpu_experiment_mode", "edge_gallery_like")
        textFields.assertValue(
            "gpu_experiment_modes_available",
            "edge_gallery_like,gpu_sampler_only_minimal,gpu_no_sampling_acceleration,gpu_disable_topk_gpu_sampler_candidate,gpu_cache_dir_null,gpu_cache_dir_app_files,gpu_max_tokens_32,gpu_max_tokens_4096,gpu_cache_dir_app_files_no_sampler,gpu_cache_dir_null_no_sampler,gpu_text_only_null_modalities",
        )
        textFields.assertValue("gpu_cache_dir_mode", "gallery_like_null_for_app_model_path")
        textFields.assertValue("gpu_engine_config_model_path", "/models/gemma-4-E2B-it.litertlm")
        textFields.assertValue("gpu_engine_config_model_path_tail", "gemma-4-E2B-it.litertlm")
        textFields.assertValue("gpu_engine_config_cache_dir", "null")
        textFields.assertValue("gpu_engine_config_backend", "GPU")
        textFields.assertValue("gpu_engine_config_vision_backend", "null")
        textFields.assertValue("gpu_engine_config_audio_backend", "null")
        textFields.assertValue("gpu_engine_config_max_tokens", "1024")
        textFields.assertValue("gpu_engine_initialize_call_state", "not_reached_engine_constructor_pending")
        textFields.assertValue("gpu_timeout_checkpoint", "engine_constructor")
        textFields.assertValue("generate_call_started_at_elapsed_ms", "unavailable")
        textFields.assertValue("first_token_received_at_elapsed_ms", "unavailable")
        textFields.assertValue("generate_before_first_token_elapsed_ms", "unavailable")
        textFields.assertValue("gpu_generate_before_first_token_timeout_suspected", "false")
        textFields.assertValue("gpu_sampler_config_enabled", "true")
        textFields.assertValue("gpu_sampler_config_top_k", "64")
        textFields.assertValue("gpu_sampler_config_top_p", "0.95")
        textFields.assertValue("gpu_sampler_config_temperature", "1.0")
        textFields.assertValue("gpu_sampler_acceleration_policy", "gallery_sampler_config")
        textFields.assertValue("gpu_conversation_config_sampler_present", "true")
        textFields.assertValue("edge_gallery_e2b_allowlist_max_tokens", "4096")
        textFields.assertValue("gpu_max_tokens_alignment", "differs_from_edge_gallery_e2b_allowlist")
        textFields.assertValue("gpu_options_configured", "false")
        textFields.assertValue("gpu_options_source", "EngineConfig_backend_only_no_explicit_GpuOptions")
        textFields.assertValue("gpu_edge_gallery_diff_applied", "true")
        textFields.assertValue("gpu_litert_executor_error_file", "unavailable")
        textFields.assertValue("gpu_failure_interpretation", "unknown")
        assertStandardLiteRtLmApiFields(textFields)
        textFields.assertValue("selected_model_backend_constraint_hint", "not_detected_by_path")
        textFields.assertValue("selected_model_artisan_hint", "not_detected_by_path")
        textFields.assertValue(
            "edge_gallery_artisan_static_evidence",
            "GPU_ARTISAN,CPU_ARTISAN,GOOGLE_TENSOR_ARTISAN,Artisan_model_detected,LlmGpuArtisanExecutor",
        )
        textFields.assertValue("gpu_generate_started", "false")
        textFields.assertValue("gpu_first_token_received", "false")
        textFields.assertValue("gpu_stale_callback_ignored", "true")
    }

    @Test
    fun `LiteRT LM artisan API diagnostics provide model path hints without creating engine`() {
        val diagnostics = buildLiteRtLmBackendArtisanApiDiagnostics(
            selectedModelPath = "/models/gemma-4-E2B-it_qualcomm_sm8750.litertlm",
        )

        assertEquals("CPU,GPU,NPU", diagnostics.backendCandidates)
        assertEquals("false", diagnostics.gpuArtisanAvailable)
        assertEquals("false", diagnostics.cpuArtisanAvailable)
        assertEquals("false", diagnostics.googleTensorArtisanAvailable)
        assertEquals("false", diagnostics.engineConfigArtisanApiAvailable)
        assertEquals("false", diagnostics.runtimeConfigAvailable)
        assertEquals("false", diagnostics.backendConstraintApiAvailable)
        assertEquals("false", diagnostics.preferredEngineTypeApiAvailable)
        assertEquals("path_contains_sm8750_or_qualcomm", diagnostics.selectedModelBackendConstraintHint)
        assertEquals("not_detected_by_path", diagnostics.selectedModelArtisanHint)
        assertEquals(
            "GPU_ARTISAN,CPU_ARTISAN,GOOGLE_TENSOR_ARTISAN,Artisan_model_detected,LlmGpuArtisanExecutor",
            diagnostics.edgeGalleryArtisanStaticEvidence,
        )
        assertEquals("Backend.GPU,GPU", diagnostics.runtimeExecutorCandidates)
        assertEquals("public_api_executor_selection_surface_unavailable", diagnostics.runtimeExecutorSelectionHint)
        assertEquals("public_api_backend_constraint_surface_unavailable", diagnostics.runtimeBackendConstraintHint)
        assertEquals("native_or_internal_compiled_model_executor_only", diagnostics.runtimeCompiledModelExecutorHint)
        assertEquals("public_backend_gpu_only", diagnostics.runtimeGpuExecutorHint)
        assertEquals("edge_gallery_static_only_public_api_unavailable", diagnostics.runtimeArtisanEvidence)
    }

    @Test
    fun `model backend hint ignores application id gpu segment for generic CPU model`() {
        val diagnostics = buildLiteRtLmBackendArtisanApiDiagnostics(
            selectedModelPath =
                "/data/user/0/io.github.ninbyo02.lami.gpustandardminimal/files/local_models/gemma-4-E2B-it.litertlm",
        )

        assertEquals("not_detected_by_path", diagnostics.selectedModelBackendConstraintHint)
        assertEquals("not_detected_by_path", diagnostics.selectedModelArtisanHint)
    }

    @Test
    fun `GPU watchdog compact classifies generate before first token timeout`() {
        val routeContext = buildLocalRouteDiagnosticContext(
            selectedModelName = "gemma-4-E2B-it",
            selectedModelFile = "/models/gemma-4-E2B-it.litertlm",
            preferredBackend = "GPU",
            npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
            shouldEnterNpuS1 = false,
            localRouteEntered = true,
        )
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "timeout_failure",
            context = routeContext,
            flags = LocalRouteDiagnosticFlags(
                heldEngineExists = true,
                heldEngineReused = false,
                engineConfigBuildStarted = true,
                engineConfigBuildFinished = true,
                engineCreateStarted = true,
                engineCreateFinished = true,
                engineInitializeStarted = true,
                engineInitializeFinished = true,
                conversationCreateStarted = true,
                conversationCreateFinished = true,
                generateStarted = true,
                generateStartedElapsedMs = 1_234L,
                firstTokenReceived = false,
                failureStage = "gpu_watchdog_timeout",
                fallbackUsed = false,
                staleCallbackIgnored = true,
                gpuConfigDiagnostics = buildGpuRouteConfigDiagnostics(
                    modelPath = "/models/gemma-4-E2B-it.litertlm",
                    cacheDirPath = "/data/user/0/io.github.ninbyo02.lami/cache",
                    preferredBackend = "GPU",
                    experimentMode = GPU_EXPERIMENT_MODE_NO_SAMPLING_ACCELERATION,
                ),
            ),
            elapsedMs = 60_001L,
        )
        val text = buildLocalInferenceFailureCompactDiagnosticsText(
            buildLocalInferenceFailureCompactInputFromTrace(
                inputPrompt = "こんにちは",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                npuStandardRouteMode = NpuStandardRouteMode.OFF,
                trace = LocalInferenceTrace(
                    localModelDisplayName = "gemma-4-E2B-it",
                    mediaPipeProbeModelPath = "/models/gemma-4-E2B-it.litertlm",
                    requestedPreferredBackend = "GPU",
                    appliedPreferredBackend = "GPU",
                    preferredBackendApplyResult = "timeout",
                    localFailureDiagnosticsText = routeDiagnostics,
                ),
                reason = "gpu_watchdog_timeout",
                routeContext = routeContext,
                timeout = true,
            ),
        )

        val textFields = DiagnosticFields.parse(text)
        textFields.assertValue("failure_stage", "gpu_watchdog_timeout")
        textFields.assertValue("gpu_watchdog_failure_stage", "gpu_watchdog_timeout_generate_before_first_token")
        textFields.assertValue("gpu_timeout_stage", "generate_before_first_token")
        textFields.assertValue("gpu_engine_initialize_finished", "true")
        textFields.assertValue("gpu_conversation_create_finished", "true")
        textFields.assertValue("gpu_generate_started", "true")
        textFields.assertValue("gpu_first_token_received", "false")
        textFields.assertValue("gpu_last_known_stage", "generate_started")
        textFields.assertValue("gpu_timeout_checkpoint", "generate_started")
        textFields.assertValue("generate_call_started_at_elapsed_ms", "1234")
        textFields.assertValue("first_token_received_at_elapsed_ms", "unavailable")
        textFields.assertValue("generate_before_first_token_elapsed_ms", "58767")
        textFields.assertValue("gpu_generate_before_first_token_timeout_suspected", "true")
        textFields.assertValue("stale_callback_ignored", "true")
        textFields.assertValue("held_engine_exists", "true")
        textFields.assertValue("held_engine_reused", "false")
        textFields.assertValue("experiment_mode", "gpu_no_sampling_acceleration")
        textFields.assertValue("gpu_sampler_config_enabled", "false")
        textFields.assertValue("gpu_conversation_config_sampler_present", "false")
        textFields.assertValue("gpu_sampler_acceleration_policy", "conversation_config_without_sampler")
        textFields.assertValue("gpu_failure_interpretation", "normal_route_generate_hangs_after_successful_initialize")
        textFields.assertValue("gpu_route_divergence_point", "normal_route_generate_started_before_first_token_timeout")
    }

    @Test
    fun `GPU timeout compact includes generate callback lifecycle diagnostics`() {
        val routeContext = buildLocalRouteDiagnosticContext(
            selectedModelName = "gemma-4-E2B-it",
            selectedModelFile = "/models/gemma-4-E2B-it.litertlm",
            preferredBackend = "GPU",
            npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
            shouldEnterNpuS1 = false,
            localRouteEntered = true,
        )
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "timeout_failure",
            context = routeContext,
            flags = LocalRouteDiagnosticFlags(
                heldEngineExists = true,
                engineCreateStarted = true,
                engineCreateFinished = true,
                engineInitializeStarted = true,
                engineInitializeFinished = true,
                conversationCreateStarted = true,
                conversationCreateFinished = true,
                generateStarted = true,
                generateStartedElapsedMs = 1_000L,
                firstTokenReceived = false,
                failureStage = "gpu_watchdog_timeout",
                staleCallbackIgnored = false,
                gpuGenerateProbeMode = GPU_GENERATE_PROBE_MODE_RAW_CALLBACK_ONLY,
                gpuGenerateCallEntered = true,
                gpuGenerateCallReturned = true,
                gpuCallbackInvokedCount = 0,
                gpuCallbackEmptyTextCount = 0,
                gpuCallbackNonEmptyTextCount = 0,
                gpuCallbackDoneTrueSeen = false,
                gpuCallbackErrorSeen = false,
                gpuCallbackExceptionClass = "none",
                gpuCallbackExceptionMessage = "none",
                gpuCallbackExceptionChain = "none",
                gpuCallbackExceptionStage = "none",
            ),
            elapsedMs = 60_000L,
        )
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            buildLocalInferenceFailureCompactInputFromTrace(
                inputPrompt = "こんにちは",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                npuStandardRouteMode = NpuStandardRouteMode.OFF,
                trace = LocalInferenceTrace(
                    requestedPreferredBackend = "GPU",
                    appliedPreferredBackend = "GPU",
                    preferredBackendApplyResult = "timeout",
                    localFailureDiagnosticsText = routeDiagnostics,
                ),
                routeContext = routeContext,
                timeout = true,
            ),
        )

        val routeDiagnosticsFields = DiagnosticFields.parse(routeDiagnostics)
        routeDiagnosticsFields.assertValue("debug_lami_gpu_generate_probe_mode", "raw_callback_only")
        routeDiagnosticsFields.assertValue("gpu_generate_call_entered", "true")
        routeDiagnosticsFields.assertValue("gpu_generate_call_returned", "true")
        routeDiagnosticsFields.assertValue("gpu_callback_invoked_count", "0")
        routeDiagnosticsFields.assertValue("gpu_generate_stall_interpretation", "native_generate_no_callback")
        routeDiagnosticsFields.assertValue("callback_route_diff", "gpu_generate_entered_no_callback")
        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("debug_lami_gpu_generate_probe_mode", "raw_callback_only")
        compactFields.assertValue("gpu_generate_call_entered", "true")
        compactFields.assertValue("gpu_generate_call_returned", "true")
        compactFields.assertValue("gpu_callback_invoked_count", "0")
        compactFields.assertValue("gpu_done_true_seen", "false")
        compactFields.assertValue("gpu_callback_exception_class", "none")
        compactFields.assertValue("gpu_generate_stall_interpretation", "native_generate_no_callback")
        compactFields.assertValue("callback_route_diff", "gpu_generate_entered_no_callback")
    }

    @Test
    fun `GPU raw callback non-empty text is diagnostic success not compiled model failure`() {
        val routeContext = buildLocalRouteDiagnosticContext(
            selectedModelName = "gemma-4-E2B-it-edge-gallery.litertlm",
            selectedModelFile = "/sdcard/Download/gemma-4-E2B-it-edge-gallery.litertlm",
            preferredBackend = "GPU",
            npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
            shouldEnterNpuS1 = false,
            localRouteEntered = true,
        )
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "gpu_raw_callback_probe_success",
            context = routeContext,
            flags = LocalRouteDiagnosticFlags(
                heldEngineExists = true,
                engineCreateStarted = true,
                engineCreateFinished = true,
                engineInitializeStarted = true,
                engineInitializeFinished = true,
                conversationCreateStarted = true,
                conversationCreateFinished = true,
                generateStarted = true,
                generateStartedElapsedMs = 1_000L,
                firstTokenReceived = true,
                firstTokenElapsedMs = 1_200L,
                failureStage = "gpu_raw_callback_probe_success",
                staleCallbackIgnored = false,
                gpuGenerateProbeMode = GPU_GENERATE_PROBE_MODE_RAW_CALLBACK_ONLY,
                gpuGenerateCallEntered = true,
                gpuGenerateCallReturned = true,
                gpuCallbackInvokedCount = 12,
                gpuCallbackEmptyTextCount = 0,
                gpuCallbackNonEmptyTextCount = 12,
                gpuCallbackLastTextLength = 3,
                gpuCallbackLastTextHead = "_😊",
                gpuCallbackDoneTrueSeen = true,
                gpuCallbackErrorSeen = false,
                gpuCallbackExceptionClass = "none",
                gpuCallbackExceptionMessage = "none",
                gpuCallbackExceptionChain = "none",
                gpuCallbackExceptionStage = "none",
            ),
            elapsedMs = 1_500L,
        )
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            buildLocalInferenceFailureCompactInputFromTrace(
                inputPrompt = "こんにちは",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                npuStandardRouteMode = NpuStandardRouteMode.OFF,
                trace = LocalInferenceTrace(
                    requestedPreferredBackend = "GPU",
                    appliedPreferredBackend = "GPU",
                    preferredBackendApplyResult = "gpu-raw-callback-probe-success-skipped-post-processing",
                    localFailureDiagnosticsText = routeDiagnostics,
                ),
                status = "diagnostic_success",
                reason = "gpu_raw_callback_probe_success",
                failureStage = "gpu_raw_callback_probe_success",
                routeContext = routeContext,
                timeout = false,
            ),
        )

        val routeDiagnosticsFields = DiagnosticFields.parse(routeDiagnostics)
        routeDiagnosticsFields.assertValue("failure_stage", "gpu_raw_callback_probe_success")
        routeDiagnosticsFields.assertValue("gpu_callback_non_empty_text_count", "12")
        routeDiagnosticsFields.assertValue("gpu_generate_stall_interpretation", "gpu_callback_text_observed")
        routeDiagnosticsFields.assertValue("gpu_callback_success_classification", "gpu_callback_text_observed")
        routeDiagnosticsFields.assertValue("gpu_raw_callback_probe_status", "success")
        routeDiagnosticsFields.assertValue("gpu_failure_interpretation", "gpu_raw_callback_success_ui_path_needs_promotion")
        routeDiagnosticsFields.assertValue("litert_compiled_model_executor_failure_category", "unknown")
        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("status", "diagnostic_success")
        compactFields.assertValue("reason", "gpu_raw_callback_probe_success")
        compactFields.assertValue("failure_stage", "gpu_raw_callback_probe_success")
        compactFields.assertValue("gpu_raw_callback_probe_status", "success")
        compactFields.assertValue("gpu_failure_interpretation", "gpu_raw_callback_success_ui_path_needs_promotion")
        compactFields.assertValue("litert_compiled_model_executor_failure_category", "unknown")
        compactFields.assertValue("gpu_generate_exception_summary", "unknown")
    }

    @Test
    fun `GPU callback to UI mode records promoted callback text diagnostics`() {
        val routeContext = buildLocalRouteDiagnosticContext(
            selectedModelName = "gemma-4-E2B-it-edge-gallery.litertlm",
            selectedModelFile = "/sdcard/Download/gemma-4-E2B-it-edge-gallery.litertlm",
            preferredBackend = "GPU",
            npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
            shouldEnterNpuS1 = false,
            localRouteEntered = true,
        )
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "generate_ui_append_finished",
            context = routeContext,
            flags = LocalRouteDiagnosticFlags(
                heldEngineExists = true,
                engineCreateFinished = true,
                conversationCreateStarted = true,
                conversationCreateFinished = true,
                generateStarted = true,
                firstTokenReceived = true,
                gpuGenerateProbeMode = GPU_GENERATE_PROBE_MODE_CALLBACK_TO_UI,
                gpuGenerateCallEntered = true,
                gpuGenerateCallReturned = true,
                gpuCallbackInvokedCount = 3,
                gpuCallbackNonEmptyTextCount = 3,
                gpuCallbackLastTextLength = 7,
                gpuCallbackLastTextHead = "こんにちは",
                gpuCallbackToUiEnabled = true,
                gpuCallbackTextPromotedToUi = true,
                gpuCallbackPromotedTextLength = 7,
                gpuCallbackPromotedNonEmptyCount = 3,
                gpuCallbackSuccessClassification = "gpu_callback_text_promoted_to_ui",
                gpuUiAppendStarted = true,
                gpuUiAppendFinished = true,
                gpuUiFirstVisibleTextElapsedMs = 1_111L,
                gpuStreamingCompletionReason = "flow_completed_non_empty_response",
            ),
            elapsedMs = 1_400L,
        )
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            buildLocalInferenceFailureCompactInputFromTrace(
                inputPrompt = "こんにちは",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                npuStandardRouteMode = NpuStandardRouteMode.OFF,
                trace = LocalInferenceTrace(
                    requestedPreferredBackend = "GPU",
                    appliedPreferredBackend = "GPU",
                    preferredBackendApplyResult = "applied",
                    localFailureDiagnosticsText = routeDiagnostics,
                ),
                status = "success",
                reason = "gpu_callback_to_ui_success",
                failureStage = "none",
                routeContext = routeContext,
                timeout = false,
            ),
        )

        val routeDiagnosticsFields = DiagnosticFields.parse(routeDiagnostics)
        routeDiagnosticsFields.assertValue("debug_lami_gpu_generate_probe_mode", "callback_to_ui")
        routeDiagnosticsFields.assertValue("gpu_callback_to_ui_enabled", "true")
        routeDiagnosticsFields.assertValue("gpu_callback_text_promoted_to_ui", "true")
        routeDiagnosticsFields.assertValue("gpu_callback_promoted_text_length", "7")
        routeDiagnosticsFields.assertValue("gpu_callback_promoted_non_empty_count", "3")
        routeDiagnosticsFields.assertValue("gpu_callback_success_classification", "gpu_callback_text_promoted_to_ui")
        routeDiagnosticsFields.assertValue("gpu_ui_append_started", "true")
        routeDiagnosticsFields.assertValue("gpu_ui_append_finished", "true")
        routeDiagnosticsFields.assertValue("gpu_ui_first_visible_text_elapsed_ms", "1111")
        routeDiagnosticsFields.assertValue("gpu_streaming_completion_reason", "flow_completed_non_empty_response")
        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("status", "success")
        compactFields.assertValue("gpu_callback_to_ui_enabled", "true")
        compactFields.assertValue("gpu_callback_text_promoted_to_ui", "true")
        compactFields.assertValue("gpu_callback_success_classification", "gpu_callback_text_promoted_to_ui")
    }

    @Test
    fun `GPU normal callback streaming mode records success diagnostics`() {
        val routeContext = buildLocalRouteDiagnosticContext(
            selectedModelName = "gemma-4-E2B-it-edge-gallery.litertlm",
            selectedModelFile = "/sdcard/Download/gemma-4-E2B-it-edge-gallery.litertlm",
            preferredBackend = "GPU",
            npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
            shouldEnterNpuS1 = false,
            localRouteEntered = true,
        )
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "generate_streaming_completed",
            context = routeContext,
            flags = LocalRouteDiagnosticFlags(
                heldEngineExists = true,
                engineCreateFinished = true,
                conversationCreateStarted = true,
                conversationCreateFinished = true,
                generateStarted = true,
                firstTokenReceived = true,
                gpuGenerateProbeMode = GPU_GENERATE_PROBE_MODE_NORMAL_CALLBACK_STREAMING,
                gpuGenerateCallEntered = true,
                gpuGenerateCallReturned = true,
                gpuCallbackInvokedCount = 12,
                gpuCallbackNonEmptyTextCount = 12,
                gpuCallbackLastTextLength = 3,
                gpuCallbackLastTextHead = "_😊",
                gpuCallbackToUiEnabled = true,
                gpuCallbackTextPromotedToUi = true,
                gpuCallbackPromotedTextLength = 16,
                gpuCallbackPromotedNonEmptyCount = 12,
                gpuCallbackSuccessClassification = "gpu_callback_text_promoted_to_ui",
                gpuUiAppendStarted = true,
                gpuUiAppendFinished = true,
                gpuUiFirstVisibleTextElapsedMs = 370L,
                gpuStreamingCompletionReason = "flow_completed_non_empty_response",
            ),
            elapsedMs = 1_500L,
        )
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            buildLocalInferenceFailureCompactInputFromTrace(
                inputPrompt = "こんにちは",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                npuStandardRouteMode = NpuStandardRouteMode.OFF,
                trace = LocalInferenceTrace(
                    requestedPreferredBackend = "GPU",
                    appliedPreferredBackend = "GPU",
                    preferredBackendApplyResult = "applied",
                    localFailureDiagnosticsText = routeDiagnostics,
                ),
                status = "success",
                reason = "gpu_normal_callback_streaming_success",
                failureStage = "none",
                routeContext = routeContext,
                timeout = false,
            ),
        )

        val routeDiagnosticsFields = DiagnosticFields.parse(routeDiagnostics)
        routeDiagnosticsFields.assertValue("debug_lami_gpu_generate_probe_mode", "normal_callback_streaming")
        routeDiagnosticsFields.assertValue("gpu_callback_to_ui_enabled", "true")
        routeDiagnosticsFields.assertValue("gpu_callback_text_promoted_to_ui", "true")
        routeDiagnosticsFields.assertValue("gpu_ui_append_finished", "true")
        routeDiagnosticsFields.assertValue("gpu_streaming_completion_reason", "flow_completed_non_empty_response")
        routeDiagnosticsFields.assertValue("gpu_generate_stall_interpretation", "gpu_callback_text_observed")
        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("status", "success")
        compactFields.assertValue("failure_stage", "none")
        compactFields.assertValue("debug_lami_gpu_generate_probe_mode", "normal_callback_streaming")
        compactFields.assertValue("gpu_callback_text_promoted_to_ui", "true")
        compactFields.assertValue("gpu_ui_append_finished", "true")
    }

    @Test
    fun `GPU guarded normal route callback streaming records success diagnostics`() {
        val routeContext = buildLocalRouteDiagnosticContext(
            selectedModelName = "gemma-4-E2B-it-edge-gallery.litertlm",
            selectedModelFile = "/sdcard/Download/gemma-4-E2B-it-edge-gallery.litertlm",
            preferredBackend = "GPU",
            npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
            shouldEnterNpuS1 = false,
            localRouteEntered = true,
        )
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "generate_streaming_completed",
            context = routeContext,
            flags = LocalRouteDiagnosticFlags(
                heldEngineExists = true,
                heldEngineReused = true,
                engineCreateFinished = true,
                conversationCreateStarted = true,
                conversationCreateFinished = true,
                generateStarted = true,
                firstTokenReceived = true,
                firstTokenElapsedMs = 486L,
                gpuGenerateProbeMode = GPU_GENERATE_PROBE_MODE_NORMAL,
                gpuGenerateCallEntered = true,
                gpuGenerateCallReturned = true,
                gpuCallbackInvokedCount = 461,
                gpuCallbackNonEmptyTextCount = 461,
                gpuCallbackLastTextLength = 24,
                gpuCallbackLastTextHead = "材料リスト",
                gpuCallbackDoneTrueSeen = true,
                gpuCallbackToUiEnabled = true,
                gpuCallbackTextPromotedToUi = true,
                gpuCallbackPromotedTextLength = 1_200,
                gpuCallbackPromotedNonEmptyCount = 461,
                gpuCallbackSuccessClassification = "gpu_callback_text_promoted_to_ui",
                gpuUiAppendStarted = true,
                gpuUiAppendFinished = true,
                gpuUiFirstVisibleTextElapsedMs = 486L,
                gpuStreamingCompletionReason = "flow_completed_non_empty_response",
                gpuNormalRouteUseCallbackStreaming = true,
                gpuCallbackStreamingPathSelected = true,
                gpuCallbackStreamingPathReason = "dev_gate_normal_route",
                gpuCallbackStreamingSuccessCount = 1,
                gpuCallbackStreamingEmptyCallbackCount = 0,
                gpuCallbackStreamingNonEmptyCallbackCount = 461,
                gpuCallbackStreamingDoneTrueSeen = true,
                gpuCallbackStreamingFinalTextLength = 1_200,
                gpuCallbackStreamingReusedHeldEngine = true,
                gpuCallbackStreamingCompletionReason = "flow_completed_non_empty_response",
                gpuCallbackStreamingFailureReason = "none",
                standardGpuRuntimeAlignmentCandidateEnabled = true,
                standardGpuRuntimeAlignmentCandidateEligible = true,
                standardGpuRuntimeAlignmentCandidateBlockReason = "none",
                standardGpuRuntimeAlignmentCandidateModelSizeBytes = "2588147712",
                standardGpuRuntimeAlignmentCandidateModelIdentityHint = "edge_gallery_e2b_expected",
                standardGpuRuntimeAlignmentCandidateRuntimeStack = "standardDebug_dev_gate",
                standardGpuRuntimeAlignmentCandidateResult = "success",
            ),
            elapsedMs = 18_000L,
        )
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            buildLocalInferenceFailureCompactInputFromTrace(
                inputPrompt = "カレーの材料をお願いします。",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                npuStandardRouteMode = NpuStandardRouteMode.OFF,
                trace = LocalInferenceTrace(
                    requestedPreferredBackend = "GPU",
                    appliedPreferredBackend = "GPU",
                    preferredBackendApplyResult = "applied",
                    localFailureDiagnosticsText = routeDiagnostics,
                ),
                status = "success",
                reason = "gpu_guarded_callback_streaming_success",
                failureStage = "none",
                routeContext = routeContext,
                timeout = false,
            ),
        )

        val routeDiagnosticsFields = DiagnosticFields.parse(routeDiagnostics)
        routeDiagnosticsFields.assertValue("debug_lami_gpu_generate_probe_mode", "normal")
        routeDiagnosticsFields.assertValue("gpu_normal_route_use_callback_streaming", "true")
        routeDiagnosticsFields.assertValue("gpu_callback_streaming_path_selected", "true")
        routeDiagnosticsFields.assertValue("gpu_callback_streaming_path_reason", "dev_gate_normal_route")
        routeDiagnosticsFields.assertValue("gpu_callback_streaming_success_count", "1")
        routeDiagnosticsFields.assertValue("gpu_callback_streaming_non_empty_callback_count", "461")
        routeDiagnosticsFields.assertValue("gpu_callback_streaming_done_true_seen", "true")
        routeDiagnosticsFields.assertValue("gpu_callback_streaming_final_text_length", "1200")
        routeDiagnosticsFields.assertValue("gpu_callback_streaming_reused_held_engine", "true")
        routeDiagnosticsFields.assertValue("gpu_callback_streaming_completion_reason", "flow_completed_non_empty_response")
        routeDiagnosticsFields.assertValue("gpu_callback_streaming_failure_reason", "none")
        routeDiagnosticsFields.assertValue("standard_gpu_probe_expected_edge_gallery_e2b", "true")
        routeDiagnosticsFields.assertValue("standard_gpu_probe_model_size_bytes", "2588147712")
        routeDiagnosticsFields.assertValue(
            "standard_gpu_probe_model_sha256_expected",
            "181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c",
        )
        routeDiagnosticsFields.assertValue("standard_gpu_probe_model_sha256_actual", "device_unavailable")
        routeDiagnosticsFields.assertValue("standard_gpu_probe_model_identity_hint", "edge_gallery_e2b_expected")
        routeDiagnosticsFields.assertValue("standard_gpu_probe_runtime_stack", "standardDebug")
        routeDiagnosticsFields.assertValue("standard_gpu_probe_callback_streaming_gate", "true")
        routeDiagnosticsFields.assertValue("standard_gpu_probe_result_candidate", "success")
        routeDiagnosticsFields.assertValue("standard_gpu_runtime_alignment_candidate_enabled", "true")
        routeDiagnosticsFields.assertValue("standard_gpu_runtime_alignment_candidate_eligible", "true")
        routeDiagnosticsFields.assertValue("standard_gpu_runtime_alignment_candidate_block_reason", "none")
        routeDiagnosticsFields.assertValue("standard_gpu_runtime_alignment_candidate_model_size_bytes", "2588147712")
        routeDiagnosticsFields.assertValue("standard_gpu_runtime_alignment_candidate_model_identity_hint", "edge_gallery_e2b_expected")
        routeDiagnosticsFields.assertValue("standard_gpu_runtime_alignment_candidate_runtime_stack", "standardDebug_dev_gate")
        routeDiagnosticsFields.assertValue("standard_gpu_runtime_alignment_candidate_result", "success")
        routeDiagnosticsFields.assertValue("gpu_callback_text_promoted_to_ui", "true")
        routeDiagnosticsFields.assertValue("gpu_ui_append_finished", "true")
        routeDiagnosticsFields.assertValue("gpu_streaming_completion_reason", "flow_completed_non_empty_response")
        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("status", "success")
        compactFields.assertValue("failure_stage", "none")
        compactFields.assertValue("gpu_normal_route_use_callback_streaming", "true")
        compactFields.assertValue("gpu_callback_streaming_path_selected", "true")
        compactFields.assertValue("gpu_callback_streaming_failure_reason", "none")
        compactFields.assertValue("standard_gpu_probe_expected_edge_gallery_e2b", "true")
        compactFields.assertValue("standard_gpu_probe_result_candidate", "success")
        compactFields.assertValue("standard_gpu_runtime_alignment_candidate_enabled", "true")
        compactFields.assertValue("standard_gpu_runtime_alignment_candidate_eligible", "true")
        compactFields.assertValue("standard_gpu_runtime_alignment_candidate_result", "success")
    }

    @Test
    fun `Standard GPU probe classifies Edge Gallery E2B callback streaming failure`() {
        val routeContext = buildLocalRouteDiagnosticContext(
            selectedModelName = "gemma-4-E2B-it-edge-gallery.litertlm",
            selectedModelFile = "/sdcard/Download/gemma-4-E2B-it-edge-gallery.litertlm",
            preferredBackend = "GPU",
            npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
            shouldEnterNpuS1 = false,
            localRouteEntered = true,
        )
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "generate_exception",
            context = routeContext,
            flags = LocalRouteDiagnosticFlags(
                heldEngineExists = true,
                heldEngineReused = true,
                engineCreateFinished = true,
                conversationCreateStarted = true,
                conversationCreateFinished = true,
                generateStarted = true,
                firstTokenReceived = false,
                failureStage = "gpu_generate_compiled_model_invoke_failed",
                gpuGenerateProbeMode = GPU_GENERATE_PROBE_MODE_NORMAL,
                gpuGenerateCallEntered = true,
                gpuGenerateCallReturned = true,
                gpuGenerateExceptionSeen = true,
                gpuGenerateExceptionStatusCode = "13",
                gpuGenerateExceptionErrorFile = "runtime/executor/llm_litert_compiled_model_executor.cc",
                gpuGenerateExceptionErrorLine = "735",
                gpuGenerateExceptionSummary = "failed_to_invoke_compiled_model",
                liteRtLmErrorStatusCode = "13",
                liteRtLmErrorPrimaryFile = "runtime/executor/llm_litert_compiled_model_executor.cc",
                liteRtLmErrorPrimaryLine = "735",
                gpuNormalRouteUseCallbackStreaming = true,
                gpuCallbackStreamingPathSelected = true,
                gpuCallbackStreamingPathReason = "dev_gate_normal_route",
                gpuCallbackStreamingSuccessCount = 0,
                gpuCallbackStreamingFailureReason = "flow_response",
                standardGpuRuntimeAlignmentCandidateEnabled = true,
                standardGpuRuntimeAlignmentCandidateEligible = true,
                standardGpuRuntimeAlignmentCandidateBlockReason = "none",
                standardGpuRuntimeAlignmentCandidateModelSizeBytes = "2588147712",
                standardGpuRuntimeAlignmentCandidateModelIdentityHint = "edge_gallery_e2b_expected",
                standardGpuRuntimeAlignmentCandidateRuntimeStack = "standardDebug_dev_gate",
                standardGpuRuntimeAlignmentCandidateResult = "failure",
            ),
            elapsedMs = 2_000L,
        )
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            buildLocalInferenceFailureCompactInputFromTrace(
                inputPrompt = "こんにちは",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                npuStandardRouteMode = NpuStandardRouteMode.OFF,
                trace = LocalInferenceTrace(
                    requestedPreferredBackend = "GPU",
                    appliedPreferredBackend = "GPU",
                    preferredBackendApplyResult = "applied",
                    localFailureDiagnosticsText = routeDiagnostics,
                ),
                status = "failure",
                reason = "local_inference_failure",
                failureStage = "gpu_generate_compiled_model_invoke_failed",
                routeContext = routeContext,
                timeout = false,
            ),
        )

        val routeDiagnosticsFields = DiagnosticFields.parse(routeDiagnostics)
        routeDiagnosticsFields.assertValue("standard_gpu_probe_expected_edge_gallery_e2b", "true")
        routeDiagnosticsFields.assertValue("standard_gpu_probe_callback_streaming_gate", "true")
        routeDiagnosticsFields.assertValue("standard_gpu_probe_result_candidate", "failure")
        routeDiagnosticsFields.assertValue("standard_gpu_runtime_alignment_candidate_enabled", "true")
        routeDiagnosticsFields.assertValue("standard_gpu_runtime_alignment_candidate_eligible", "true")
        routeDiagnosticsFields.assertValue("standard_gpu_runtime_alignment_candidate_result", "failure")
        routeDiagnosticsFields.assertValue("standard_gpu_runtime_stack_mismatch_summary", "runtime_stack_mismatch_suspected")
        routeDiagnosticsFields.assertValue("standard_gpu_runtime_stack_single_so_swap_forbidden", "true")
        routeDiagnosticsFields.assertValue("standard_gpu_runtime_stack_promotion_blocked_reason", "standard_runtime_stack_not_aligned")
        routeDiagnosticsFields.assertValue("gpu_generate_exception_error_line", "735")
        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("standard_gpu_probe_expected_edge_gallery_e2b", "true")
        compactFields.assertValue("standard_gpu_probe_result_candidate", "failure")
        compactFields.assertValue("standard_gpu_runtime_alignment_candidate_result", "failure")
        compactFields.assertValue("standard_gpu_runtime_stack_mismatch_summary", "runtime_stack_mismatch_suspected")
        compactFields.assertValue("standard_gpu_runtime_stack_single_so_swap_forbidden", "true")
        compactFields.assertValue("standard_gpu_runtime_stack_promotion_blocked_reason", "standard_runtime_stack_not_aligned")
        compactFields.assertValue("litert_lm_error_status_code", "13")
    }

    @Test
    fun `Standard candidate failure remains classified as runtime stack mismatch in compact`() {
        val nativeDir = createNativeStackTestDir()
        val routeContext = buildLocalRouteDiagnosticContext(
            selectedModelName = "gemma-4-E2B-it-edge-gallery.litertlm",
            selectedModelFile = "/sdcard/Download/gemma-4-E2B-it-edge-gallery.litertlm",
            preferredBackend = "GPU",
            npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
            shouldEnterNpuS1 = false,
            localRouteEntered = true,
            nativeLibraryDir = nativeDir.absolutePath,
        )
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "generate_exception",
            context = routeContext,
            flags = LocalRouteDiagnosticFlags(
                engineCreateFinished = true,
                conversationCreateFinished = true,
                generateStarted = true,
                firstTokenReceived = false,
                failureStage = "gpu_generate_compiled_model_invoke_failed",
                gpuGenerateExceptionSeen = true,
                gpuGenerateExceptionStatusCode = "13",
                gpuGenerateExceptionErrorFile = "runtime/executor/llm_litert_compiled_model_executor.cc",
                gpuGenerateExceptionErrorLine = "735",
                gpuGenerateExceptionSummary = "failed_to_invoke_compiled_model",
                liteRtLmErrorStatusCode = "13",
                liteRtLmErrorPrimaryFile = "runtime/executor/llm_litert_compiled_model_executor.cc",
                liteRtLmErrorPrimaryLine = "735",
                gpuNormalRouteUseCallbackStreaming = true,
                gpuCallbackStreamingPathSelected = true,
                gpuCallbackStreamingFailureReason = "flow_response",
                standardGpuRuntimeAlignmentCandidateEnabled = true,
                standardGpuRuntimeAlignmentCandidateEligible = true,
                standardGpuRuntimeAlignmentCandidateBlockReason = "none",
                standardGpuRuntimeAlignmentCandidateModelSizeBytes = "2588147712",
                standardGpuRuntimeAlignmentCandidateModelIdentityHint = "edge_gallery_e2b_expected",
                standardGpuRuntimeAlignmentCandidateRuntimeStack = "standardDebug_dev_gate",
                standardGpuRuntimeAlignmentCandidateResult = "failure",
            ),
        )
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            buildLocalInferenceFailureCompactInputFromTrace(
                inputPrompt = "こんにちは",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                npuStandardRouteMode = NpuStandardRouteMode.OFF,
                trace = LocalInferenceTrace(
                    requestedPreferredBackend = "GPU",
                    appliedPreferredBackend = "GPU",
                    preferredBackendApplyResult = "applied",
                    localFailureDiagnosticsText = routeDiagnostics,
                ),
                failureStage = "gpu_generate_compiled_model_invoke_failed",
                routeContext = routeContext,
            ),
        )

        val routeDiagnosticsFields = DiagnosticFields.parse(routeDiagnostics)
        routeDiagnosticsFields.assertValue("runtime_stack_loaded_source_flavor", "standard")
        routeDiagnosticsFields.assertValue("runtime_stack_loaded_liblitert_present", "true")
        routeDiagnosticsFields.assertValue("runtime_stack_loaded_liblitertlm_jni_present", "true")
        routeDiagnosticsFields.assertValue("gpu_native_prefill_preinvoke_marker_expected", "qairt244_gpu_prefill_preinvoke_v1")
        routeDiagnosticsFields.assertValue("gpu_native_prefill_preinvoke_artifact_marker_present", "false")
        routeDiagnosticsFields.assertValue("gpu_native_prefill_preinvoke_native_hook_present", "false")
        routeDiagnosticsFields.assertValue("runtime_stack_loaded_dispatch_qualcomm_present", "true")
        routeDiagnosticsFields.assertValue("runtime_stack_loaded_compiler_plugin_qualcomm_present", "true")
        routeDiagnosticsFields.assertValue("runtime_stack_loaded_gemma_constraint_provider_present", "true")
        routeDiagnosticsFields.assertValue("runtime_stack_alignment_interpretation", "standard_runtime_stack_mismatch_candidate")
        routeDiagnosticsFields.assertValue(
            "standard_gpu_runtime_stack_mismatch_high_priority_candidates",
            "libLiteRt.so,liblitertlm_jni.so,libLiteRtDispatch_Qualcomm.so,libLiteRtCompilerPlugin_Qualcomm.so,libGemmaModelConstraintProvider.so",
        )
        routeDiagnosticsFields.assertValue(
            "standard_gpu_runtime_stack_required_alignment_unit",
            "libLiteRt.so+liblitertlm_jni.so+libLiteRtDispatch_Qualcomm.so+libLiteRtCompilerPlugin_Qualcomm.so+libGemmaModelConstraintProvider.so",
        )
        routeDiagnosticsFields.assertValue("standard_gpu_runtime_stack_mismatch_summary", "runtime_stack_mismatch_suspected")
        routeDiagnosticsFields.assertValue("standard_gpu_runtime_stack_promotion_blocked_reason", "standard_runtime_stack_not_aligned")
        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("runtime_stack_loaded_source_flavor", "standard")
        compactFields.assertValue("runtime_stack_loaded_liblitert_present", "true")
        compactFields.assertValue("runtime_stack_loaded_liblitertlm_jni_present", "true")
        compactFields.assertValue("gpu_native_prefill_preinvoke_marker_expected", "qairt244_gpu_prefill_preinvoke_v1")
        compactFields.assertValue("gpu_native_prefill_preinvoke_artifact_marker_present", "false")
        compactFields.assertValue("gpu_native_prefill_preinvoke_native_hook_present", "false")
        compactFields.assertValue("runtime_stack_alignment_interpretation", "standard_runtime_stack_mismatch_candidate")
        compactFields.assertValue("standard_gpu_runtime_alignment_candidate_result", "failure")
        compactFields.assertValue("standard_gpu_runtime_stack_mismatch_summary", "runtime_stack_mismatch_suspected")
        compactFields.assertValue("standard_gpu_runtime_stack_promotion_blocked_reason", "standard_runtime_stack_not_aligned")
    }

    @Test
    fun `GPU compact surfaces preinvoke marker presence from runtime lib when logcat breadcrumb is absent`() {
        val nativeDir = createNativeStackTestDir(
            litertLmJniPayload = "prefix qairt244_gpu_prefill_preinvoke_v1 jni_artifact_marker=reachable_from_liblitertlm_jni",
        )
        val routeContext = buildLocalRouteDiagnosticContext(
            selectedModelName = "gemma-4-E2B-it-edge-gallery.litertlm",
            selectedModelFile = "/sdcard/Download/gemma-4-E2B-it-edge-gallery.litertlm",
            preferredBackend = "GPU",
            npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
            shouldEnterNpuS1 = false,
            localRouteEntered = true,
            nativeLibraryDir = nativeDir.absolutePath,
        )
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "generate_exception",
            context = routeContext,
            flags = LocalRouteDiagnosticFlags(
                engineCreateFinished = true,
                conversationCreateFinished = true,
                generateStarted = true,
                firstTokenReceived = false,
                failureStage = "gpu_generate_compiled_model_invoke_failed",
                gpuGenerateExceptionSeen = true,
                gpuGenerateExceptionStatusCode = "13",
                gpuGenerateExceptionErrorFile = "runtime/executor/llm_litert_compiled_model_executor.cc",
                gpuGenerateExceptionErrorLine = "836",
                gpuGenerateExceptionSummary = "failed_to_invoke_compiled_model",
                liteRtLmErrorStatusCode = "13",
                liteRtLmErrorPrimaryFile = "runtime/executor/llm_litert_compiled_model_executor.cc",
                liteRtLmErrorPrimaryLine = "836",
            ),
        )
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            buildLocalInferenceFailureCompactInputFromTrace(
                inputPrompt = "こんにちは",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                npuStandardRouteMode = NpuStandardRouteMode.OFF,
                trace = LocalInferenceTrace(localFailureDiagnosticsText = routeDiagnostics),
                failureStage = "gpu_generate_compiled_model_invoke_failed",
                routeContext = routeContext,
            ),
        )

        val routeDiagnosticsFields = DiagnosticFields.parse(routeDiagnostics)
        routeDiagnosticsFields.assertValue("gpu_native_prefill_preinvoke_marker_expected", "qairt244_gpu_prefill_preinvoke_v1")
        routeDiagnosticsFields.assertValue("gpu_native_prefill_preinvoke_artifact_marker_present", "true")
        routeDiagnosticsFields.assertValue("gpu_native_prefill_preinvoke_artifact_marker_source", nativeDir.resolve("liblitertlm_jni.so").absolutePath)
        routeDiagnosticsFields.assertValue("gpu_native_prefill_preinvoke_native_hook_present", "false")
        routeDiagnosticsFields.assertValue("gpu_native_prefill_preinvoke_native_hook_result", "unavailable:UnsatisfiedLinkError")
        routeDiagnosticsFields.assertValue("qairt244_gpu_prefill_preinvoke_kotlin_bridge_call_result", "failure")
        routeDiagnosticsFields.assertValue("qairt244_gpu_prefill_preinvoke_native_marker_string", "unavailable")
        routeDiagnosticsFields.assertValue("qairt244_gpu_prefill_preinvoke_jni_symbol_available", "false")
        routeDiagnosticsFields.assertValue("qairt244_gpu_prefill_preinvoke_native_marker_available", "false")
        routeDiagnosticsFields.assertValue("qairt244_gpu_prefill_preinvoke_native_marker_exception_class", "UnsatisfiedLinkError")
        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("gpu_native_prefill_preinvoke_marker_expected", "qairt244_gpu_prefill_preinvoke_v1")
        compactFields.assertValue("gpu_native_prefill_preinvoke_artifact_marker_present", "true")
        compactFields.assertValue("gpu_native_prefill_preinvoke_artifact_marker_source", nativeDir.resolve("liblitertlm_jni.so").absolutePath)
        compactFields.assertValue("gpu_native_prefill_preinvoke_native_hook_present", "false")
        compactFields.assertValue("gpu_native_prefill_preinvoke_native_hook_result", "unavailable:UnsatisfiedLinkError")
        assertQairt244GpuNativeMarkerBridgeFieldsPresent(compact)
        compactFields.assertValue("qairt244_gpu_prefill_preinvoke_kotlin_bridge_call_result", "failure")
        compactFields.assertValue("qairt244_gpu_prefill_preinvoke_jni_symbol_available", "false")
        compactFields.assertValue("qairt244_gpu_prefill_preinvoke_native_marker_available", "false")
        compactFields.assertValue("qairt244_gpu_prefill_preinvoke_native_marker_exception_class", "UnsatisfiedLinkError")
        compactFields.assertValue("gpu_native_prefill_preinvoke_event", "unavailable")
    }

    @Test
    fun `Runtime alignment probe success keeps success stack interpretation`() {
        assertEquals(
            "runtime_alignment_probe_stack_success",
            resolveRuntimeNativeStackAlignmentInterpretation(
                sourceFlavor = "gpuRuntimeAlignmentProbe",
                standardCandidateResult = "unknown",
                runtimeAlignmentResult = "success",
            ),
        )
    }

    @Test
    fun `standard GPU minimal runtime candidate flavor keeps stack interpretation`() {
        assertEquals(
            "standard_gpu_minimal_runtime_candidate_stack_success",
            resolveRuntimeNativeStackAlignmentInterpretation(
                sourceFlavor = "standardGpuMinimalRuntimeCandidate",
                standardCandidateResult = "unknown",
                runtimeAlignmentResult = "success",
            ),
        )
        assertEquals(
            "standard_gpu_minimal_runtime_candidate_stack_failure",
            resolveRuntimeNativeStackAlignmentInterpretation(
                sourceFlavor = "standardGpuMinimalRuntimeCandidate",
                standardCandidateResult = "unknown",
                runtimeAlignmentResult = "failure",
            ),
        )
    }

    @Test
    fun `minimal runtime probe classifies callback streaming success`() {
        val result = resolveMinimalRuntimeProbeResultCandidateForDebug(
            flags = LocalRouteDiagnosticFlags(
                gpuCallbackTextPromotedToUi = true,
                gpuUiAppendFinished = true,
                gpuStreamingCompletionReason = "flow_completed_non_empty_response",
                gpuCallbackStreamingPathSelected = true,
            ),
            failureStage = "none",
        )

        assertEquals("success", result)
    }

    @Test
    fun `minimal runtime probe classifies GPU generate failure`() {
        val result = resolveMinimalRuntimeProbeResultCandidateForDebug(
            flags = LocalRouteDiagnosticFlags(
                gpuGenerateExceptionSeen = true,
                gpuGenerateExceptionStatusCode = "13",
                gpuGenerateExceptionErrorLine = "735",
                gpuCallbackStreamingPathSelected = true,
            ),
            failureStage = "gpu_generate_compiled_model_invoke_failed",
        )

        assertEquals("failure", result)
    }

    @Test
    fun `CPU and NPU routes do not emit GPU loaded runtime stack diagnostics`() {
        val cpuDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "success",
            context = buildLocalRouteDiagnosticContext(
                selectedModelName = "gemma-4-E2B-it.litertlm",
                selectedModelFile = "/sdcard/Download/gemma-4-E2B-it.litertlm",
                preferredBackend = "CPU",
                npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
                shouldEnterNpuS1 = false,
                localRouteEntered = true,
                nativeLibraryDir = createNativeStackTestDir().absolutePath,
            ),
            flags = LocalRouteDiagnosticFlags(failureStage = "none"),
        )
        val npuDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "success",
            context = buildLocalRouteDiagnosticContext(
                selectedModelName = "gemma-4-E2B-it_qualcomm_sm8750.litertlm",
                selectedModelFile = "/sdcard/Download/gemma-4-E2B-it_qualcomm_sm8750.litertlm",
                preferredBackend = "NPU_S1",
                npuStandardRouteMode = NpuStandardRouteMode.S1_ONLY.name,
                effectiveNpuStandardRouteMode = NpuStandardRouteMode.S1_ONLY.name,
                shouldEnterNpuS1 = true,
                localRouteEntered = false,
                nativeLibraryDir = createNativeStackTestDir().absolutePath,
            ),
            flags = LocalRouteDiagnosticFlags(failureStage = "none"),
        )

        val cpuDiagnosticsFields = DiagnosticFields.parse(cpuDiagnostics)
        cpuDiagnosticsFields.assertAbsent("runtime_stack_loaded_source_flavor")
        val npuDiagnosticsFields = DiagnosticFields.parse(npuDiagnostics)
        npuDiagnosticsFields.assertAbsent("runtime_stack_loaded_source_flavor")
        cpuDiagnosticsFields.assertAbsent("minimal_runtime_probe_flavor")
        npuDiagnosticsFields.assertAbsent("minimal_runtime_probe_flavor")
        cpuDiagnosticsFields.assertAbsent("standard_gpu_minimal_runtime_candidate_flavor")
        npuDiagnosticsFields.assertAbsent("standard_gpu_minimal_runtime_candidate_flavor")
        cpuDiagnosticsFields.assertAbsent("standard_gpu_minimal_runtime_candidate_enabled")
        npuDiagnosticsFields.assertAbsent("standard_gpu_minimal_runtime_candidate_enabled")
        cpuDiagnosticsFields.assertAbsent("standard_gpu_runtime_stack_mismatch_summary")
        npuDiagnosticsFields.assertAbsent("standard_gpu_runtime_stack_mismatch_summary")
        cpuDiagnosticsFields.assertAbsent("gpu_native_prefill_preinvoke_marker_expected")
        npuDiagnosticsFields.assertAbsent("gpu_native_prefill_preinvoke_marker_expected")
        cpuDiagnosticsFields.assertAbsent("gpu_native_prefill_preinvoke_artifact_marker_present")
        npuDiagnosticsFields.assertAbsent("gpu_native_prefill_preinvoke_artifact_marker_present")
    }

    @Test
    fun `standard candidate gate off does not add standard runtime diagnostics to normal GPU model`() {
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "generate_exception",
            context = buildLocalRouteDiagnosticContext(
                selectedModelName = "some-other-model.litertlm",
                selectedModelFile = "/sdcard/Download/some-other-model.litertlm",
                preferredBackend = "GPU",
                npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
                shouldEnterNpuS1 = false,
                localRouteEntered = true,
            ),
            flags = LocalRouteDiagnosticFlags(
                failureStage = "gpu_generate_compiled_model_invoke_failed",
                gpuGenerateExceptionSeen = true,
                gpuGenerateExceptionErrorLine = "735",
                gpuNormalRouteUseCallbackStreaming = false,
            ),
        )

        val routeDiagnosticsFields = DiagnosticFields.parse(routeDiagnostics)
        routeDiagnosticsFields.assertAbsent("standard_gpu_runtime_alignment_candidate_enabled")
        routeDiagnosticsFields.assertAbsent("standard_gpu_runtime_stack_mismatch_summary")
    }

    @Test
    fun `Standard GPU runtime alignment candidate is disabled by default in diagnostics`() {
        val routeContext = buildLocalRouteDiagnosticContext(
            selectedModelName = "gemma-4-E2B-it-edge-gallery.litertlm",
            selectedModelFile = "/sdcard/Download/gemma-4-E2B-it-edge-gallery.litertlm",
            preferredBackend = "GPU",
            npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
            shouldEnterNpuS1 = false,
            localRouteEntered = true,
        )
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "generate_exception",
            context = routeContext,
            flags = LocalRouteDiagnosticFlags(
                heldEngineExists = true,
                engineCreateFinished = true,
                conversationCreateStarted = true,
                conversationCreateFinished = true,
                generateStarted = true,
                firstTokenReceived = false,
                failureStage = "gpu_generate_compiled_model_invoke_failed",
                gpuGenerateExceptionSeen = true,
                gpuGenerateExceptionStatusCode = "13",
                gpuGenerateExceptionErrorFile = "runtime/executor/llm_litert_compiled_model_executor.cc",
                gpuGenerateExceptionErrorLine = "735",
                gpuGenerateExceptionSummary = "failed_to_invoke_compiled_model",
                gpuNormalRouteUseCallbackStreaming = false,
                gpuCallbackStreamingPathSelected = false,
            ),
            elapsedMs = 2_000L,
        )

        val routeDiagnosticsFields = DiagnosticFields.parse(routeDiagnostics)
        routeDiagnosticsFields.assertValue("standard_gpu_probe_expected_edge_gallery_e2b", "true")
        routeDiagnosticsFields.assertValue("standard_gpu_runtime_alignment_candidate_enabled", "false")
        routeDiagnosticsFields.assertValue("standard_gpu_runtime_alignment_candidate_eligible", "false")
        routeDiagnosticsFields.assertValue("standard_gpu_runtime_alignment_candidate_block_reason", "candidate_gate_disabled")
        routeDiagnosticsFields.assertValue("standard_gpu_runtime_alignment_candidate_result", "failure")
        routeDiagnosticsFields.assertValue("gpu_generate_exception_error_line", "735")
    }

    @Test
    fun `Standard GPU minimal runtime candidate gate emits blocked diagnostics in compact`() {
        val tempDir = Files.createTempDirectory("lami-standard-minimal-candidate-model").toFile()
        val model = tempDir.resolve("gemma-4-E2B-it-edge-gallery.litertlm")
        val nativeDir = createCorePairNativeStackTestDir()
        System.setProperty("debug.lami.standard_gpu_minimal_runtime_candidate", "true")
        try {
            RandomAccessFile(model, "rw").use { file ->
                file.setLength(STANDARD_GPU_PROBE_EDGE_GALLERY_E2B_MODEL_SIZE_BYTES)
            }
            val routeContext = buildLocalRouteDiagnosticContext(
                selectedModelName = model.name,
                selectedModelFile = model.absolutePath,
                selectedModelPath = model.absolutePath,
                preferredBackend = "GPU",
                npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
                shouldEnterNpuS1 = false,
                localRouteEntered = true,
                nativeLibraryDir = nativeDir.absolutePath,
            )
            val routeDiagnostics = buildLocalRouteDiagnosticTrace(
                stage = "generate_exception",
                context = routeContext,
                flags = LocalRouteDiagnosticFlags(
                    failureStage = "gpu_generate_compiled_model_invoke_failed",
                    gpuGenerateProbeMode = GPU_GENERATE_PROBE_MODE_NORMAL,
                    gpuGenerateExceptionSeen = true,
                    gpuGenerateExceptionStatusCode = "13",
                    gpuGenerateExceptionErrorLine = "735",
                    gpuNormalRouteUseCallbackStreaming = true,
                    gpuCallbackStreamingPathSelected = true,
                ),
            )
            val compact = buildLocalInferenceFailureCompactDiagnosticsText(
                buildLocalInferenceFailureCompactInputFromTrace(
                    inputPrompt = "こんにちは",
                    preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                    npuStandardRouteMode = NpuStandardRouteMode.OFF,
                    trace = LocalInferenceTrace(
                        requestedPreferredBackend = "GPU",
                        appliedPreferredBackend = "GPU",
                        preferredBackendApplyResult = "applied",
                        localFailureDiagnosticsText = routeDiagnostics,
                    ),
                    failureStage = "gpu_generate_compiled_model_invoke_failed",
                    routeContext = routeContext,
                ),
            )

            val routeDiagnosticsFields = DiagnosticFields.parse(routeDiagnostics)
            routeDiagnosticsFields.assertValue("standard_gpu_minimal_runtime_candidate_enabled", "true")
            routeDiagnosticsFields.assertValue("standard_gpu_minimal_runtime_candidate_eligible", "false")
            routeDiagnosticsFields.assertValue("standard_gpu_minimal_runtime_candidate_block_reason", "liblitert_sha_mismatch")
            routeDiagnosticsFields.assertValue("standard_gpu_minimal_runtime_candidate_result", "failure")
            routeDiagnosticsFields.assertValue("standard_gpu_minimal_runtime_candidate_success_gate", "false")
            routeDiagnosticsFields.assertValue("standard_gpu_minimal_runtime_candidate_dispatch_present", "false")
            routeDiagnosticsFields.assertValue("standard_gpu_minimal_runtime_candidate_compiler_plugin_present", "false")
            routeDiagnosticsFields.assertValue("standard_gpu_minimal_runtime_candidate_constraint_provider_present", "false")
            routeDiagnosticsFields.assertValue("standard_gpu_minimal_runtime_candidate_runtime_stack", "standardDebug_minimal_runtime_dev_gate")
            routeDiagnosticsFields.assertValue("standard_gpu_minimal_runtime_candidate_interpretation", "blocked:liblitert_sha_mismatch")
            val compactFields = DiagnosticFields.parse(compact)
            compactFields.assertValue("standard_gpu_minimal_runtime_candidate_enabled", "true")
            compactFields.assertValue("standard_gpu_minimal_runtime_candidate_eligible", "false")
            compactFields.assertValue("standard_gpu_minimal_runtime_candidate_result", "failure")
            compactFields.assertValue("standard_gpu_minimal_runtime_candidate_dispatch_present", "false")
            compactFields.assertValue("standard_gpu_minimal_runtime_candidate_compiler_plugin_present", "false")
            compactFields.assertValue("standard_gpu_minimal_runtime_candidate_constraint_provider_present", "false")
        } finally {
            System.clearProperty("debug.lami.standard_gpu_minimal_runtime_candidate")
            model.delete()
            tempDir.delete()
            nativeDir.deleteRecursively()
        }
    }

    @Test
    fun `Standard GPU minimal runtime candidate classifies success with matching core pair`() {
        val tempDir = Files.createTempDirectory("lami-standard-minimal-candidate-model").toFile()
        val model = tempDir.resolve("gemma-4-E2B-it-edge-gallery.litertlm")
        System.setProperty("debug.lami.standard_gpu_minimal_runtime_candidate", "true")
        try {
            RandomAccessFile(model, "rw").use { file ->
                file.setLength(STANDARD_GPU_PROBE_EDGE_GALLERY_E2B_MODEL_SIZE_BYTES)
            }
            val diagnostics = buildStandardGpuMinimalRuntimeCandidateDiagnostics(
                context = buildLocalRouteDiagnosticContext(
                    selectedModelName = model.name,
                    selectedModelFile = model.absolutePath,
                    selectedModelPath = model.absolutePath,
                    preferredBackend = "GPU",
                    npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
                    shouldEnterNpuS1 = false,
                    localRouteEntered = true,
                ),
                flags = LocalRouteDiagnosticFlags(
                    failureStage = "none",
                    gpuGenerateProbeMode = GPU_GENERATE_PROBE_MODE_NORMAL,
                    gpuNormalRouteUseCallbackStreaming = true,
                    gpuCallbackStreamingPathSelected = true,
                    gpuCallbackTextPromotedToUi = true,
                    gpuUiAppendFinished = true,
                    gpuStreamingCompletionReason = "flow_completed_non_empty_response",
                ),
                failureStage = "none",
                loadedRuntimeNativeStack = matchingMinimalLoadedRuntimeStack(),
            )

            assertTrue(diagnostics.emit)
            assertEquals("true", diagnostics.enabled)
            assertEquals("true", diagnostics.eligible)
            assertEquals("none", diagnostics.blockReason)
            assertEquals("success", diagnostics.result)
            assertEquals("true", diagnostics.successGate)
            assertEquals("false", diagnostics.dispatchPresent)
            assertEquals("false", diagnostics.compilerPluginPresent)
            assertEquals("false", diagnostics.constraintProviderPresent)
            assertEquals("minimal_runtime_core_pair_candidate_success", diagnostics.interpretation)
        } finally {
            System.clearProperty("debug.lami.standard_gpu_minimal_runtime_candidate")
            model.delete()
            tempDir.delete()
        }
    }

    @Test
    fun `Standard GPU minimal runtime candidate classifies compiled model invoke failure with matching core pair`() {
        val tempDir = Files.createTempDirectory("lami-standard-minimal-candidate-model").toFile()
        val model = tempDir.resolve("gemma-4-E2B-it-edge-gallery.litertlm")
        System.setProperty("debug.lami.standard_gpu_minimal_runtime_candidate", "true")
        try {
            RandomAccessFile(model, "rw").use { file ->
                file.setLength(STANDARD_GPU_PROBE_EDGE_GALLERY_E2B_MODEL_SIZE_BYTES)
            }
            val diagnostics = buildStandardGpuMinimalRuntimeCandidateDiagnostics(
                context = buildLocalRouteDiagnosticContext(
                    selectedModelName = model.name,
                    selectedModelFile = model.absolutePath,
                    selectedModelPath = model.absolutePath,
                    preferredBackend = "GPU",
                    npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
                    shouldEnterNpuS1 = false,
                    localRouteEntered = true,
                ),
                flags = LocalRouteDiagnosticFlags(
                    failureStage = "gpu_generate_compiled_model_invoke_failed",
                    gpuGenerateProbeMode = GPU_GENERATE_PROBE_MODE_NORMAL,
                    gpuNormalRouteUseCallbackStreaming = true,
                    gpuCallbackStreamingPathSelected = true,
                    gpuGenerateExceptionSeen = true,
                    gpuGenerateExceptionStatusCode = "13",
                    gpuGenerateExceptionErrorLine = "836",
                    liteRtLmErrorStatusCode = "13",
                    liteRtLmErrorPrimaryLine = "836",
                ),
                failureStage = "gpu_generate_compiled_model_invoke_failed",
                loadedRuntimeNativeStack = matchingMinimalLoadedRuntimeStack(),
            )

            assertTrue(diagnostics.emit)
            assertEquals("true", diagnostics.eligible)
            assertEquals("failure", diagnostics.result)
            assertEquals("minimal_runtime_core_pair_candidate_failed_compiled_model_invoke", diagnostics.interpretation)
        } finally {
            System.clearProperty("debug.lami.standard_gpu_minimal_runtime_candidate")
            model.delete()
            tempDir.delete()
        }
    }

    @Test
    fun `standard GPU minimal runtime candidate flavor diagnostics are preserved in compact`() {
        val routeDiagnostics = listOf(
            "LOCAL_ROUTE_DIAG",
            "selected_model_name=gemma-4-E2B-it-edge-gallery.litertlm",
            "selected_model_file=/sdcard/Download/gemma-4-E2B-it-edge-gallery.litertlm",
            "preferred_backend=GPU",
            "failure_stage=none",
            "gpu_callback_streaming_path_selected=true",
            "gpu_callback_text_promoted_to_ui=true",
            "gpu_ui_append_finished=true",
            "gpu_streaming_completion_reason=flow_completed_non_empty_response",
            "standard_gpu_minimal_runtime_candidate_flavor=true",
            "standard_gpu_minimal_runtime_candidate_application_id=io.github.ninbyo02.lami.gpustandardminimal",
            "standard_gpu_minimal_runtime_candidate_enabled=true",
            "standard_gpu_minimal_runtime_candidate_eligible=true",
            "standard_gpu_minimal_runtime_candidate_block_reason=none",
            "standard_gpu_minimal_runtime_candidate_result=success",
            "standard_gpu_minimal_runtime_candidate_success_gate=true",
            "standard_gpu_minimal_runtime_candidate_loaded_liblitert_sha256=$STANDARD_GPU_MINIMAL_RUNTIME_CANDIDATE_LITERT_SHA256",
            "standard_gpu_minimal_runtime_candidate_loaded_liblitertlm_jni_sha256=$STANDARD_GPU_MINIMAL_RUNTIME_CANDIDATE_LITERTLM_JNI_SHA256",
            "standard_gpu_minimal_runtime_candidate_liblitert_sha256=$STANDARD_GPU_MINIMAL_RUNTIME_CANDIDATE_LITERT_SHA256",
            "standard_gpu_minimal_runtime_candidate_liblitertlm_jni_sha256=$STANDARD_GPU_MINIMAL_RUNTIME_CANDIDATE_LITERTLM_JNI_SHA256",
            "standard_gpu_minimal_runtime_candidate_dispatch_present=false",
            "standard_gpu_minimal_runtime_candidate_compiler_plugin_present=false",
            "standard_gpu_minimal_runtime_candidate_constraint_provider_present=false",
            "standard_gpu_minimal_runtime_candidate_runtime_stack=standardGpuMinimalRuntimeCandidateDebug_minimal_runtime_pair",
            "standard_gpu_minimal_runtime_candidate_runtime_stack_source=dev-only-standard-like-GPU-minimal-runtime-candidate",
            "standard_gpu_minimal_runtime_candidate_interpretation=minimal_runtime_core_pair_candidate_success",
            "runtime_stack_loaded_source_flavor=standardGpuMinimalRuntimeCandidate",
            "runtime_stack_alignment_interpretation=standard_gpu_minimal_runtime_candidate_stack_success",
        ).joinToString(" ")
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            buildLocalInferenceFailureCompactInputFromTrace(
                inputPrompt = "こんにちは",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                npuStandardRouteMode = NpuStandardRouteMode.OFF,
                status = "success",
                reason = "local_inference_success",
                trace = LocalInferenceTrace(
                    requestedPreferredBackend = "GPU",
                    appliedPreferredBackend = "GPU",
                    preferredBackendApplyResult = "applied",
                    localFailureDiagnosticsText = routeDiagnostics,
                ),
                failureStage = "none",
            ),
        )

        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("standard_gpu_minimal_runtime_candidate_flavor", "true")
        compactFields.assertValue("standard_gpu_minimal_runtime_candidate_application_id", "io.github.ninbyo02.lami.gpustandardminimal")
        compactFields.assertValue("standard_gpu_minimal_runtime_candidate_result", "success")
        compactFields.assertValue("standard_gpu_minimal_runtime_candidate_success_gate", "true")
        compactFields.assertValue(
            "standard_gpu_minimal_runtime_candidate_loaded_liblitert_sha256",
            "$STANDARD_GPU_MINIMAL_RUNTIME_CANDIDATE_LITERT_SHA256",
        )
        compactFields.assertValue(
            "standard_gpu_minimal_runtime_candidate_loaded_liblitertlm_jni_sha256",
            "$STANDARD_GPU_MINIMAL_RUNTIME_CANDIDATE_LITERTLM_JNI_SHA256",
        )
        compactFields.assertValue("standard_gpu_minimal_runtime_candidate_dispatch_present", "false")
        compactFields.assertValue("standard_gpu_minimal_runtime_candidate_compiler_plugin_present", "false")
        compactFields.assertValue("standard_gpu_minimal_runtime_candidate_constraint_provider_present", "false")
        compactFields.assertValue("runtime_stack_alignment_interpretation", "standard_gpu_minimal_runtime_candidate_stack_success")
    }

    @Test
    fun `GPU callback done without text is classified`() {
        val flags = LocalRouteDiagnosticFlags(
            generateStarted = true,
            firstTokenReceived = false,
            gpuGenerateCallEntered = true,
            gpuGenerateCallReturned = true,
            gpuCallbackInvokedCount = 1,
            gpuCallbackEmptyTextCount = 1,
            gpuCallbackNonEmptyTextCount = 0,
            gpuCallbackDoneTrueSeen = true,
            gpuCallbackExceptionClass = "none",
        )

        assertEquals("callback_done_without_text", resolveGpuGenerateStallInterpretation(flags))
    }

    @Test
    fun `GPU callback exception before first token is copied into compact`() {
        val routeContext = buildLocalRouteDiagnosticContext(
            selectedModelName = "gemma-4-E2B-it",
            selectedModelFile = "/models/gemma-4-E2B-it.litertlm",
            preferredBackend = "GPU",
            npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
            shouldEnterNpuS1 = false,
            localRouteEntered = true,
        )
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "generate_callback_exception",
            context = routeContext,
            flags = LocalRouteDiagnosticFlags(
                engineInitializeFinished = true,
                conversationCreateFinished = true,
                generateStarted = true,
                firstTokenReceived = false,
                failureStage = "generate-callback-exception",
                gpuGenerateCallEntered = true,
                gpuGenerateCallReturned = true,
                gpuCallbackInvokedCount = 0,
                gpuCallbackErrorSeen = true,
                gpuCallbackExceptionClass = "java.lang.IllegalStateException",
                gpuCallbackExceptionMessage = "callback failed",
                gpuCallbackExceptionChain = "java.lang.IllegalStateException:callback failed",
                gpuCallbackExceptionStage = "flow_collect_callback",
            ),
            elapsedMs = 1_500L,
        )
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            buildLocalInferenceFailureCompactInputFromTrace(
                inputPrompt = "こんにちは",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                npuStandardRouteMode = NpuStandardRouteMode.OFF,
                trace = LocalInferenceTrace(
                    requestedPreferredBackend = "GPU",
                    appliedPreferredBackend = "GPU",
                    preferredBackendApplyResult = "failed",
                    localFailureDiagnosticsText = routeDiagnostics,
                ),
                routeContext = routeContext,
            ),
        )

        val routeDiagnosticsFields = DiagnosticFields.parse(routeDiagnostics)
        routeDiagnosticsFields.assertValue("gpu_callback_exception_class", "java.lang.IllegalStateException")
        routeDiagnosticsFields.assertValue("gpu_generate_stall_interpretation", "callback_exception_before_first_token")
        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("gpu_callback_exception_class", "java.lang.IllegalStateException")
        routeDiagnosticsFields.assertAbsent("gpu_callback_exception_message")
        routeDiagnosticsFields.assertAbsent("gpu_callback_exception_chain")
        compactFields.assertValue("gpu_callback_exception_stage", "flow_collect_callback")
        compactFields.assertValue("gpu_generate_stall_interpretation", "callback_exception_before_first_token")
    }

    @Test
    fun `LiteRT LM status code 13 invoke failure is parsed`() {
        val error = classifyLiteRtLmError(
            "Status Code: 13. Message: ERROR: [runtime/executor/llm_litert_compiled_model_executor.cc:836] " +
                "Failed to invoke the compiled model",
        )

        assertEquals("compiled_model_invoke_failed", error.kind)
        assertEquals("13", error.statusCode)
        assertEquals("runtime/executor/llm_litert_compiled_model_executor.cc", error.primaryFile)
        assertEquals("836", error.primaryLine)
        assertEquals("failed_to_invoke_compiled_model", error.summary)
        assertEquals("try_gpu_runtime_stack_alignment", error.recoverabilityHint)
        assertEquals("compiled_model_invoke", classifyLiteRtCompiledModelExecutorFailureCategory(error))
    }

    @Test
    fun `LiteRT LM status code 3 max token budget is parsed`() {
        val error = classifyLiteRtLmError(
            "Status_Code:_3._Message:_Input_token_ids_are_too_long._10_>=_1",
        )

        assertEquals("max_tokens_too_small", error.kind)
        assertEquals("3", error.statusCode)
        assertEquals("input_token_ids_too_long", error.summary)
        assertEquals("max_tokens_too_small", error.recoverabilityHint)
        assertEquals("compiled_model_invoke_input_budget", classifyLiteRtCompiledModelExecutorFailureCategory(error))
    }

    @Test
    fun `LiteRT LM create engine file lines are parsed`() {
        val error = classifyLiteRtLmError(
            "Failed_to_create_engine:_INTERNAL:_ERROR:_[runtime/executor/llm_litert_compiled_model_executor.cc:1546] " +
                "ERROR:[external/litert/litert/cc/litert_compiled_model.h:1140]",
        )

        assertEquals("compiled_model_creation_failed", error.kind)
        assertEquals("runtime/executor/llm_litert_compiled_model_executor.cc", error.primaryFile)
        assertEquals("1546", error.primaryLine)
        assertEquals("external/litert/litert/cc/litert_compiled_model.h", error.secondaryFile)
        assertEquals("1140", error.secondaryLine)
        assertEquals("failed_to_create_engine", error.summary)
        assertEquals("compiled_model_load", classifyLiteRtCompiledModelExecutorFailureCategory(error))
    }

    @Test
    fun `GPU generate compiled model invoke failure bypasses watchdog in compact`() {
        val routeContext = buildLocalRouteDiagnosticContext(
            selectedModelName = "gemma-4-E2B-it",
            selectedModelFile = "/models/gemma-4-E2B-it.litertlm",
            preferredBackend = "GPU",
            npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
            shouldEnterNpuS1 = false,
            localRouteEntered = true,
        )
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "generate_exception",
            context = routeContext,
            flags = LocalRouteDiagnosticFlags(
                engineInitializeFinished = true,
                conversationCreateFinished = true,
                generateStarted = true,
                firstTokenReceived = false,
                failureStage = "gpu_generate_compiled_model_invoke_failed",
                gpuConfigDiagnostics = buildGpuRouteConfigDiagnostics(
                    modelPath = "/models/gemma-4-E2B-it.litertlm",
                    cacheDirPath = "/cache",
                    preferredBackend = "GPU",
                    experimentMode = GPU_EXPERIMENT_MODE_NO_SAMPLING_ACCELERATION,
                ),
                gpuGenerateProbeMode = GPU_GENERATE_PROBE_MODE_NO_SAMPLER,
                gpuGeneratePrompt = "こんにちは",
                gpuGeneratePromptLengthChars = 5,
                gpuGenerateInputTokenEstimate = "unavailable",
                gpuGenerateCallEntered = true,
                gpuGenerateCallReturned = true,
                gpuCallbackInvokedCount = 0,
                gpuCallbackErrorSeen = true,
                gpuCallbackExceptionClass = "com.google.ai.edge.litertlm.LiteRtLmJniException",
                gpuCallbackExceptionMessage =
                    "Status_Code:_13._Message:_ERROR:_[runtime/executor/llm_litert_compiled_model_executor.cc:735]_Failed_to_invoke_the_compiled_model",
                gpuCallbackExceptionStage = "flow_response",
                gpuGenerateExceptionSeen = true,
                gpuGenerateExceptionClass = "com.google.ai.edge.litertlm.LiteRtLmJniException",
                gpuGenerateExceptionMessageRaw =
                    "com.google.ai.edge.litertlm.LiteRtLmJniException:Status Code: 13. Message: ERROR: " +
                        "[runtime/executor/llm_litert_compiled_model_executor.cc:735] Failed to invoke the compiled model",
                gpuGenerateExceptionMessageSanitized =
                    "com.google.ai.edge.litertlm.LiteRtLmJniException:Status_Code:_13._Message:_ERROR:_[runtime/executor/llm_litert_compiled_model_executor.cc:735]_Failed_to_invoke_the_compiled_model",
                gpuGenerateExceptionStatusCode = "13",
                gpuGenerateExceptionErrorFile = "runtime/executor/llm_litert_compiled_model_executor.cc",
                gpuGenerateExceptionErrorLine = "735",
                gpuGenerateExceptionSummary = "failed_to_invoke_compiled_model",
                gpuGenerateFailedBeforeFirstToken = true,
                gpuWatchdogBypassedDueToGenerateException = true,
                liteRtLmErrorKind = "compiled_model_invoke_failed",
                liteRtLmErrorStatusCode = "13",
                liteRtLmErrorPrimaryFile = "runtime/executor/llm_litert_compiled_model_executor.cc",
                liteRtLmErrorPrimaryLine = "735",
                liteRtLmErrorRecoverabilityHint = "try_gpu_runtime_stack_alignment",
            ),
            elapsedMs = 3_000L,
        )
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            buildLocalInferenceFailureCompactInputFromTrace(
                inputPrompt = "こんにちは",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                npuStandardRouteMode = NpuStandardRouteMode.OFF,
                trace = LocalInferenceTrace(
                    requestedPreferredBackend = "GPU",
                    appliedPreferredBackend = "GPU",
                    preferredBackendApplyResult = "failed",
                    localFailureDiagnosticsText = routeDiagnostics,
                ),
                routeContext = routeContext,
            ),
        )

        val routeDiagnosticsFields = DiagnosticFields.parse(routeDiagnostics)
        routeDiagnosticsFields.assertValue("failure_stage", "gpu_generate_compiled_model_invoke_failed")
        routeDiagnosticsFields.assertValue("gpu_generate_exception_status_code", "13")
        routeDiagnosticsFields.assertValue("gpu_generate_exception_error_line", "735")
        routeDiagnosticsFields.assertValue("gpu_generate_exception_summary", "failed_to_invoke_compiled_model")
        routeDiagnosticsFields.assertValue("gpu_watchdog_bypassed_due_to_generate_exception", "true")
        routeDiagnosticsFields.assertValue("litert_lm_error_kind", "compiled_model_invoke_failed")
        routeDiagnosticsFields.assertValue("litert_lm_error_recoverability_hint", "try_gpu_runtime_stack_alignment")
        routeDiagnosticsFields.assertValue("litert_compiled_model_executor_failure_category", "compiled_model_invoke")
        routeDiagnosticsFields.assertValue("gpu_sampler_config_enabled", "false")
        routeDiagnosticsFields.assertValue("gpu_sampler_acceleration_policy", "conversation_config_without_sampler")
        routeDiagnosticsFields.assertValue("gpu_failure_interpretation", "compiled_model_invoke_failed_during_generate")
        assertStandardLiteRtLmApiFields(routeDiagnosticsFields)
        routeDiagnosticsFields.assertValue("gpu_compiled_model_creation_failed", "false")
        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("failure_stage", "gpu_generate_compiled_model_invoke_failed")
        compactFields.assertValue("gpu_generate_exception_seen", "true")
        compactFields.assertValue("gpu_generate_exception_status_code", "13")
        compactFields.assertValue("gpu_generate_exception_error_file", "runtime/executor/llm_litert_compiled_model_executor.cc")
        compactFields.assertValue("gpu_generate_exception_error_line", "735")
        compactFields.assertValue("gpu_generate_exception_summary", "failed_to_invoke_compiled_model")
        compactFields.assertValue("gpu_generate_failed_before_first_token", "true")
        compactFields.assertValue("gpu_watchdog_bypassed_due_to_generate_exception", "true")
        compactFields.assertValue("litert_lm_error_kind", "compiled_model_invoke_failed")
        compactFields.assertValue("litert_lm_error_status_code", "13")
        compactFields.assertValue("litert_lm_error_recoverability_hint", "try_gpu_runtime_stack_alignment")
        compactFields.assertValue("litert_compiled_model_executor_failure_category", "compiled_model_invoke")
        assertStandardLiteRtLmApiFields(compactFields)
        assertFalse(routeDiagnostics.contains("こんにちは"))
        compactFields.assertValue("gpu_generate_prompt_length_chars", "5")
        compactFields.assertValue("gpu_generate_input_token_estimate", "unavailable")
    }

    @Test
    fun `GPU generate probe mode resolves only for GPU debug route`() {
        val reader = { key: String ->
            when (key) {
                "debug.lami.gpu_generate_probe_mode" -> GPU_GENERATE_PROBE_MODE_CALLBACK_TO_UI
                else -> null
            }
        }

        assertEquals(
            GPU_GENERATE_PROBE_MODE_CALLBACK_TO_UI,
            resolveGpuGenerateProbeModeForDebug(
                preferredBackend = PreferredBackendDryRunSetting.GPU,
                propertyReader = reader,
            ),
        )
        assertEquals(
            GPU_GENERATE_PROBE_MODE_NORMAL,
            resolveGpuGenerateProbeModeForDebug(
                preferredBackend = PreferredBackendDryRunSetting.CPU,
                propertyReader = reader,
            ),
        )
        assertEquals(
            GPU_GENERATE_PROBE_MODE_NORMAL_CALLBACK_STREAMING,
            resolveGpuGenerateProbeModeForDebug(
                preferredBackend = PreferredBackendDryRunSetting.GPU,
                propertyReader = { key ->
                    when (key) {
                        "debug.lami.gpu_generate_probe_mode" -> GPU_GENERATE_PROBE_MODE_NORMAL_CALLBACK_STREAMING
                        else -> null
                    }
                },
            ),
        )
        assertTrue(usesGpuCallbackStreamingPathForDebug(GPU_GENERATE_PROBE_MODE_CALLBACK_TO_UI))
        assertTrue(usesGpuCallbackStreamingPathForDebug(GPU_GENERATE_PROBE_MODE_NORMAL_CALLBACK_STREAMING))
        assertFalse(usesGpuCallbackStreamingPathForDebug(GPU_GENERATE_PROBE_MODE_RAW_CALLBACK_ONLY))
        assertTrue(
            isGpuNormalRouteUseCallbackStreamingRequestedForDebug(
                preferredBackend = PreferredBackendDryRunSetting.GPU,
                propertyReader = { key ->
                    when (key) {
                        "debug.lami.gpu_normal_route_use_callback_streaming" -> "true"
                        else -> null
                    }
                },
            ),
        )
        assertFalse(
            isGpuNormalRouteUseCallbackStreamingRequestedForDebug(
                preferredBackend = PreferredBackendDryRunSetting.CPU,
                propertyReader = { "true" },
            ),
        )
        assertTrue(
            isCpuRouteProbeEnabledForDebug(
                preferredBackend = PreferredBackendDryRunSetting.CPU,
                propertyReader = { key ->
                    when (key) {
                        "debug.lami.cpu_route_probe" -> "true"
                        else -> null
                    }
                },
            ),
        )
        assertFalse(
            isCpuRouteProbeEnabledForDebug(
                preferredBackend = PreferredBackendDryRunSetting.GPU,
                propertyReader = { "true" },
            ),
        )
        assertTrue(
            isGpuCallbackStreamingPathSelectedForDebug(
                probeMode = GPU_GENERATE_PROBE_MODE_NORMAL,
                normalRouteUseCallbackStreaming = true,
            ),
        )
        assertEquals(
            "dev_gate_normal_route",
            resolveGpuCallbackStreamingPathReasonForDebug(
                probeMode = GPU_GENERATE_PROBE_MODE_NORMAL,
                normalRouteUseCallbackStreaming = true,
            ),
        )
    }

    @Test
    fun `GPU timeout compact includes held engine lifecycle destroy diagnostics`() {
        val lifecycleHistory =
            "holder_acquired@elapsed_ms=1:reason=acquire:heldHash=123|" +
                "holder_timeout_cleanup@elapsed_ms=2:reason=gpu_watchdog_timeout_holder_clear:heldHash=123|" +
                "holder_closed@elapsed_ms=3:reason=gpu_watchdog_timeout_holder_clear:heldHash=123"
        val snapshotBeforeDestroy =
            "holder_hash=7;engine_hash=123;backend=GPU;model_path=/models/gemma-4-E2B-it.litertlm;" +
                "initialize_state=see_gpu_engine_initialize_finished;conversation_state=see_gpu_conversation_create_finished;" +
                "generate_state=see_gpu_generate_started"
        val routeContext = buildLocalRouteDiagnosticContext(
            selectedModelName = "gemma-4-E2B-it",
            selectedModelFile = "/models/gemma-4-E2B-it.litertlm",
            preferredBackend = "GPU",
            npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
            shouldEnterNpuS1 = false,
            localRouteEntered = true,
        )
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "gpu_watchdog_holder_cleanup_finished",
            context = routeContext,
            flags = LocalRouteDiagnosticFlags(
                heldEngineExists = false,
                heldEngineReused = false,
                engineInitializeFinished = true,
                conversationCreateFinished = true,
                generateStarted = true,
                firstTokenReceived = false,
                failureStage = "gpu_watchdog_timeout",
                fallbackUsed = false,
                staleCallbackIgnored = true,
                holderCreated = true,
                holderAcquired = true,
                holderReused = false,
                holderInvalidated = true,
                holderClosed = true,
                holderTimeoutCleanup = true,
                holderFailureCleanup = false,
                holderProcessRestart = true,
                heldEngineLifecycleHistory = lifecycleHistory,
                heldEngineDestroyReason = "gpu_watchdog_timeout_holder_clear",
                heldEngineLastOwner = "ChatScreen.gpuExperimentalWatchdog",
                heldEngineLastFailureStage = "gpu_watchdog_timeout",
                heldEngineSnapshotBeforeDestroy = snapshotBeforeDestroy,
            ),
            elapsedMs = 60_002L,
        )
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            buildLocalInferenceFailureCompactInputFromTrace(
                inputPrompt = "こんにちは",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                npuStandardRouteMode = NpuStandardRouteMode.OFF,
                trace = LocalInferenceTrace(
                    requestedPreferredBackend = "GPU",
                    appliedPreferredBackend = "GPU",
                    preferredBackendApplyResult = "timeout",
                    localFailureDiagnosticsText = routeDiagnostics,
                ),
                reason = "gpu_watchdog_timeout",
                routeContext = routeContext,
                timeout = true,
            ),
        )

        val routeDiagnosticsFields = DiagnosticFields.parse(routeDiagnostics)
        routeDiagnosticsFields.assertValue("holder_timeout_cleanup", "true")
        routeDiagnosticsFields.assertValue("held_engine_destroy_reason", "gpu_watchdog_timeout_holder_clear")
        routeDiagnosticsFields.assertValue("held_engine_last_owner", "ChatScreen.gpuExperimentalWatchdog")
        routeDiagnosticsFields.assertValue("held_engine_last_failure_stage", "gpu_watchdog_timeout")
        routeDiagnosticsFields.assertValue("held_engine_snapshot_before_destroy", snapshotBeforeDestroy)
        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("holder_invalidated", "true")
        compactFields.assertValue("holder_closed", "true")
        compactFields.assertValue("holder_timeout_cleanup", "true")
        compactFields.assertValue("held_engine_destroy_reason", "gpu_watchdog_timeout_holder_clear")
        compactFields.assertValue("held_engine_lifecycle_history", lifecycleHistory)
        compactFields.assertValue("held_engine_snapshot_before_destroy", snapshotBeforeDestroy)
        compactFields.assertValue("gpu_alignment_holder_cleared", "true")
        compactFields.assertValue("gpu_alignment_holder_clear_reason", "gpu_watchdog_timeout_holder_clear")
        compactFields.assertValue("gpu_alignment_holder_reuse_block_reason", "timeout_cleanup")
    }

    @Test
    fun `runtime alignment success compact includes holder first turn diagnostics`() {
        val routeContext = buildLocalRouteDiagnosticContext(
            selectedModelName = "gemma-4-E2B-it-edge-gallery",
            selectedModelFile = "/models/gemma-4-E2B-it-edge-gallery.litertlm",
            preferredBackend = "GPU",
            npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
            shouldEnterNpuS1 = false,
            localRouteEntered = true,
        )
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "generate_streaming_completed",
            context = routeContext,
            flags = LocalRouteDiagnosticFlags(
                heldEngineExists = true,
                heldEngineReused = false,
                engineCreateStarted = true,
                engineCreateFinished = true,
                conversationCreateStarted = true,
                conversationCreateFinished = true,
                generateStarted = true,
                firstTokenReceived = true,
                failureStage = "none",
                fallbackUsed = false,
                gpuCallbackTextPromotedToUi = true,
                gpuUiAppendFinished = true,
                gpuStreamingCompletionReason = "flow_completed_non_empty_response",
                gpuCallbackStreamingPathSelected = true,
                gpuCallbackStreamingReusedHeldEngine = false,
                gpuAlignmentHolderPresentBeforeAcquire = false,
                gpuAlignmentHolderAcquireResult = "created",
                gpuAlignmentHolderReused = false,
                gpuAlignmentHolderCreated = true,
                gpuAlignmentHolderCleared = false,
                gpuAlignmentPreviousTurnSuccess = "unavailable",
            ),
            elapsedMs = 1_234L,
        )
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            buildLocalInferenceFailureCompactInputFromTrace(
                inputPrompt = "こんにちは",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                npuStandardRouteMode = NpuStandardRouteMode.OFF,
                trace = LocalInferenceTrace(
                    requestedPreferredBackend = "GPU",
                    appliedPreferredBackend = "GPU",
                    preferredBackendApplyResult = "success",
                    localFailureDiagnosticsText = routeDiagnostics,
                ),
                status = "success",
                reason = "gpu_callback_streaming_success",
                failureStage = "none",
                routeContext = routeContext,
            ),
        )

        val routeDiagnosticsFields = DiagnosticFields.parse(routeDiagnostics)
        routeDiagnosticsFields.assertValue("gpu_alignment_holder_present_before_acquire", "false")
        routeDiagnosticsFields.assertValue("gpu_alignment_holder_acquire_result", "created")
        routeDiagnosticsFields.assertValue("gpu_alignment_holder_reused", "false")
        routeDiagnosticsFields.assertValue("gpu_alignment_holder_created", "true")
        routeDiagnosticsFields.assertValue("gpu_alignment_holder_reuse_block_reason", "first_turn_no_previous_holder")
        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("gpu_alignment_holder_present_before_acquire", "false")
        compactFields.assertValue("gpu_alignment_holder_acquire_result", "created")
        compactFields.assertValue("gpu_alignment_holder_reuse_block_reason", "first_turn_no_previous_holder")
        compactFields.assertValue("gpu_callback_streaming_reused_held_engine", "false")
    }

    @Test
    fun `runtime alignment holder reuse is classified as reuse ok`() {
        val routeContext = buildLocalRouteDiagnosticContext(
            selectedModelName = "gemma-4-E2B-it-edge-gallery",
            selectedModelFile = "/models/gemma-4-E2B-it-edge-gallery.litertlm",
            preferredBackend = "GPU",
            npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
            shouldEnterNpuS1 = false,
            localRouteEntered = true,
        )
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "generate_streaming_completed",
            context = routeContext,
            flags = LocalRouteDiagnosticFlags(
                heldEngineExists = true,
                heldEngineReused = true,
                engineCreateStarted = false,
                engineCreateFinished = true,
                conversationCreateStarted = true,
                conversationCreateFinished = true,
                generateStarted = true,
                firstTokenReceived = true,
                failureStage = "none",
                fallbackUsed = false,
                gpuCallbackTextPromotedToUi = true,
                gpuUiAppendFinished = true,
                gpuStreamingCompletionReason = "flow_completed_non_empty_response",
                gpuCallbackStreamingPathSelected = true,
                gpuCallbackStreamingReusedHeldEngine = true,
                gpuAlignmentHolderPresentBeforeAcquire = true,
                gpuAlignmentHolderAcquireResult = "reused",
                gpuAlignmentHolderReused = true,
                gpuAlignmentHolderCreated = false,
                gpuAlignmentPreviousTurnSuccess = "true",
            ),
            elapsedMs = 980L,
        )

        val routeDiagnosticsFields = DiagnosticFields.parse(routeDiagnostics)
        routeDiagnosticsFields.assertValue("gpu_alignment_holder_reused", "true")
        routeDiagnosticsFields.assertValue("gpu_alignment_holder_acquire_result", "reused")
        routeDiagnosticsFields.assertValue("gpu_alignment_holder_reuse_block_reason", "reuse_ok")
        routeDiagnosticsFields.assertValue("gpu_callback_streaming_reused_held_engine", "true")
    }

    @Test
    fun `runtime alignment holder cleanup distinguishes success cleanup`() {
        val routeContext = buildLocalRouteDiagnosticContext(
            selectedModelName = "gemma-4-E2B-it-edge-gallery",
            selectedModelFile = "/models/gemma-4-E2B-it-edge-gallery.litertlm",
            preferredBackend = "GPU",
            npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
            shouldEnterNpuS1 = false,
            localRouteEntered = true,
        )
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "generate_streaming_completed",
            context = routeContext,
            flags = LocalRouteDiagnosticFlags(
                heldEngineExists = false,
                heldEngineReused = false,
                engineCreateFinished = true,
                conversationCreateFinished = true,
                generateStarted = true,
                firstTokenReceived = true,
                failureStage = "none",
                fallbackUsed = false,
                holderInvalidated = true,
                holderClosed = true,
                holderFailureCleanup = false,
                heldEngineDestroyReason = "success_cleanup",
                gpuAlignmentHolderPresentBeforeAcquire = true,
                gpuAlignmentHolderAcquireResult = "reused",
                gpuAlignmentHolderReused = false,
                gpuAlignmentHolderCleared = true,
                gpuAlignmentHolderClearReason = "success_cleanup",
            ),
            elapsedMs = 1_001L,
        )

        val routeDiagnosticsFields = DiagnosticFields.parse(routeDiagnostics)
        routeDiagnosticsFields.assertValue("gpu_alignment_holder_cleared", "true")
        routeDiagnosticsFields.assertValue("gpu_alignment_holder_clear_reason", "success_cleanup")
        routeDiagnosticsFields.assertValue("gpu_alignment_holder_reuse_block_reason", "holder_cleared_after_success")
    }

    @Test
    fun `GPU prefill probe timeout diagnostics are included in route and compact text`() {
        val routeContext = buildLocalRouteDiagnosticContext(
            selectedModelName = "gemma-4-E2B-it",
            selectedModelFile = "/models/gemma-4-E2B-it.litertlm",
            preferredBackend = "GPU",
            npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
            shouldEnterNpuS1 = false,
            localRouteEntered = true,
        )
        val probeState = GpuPrefillProbeState(
            request = GpuPrefillProbeRequest(
                modelPath = "/models/gemma-4-E2B-it.litertlm",
                cacheDirPath = "/cache",
                prompt = "hi",
                maxTokens = 1,
                samplerEnabled = false,
                cacheDirMode = "null",
            ),
            startedAtMs = 0L,
            elapsedOverrideMs = 15_000L,
        )
        probeState.runStarted.set(true)
        probeState.runTimedOut.set(true)
        probeState.engineConfigStarted.set(true)
        probeState.engineConfigFinished.set(true)
        probeState.engineInitializeStarted.set(true)
        probeState.engineInitializeFinished.set(true)
        probeState.conversationCreateStarted.set(true)
        probeState.conversationCreateFinished.set(true)
        probeState.generateStarted.set(true)
        probeState.generateStartedAtMs.set(100L)
        probeState.firstTokenReceived.set(false)
        probeState.staleCallbackIgnored.set(true)
        probeState.cleanupStarted.set(true)
        probeState.cleanupResult.set("cancel_requested_native_generate_may_still_be_processing")
        probeState.exceptionExpansion.set(LocalFailureExceptionExpansion())
        val probeText = buildGpuPrefillProbeDiagnosticsText(probeState)
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "gpu_prefill_probe_completed",
            context = routeContext,
            flags = LocalRouteDiagnosticFlags(
                failureStage = "timeout",
                fallbackUsed = false,
                gpuPrefillProbeDiagnostics = extractGpuPrefillProbeDiagnostics(probeText),
            ),
            elapsedMs = 15_000L,
        )
        val combined = "$routeDiagnostics\n$probeText"
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            buildLocalInferenceFailureCompactInputFromTrace(
                inputPrompt = "こんにちは",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                npuStandardRouteMode = NpuStandardRouteMode.OFF,
                trace = LocalInferenceTrace(
                    requestedPreferredBackend = "GPU",
                    appliedPreferredBackend = "GPU",
                    preferredBackendApplyResult = "gpu-prefill-probe-skipped-normal-generate",
                    localFailureDiagnosticsText = combined,
                ),
                reason = "local_inference_failure",
                routeContext = routeContext,
                timeout = true,
            ),
        )

        assertTrue(routeDiagnostics.startsWith("LOCAL_ROUTE_DIAG "))
        val routeDiagnosticsFields = DiagnosticFields.parse(routeDiagnostics)
        routeDiagnosticsFields.assertValue("probe_enabled", "true")
        routeDiagnosticsFields.assertValue("probe_run_timed_out", "true")
        routeDiagnosticsFields.assertValue("probe_timeout_stage", "generate_before_first_token")
        routeDiagnosticsFields.assertValue("probe_skipped_normal_generate", "true")
        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("probe_requested", "true")
        compactFields.assertValue("probe_enabled", "true")
        compactFields.assertValue("probe_run_started", "true")
        compactFields.assertValue("probe_run_timed_out", "true")
        compactFields.assertValue("probe_skipped_normal_generate", "true")
        compactFields.assertValue("probe_prompt_variant", "single_ascii")
        compactFields.assertValue("probe_prompt_length_chars", "2")
        compactFields.assertValue("probe_max_tokens", "1")
        compactFields.assertValue("probe_sampler_enabled", "false")
        compactFields.assertValue("probe_cache_dir_mode", "null")
        compactFields.assertValue("probe_engine_config_started", "true")
        compactFields.assertValue("probe_engine_initialize_finished", "true")
        compactFields.assertValue("probe_conversation_create_finished", "true")
        compactFields.assertValue("probe_generate_started", "true")
        compactFields.assertValue("probe_first_token_received", "false")
        compactFields.assertValue("probe_timeout_stage", "generate_before_first_token")
        compactFields.assertValue("probe_failure_stage", "gpu_prefill_probe_timeout_generate_before_first_token")
        compactFields.assertValue("probe_exception_cause_class", "unavailable")
        compactFields.assertValue("probe_exception_cause_message_raw", "unavailable")
        compactFields.assertValue("probe_exception_cause_message_sanitized", "unavailable")
        compactFields.assertValue("probe_exception_root_cause_class", "unavailable")
        compactFields.assertValue("probe_exception_chain", "unavailable")
        compactFields.assertValue("probe_reflection_target_exception_class", "unavailable")
        compactFields.assertValue("probe_generate_before_first_token_elapsed_ms", "14900")
        compactFields.assertValue("probe_cleanup_started", "true")
        compactFields.assertValue("probe_cleanup_result", "cancel_requested_native_generate_may_still_be_processing")
        compactFields.assertValue("probe_invalidated_held_engine", "true")
        compactFields.assertValue("probe_normal_generate_blocked_reason", "probe_opt_in_runs_without_normal_generate")
        compactFields.assertValue("previous_invocation_still_processing_detected", "false")
        compactFields.assertValue("lite_rt_lm_previous_invocation_still_processing", "false")
    }

    @Test
    fun `compiled model initialize failure keys are included in route and compact text`() {
        val routeContext = buildLocalRouteDiagnosticContext(
            selectedModelName = "gemma-4-E2B-it",
            selectedModelFile = "/models/gemma-4-E2B-it.litertlm",
            preferredBackend = "GPU",
            npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
            shouldEnterNpuS1 = false,
            localRouteEntered = true,
        )
        val probeDiagnostics = mapOf(
            "probe_exception_cause_message_raw" to
                "Failed_to_create_engine:_INTERNAL:_ERROR:_[runtime/executor/llm_litert_compiled_model_executor.cc:1546] " +
                    "ERROR:[external/litert/litert/cc/litert_compiled_model.h:1140]",
            "probe_failure_stage" to "gpu_prefill_probe_engine_initialize_invocation_target_exception",
            "probe_timeout_stage" to "engine_initialize",
        )
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "gpu_prefill_probe_completed",
            context = routeContext,
            flags = LocalRouteDiagnosticFlags(
                failureStage = "gpu_prefill_probe_engine_initialize_invocation_target_exception",
                engineInitializeStarted = true,
                engineInitializeFinished = false,
                conversationCreateStarted = false,
                conversationCreateFinished = false,
                gpuPrefillProbeDiagnostics = probeDiagnostics,
            ),
            elapsedMs = 3_008L,
        )
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            buildLocalInferenceFailureCompactInputFromTrace(
                inputPrompt = "hi",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                npuStandardRouteMode = NpuStandardRouteMode.OFF,
                trace = LocalInferenceTrace(
                    requestedPreferredBackend = "GPU",
                    appliedPreferredBackend = "GPU",
                    preferredBackendApplyResult = "gpu-prefill-probe-skipped-normal-generate",
                    localFailureDiagnosticsText = routeDiagnostics,
                ),
                routeContext = routeContext,
            ),
        )

        val routeDiagnosticsFields = DiagnosticFields.parse(routeDiagnostics)
        routeDiagnosticsFields.assertValue("gpu_litert_executor_error_file", "runtime/executor/llm_litert_compiled_model_executor.cc")
        routeDiagnosticsFields.assertValue("gpu_litert_executor_error_line", "1546")
        routeDiagnosticsFields.assertValue("gpu_litert_compiled_model_error_file", "external/litert/litert/cc/litert_compiled_model.h")
        routeDiagnosticsFields.assertValue("gpu_litert_compiled_model_error_line", "1140")
        routeDiagnosticsFields.assertValue("gpu_engine_initialize_internal_error_detected", "true")
        routeDiagnosticsFields.assertValue("gpu_compiled_model_creation_failed", "true")
        routeDiagnosticsFields.assertValue("gpu_failure_interpretation", "compiled_model_creation_failed_before_conversation")
        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("gpu_litert_executor_error_line", "1546")
        compactFields.assertValue("gpu_litert_compiled_model_error_line", "1140")
        compactFields.assertValue("gpu_failure_interpretation", "compiled_model_creation_failed_before_conversation")
    }

    @Test
    fun `held engine probe blocked route reports divergence point`() {
        val routeContext = buildLocalRouteDiagnosticContext(
            selectedModelName = "gemma-4-E2B-it",
            selectedModelFile = "/models/gemma-4-E2B-it.litertlm",
            preferredBackend = "GPU",
            npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
            shouldEnterNpuS1 = false,
            localRouteEntered = true,
        )
        val probeText = buildGpuPrefillProbeStartBlockedDiagnosticsText(
            reason = "no_held_engine",
            useHeldEngineRequested = true,
            heldEnginePresentBefore = false,
            heldEngineAcquireResult = "blocked_no_held_engine",
        )
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "gpu_held_engine_prefill_probe_completed",
            context = routeContext,
            flags = LocalRouteDiagnosticFlags(
                failureStage = "gpu_prefill_probe_start_blocked",
                gpuPrefillProbeDiagnostics = extractGpuPrefillProbeDiagnostics(probeText),
            ),
            elapsedMs = 10L,
        )

        val routeDiagnosticsFields = DiagnosticFields.parse(routeDiagnostics)
        routeDiagnosticsFields.assertValue("probe_start_blocked_reason", "no_held_engine")
        routeDiagnosticsFields.assertValue("gpu_route_divergence_point", "held_engine_probe_blocked_no_held_engine")
    }

    @Test
    fun `InvocationTargetException target and root cause are expanded`() {
        val root = IllegalArgumentException("backend enum mismatch")
        val target = IllegalStateException("engine create failed", root)
        val wrapper = InvocationTargetException(target)
        val text = buildFailureText(
            setting = PreferredBackendDryRunSetting.CPU,
            throwable = wrapper,
            exceptionClass = wrapper.javaClass.name,
            exceptionMessage = wrapper.message ?: "none",
        )

        val textFields = DiagnosticFields.parse(text)
        textFields.assertValue("failure_exception_class", "java.lang.reflect.InvocationTargetException")
        textFields.assertValue("failure_exception_message", "none")
        textFields.assertValue("failure_cause_class", "java.lang.IllegalStateException")
        textFields.assertValue("failure_cause_message", "engine create failed")
        textFields.assertValue("failure_root_cause_class", "java.lang.IllegalArgumentException")
        textFields.assertValue("failure_root_cause_message", "backend enum mismatch")
        textFields.assertValue("reflection_target_exception_class", "java.lang.IllegalStateException")
        textFields.assertValue("reflection_target_exception_message", "engine create failed")
        textFields.assertValue("reflection_target_exception_root_cause_class", "java.lang.IllegalArgumentException")
        textFields.assertValue("reflection_target_exception_root_cause_message", "backend enum mismatch")
        textFields.assertValue(
            "exception_chain",
            "java.lang.reflect.InvocationTargetException:none -> java.lang.IllegalStateException:engine create failed -> java.lang.IllegalArgumentException:backend enum mismatch",
        )
    }

    @Test
    fun `null exception messages are rendered as none in chain`() {
        val root = IllegalStateException()
        val wrapper = InvocationTargetException(root)
        val text = buildFailureText(
            setting = PreferredBackendDryRunSetting.GPU,
            throwable = wrapper,
            exceptionClass = wrapper.javaClass.name,
            exceptionMessage = wrapper.message ?: "none",
        )

        val textFields = DiagnosticFields.parse(text)
        textFields.assertValue("failure_exception_message", "none")
        textFields.assertValue("failure_cause_message", "none")
        textFields.assertValue("failure_root_cause_message", "none")
        textFields.assertValue("reflection_target_exception_message", "none")
        textFields.assertValue("exception_chain", "java.lang.reflect.InvocationTargetException:none -> java.lang.IllegalStateException:none")
    }

    @Test
    fun `probe disabled compact does not include probe diagnostics`() {
        val text = buildFailureText(
            setting = PreferredBackendDryRunSetting.GPU,
            throwable = IllegalStateException("create failed"),
            exceptionClass = IllegalStateException::class.java.name,
            exceptionMessage = "create failed",
        )

        val textFields = DiagnosticFields.parse(text)
        textFields.assertAbsent("probe_enabled")
        textFields.assertAbsent("probe_run_started")
        textFields.assertValue("lite_rt_lm_previous_invocation_still_processing", "false")
    }

    @Test
    fun `GPU LiteRtLmJniException compact includes qairt244 native marker bridge diagnostics`() {
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            LocalInferenceFailureCompactInput(
                inputPrompt = "こんにちは",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                status = "failure",
                reason = "local_inference_failure",
                failureStage = "gpu_generate_compiled_model_invoke_failed",
                failureExceptionClass = "com.google.ai.edge.litertlm.LiteRtLmJniException",
                failureExceptionMessage =
                    "Status Code: 13. Message: ERROR: [runtime/executor/llm_litert_compiled_model_executor.cc:836] Failed to invoke the compiled model",
                gpuGenerateExceptionSeen = "true",
                gpuGenerateExceptionClass = "com.google.ai.edge.litertlm.LiteRtLmJniException",
                gpuGenerateExceptionStatusCode = "13",
                gpuGenerateExceptionErrorFile = "runtime/executor/llm_litert_compiled_model_executor.cc",
                gpuGenerateExceptionErrorLine = "836",
                gpuGenerateExceptionSummary = "failed_to_invoke_compiled_model",
                gpuGenerateFailedBeforeFirstToken = "true",
                liteRtLmErrorStatusCode = "13",
                liteRtLmErrorPrimaryFile = "runtime/executor/llm_litert_compiled_model_executor.cc",
                liteRtLmErrorPrimaryLine = "836",
            ),
        )

        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("failure_exception_class", "com.google.ai.edge.litertlm.LiteRtLmJniException")
        compactFields.assertValue("gpu_generate_exception_error_line", "836")
        compactFields.assertValue("gpu_generate_failed_before_first_token", "true")
        assertQairt244GpuNativeMarkerBridgeFieldsPresent(compact)
        assertTrue(
            compact.indexOf("qairt244_gpu_prefill_preinvoke_kotlin_bridge_call_result=") <
                compact.indexOf("failure_exception_class=com.google.ai.edge.litertlm.LiteRtLmJniException"),
        )
    }

    @Test
    fun `GPU failure stage compact includes qairt244 marker bridge diagnostics without explicit GPU setting`() {
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            LocalInferenceFailureCompactInput(
                inputPrompt = "こんにちは",
                preferredBackendSetting = PreferredBackendDryRunSetting.DEFAULT,
                status = "failure",
                reason = "local_inference_failure",
                failureStage = "gpu_generate_compiled_model_invoke_failed",
                failureExceptionClass = "com.google.ai.edge.litertlm.LiteRtLmJniException",
                failureExceptionMessage =
                    "Status Code: 13. Message: ERROR: [runtime/executor/llm_litert_compiled_model_executor.cc:836] Failed to invoke the compiled model",
                gpuGenerateExceptionSeen = "true",
                gpuGenerateExceptionClass = "com.google.ai.edge.litertlm.LiteRtLmJniException",
                gpuGenerateExceptionStatusCode = "13",
                gpuGenerateExceptionErrorFile = "runtime/executor/llm_litert_compiled_model_executor.cc",
                gpuGenerateExceptionErrorLine = "836",
                gpuGenerateFailedBeforeFirstToken = "true",
            ),
        )

        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("failure_stage", "gpu_generate_compiled_model_invoke_failed")
        assertQairt244GpuNativeMarkerBridgeFieldsPresent(compact)
        assertTrue(
            compact.indexOf("qairt244_gpu_prefill_preinvoke_native_marker_exception_class=") <
                compact.indexOf("failure_exception_class=com.google.ai.edge.litertlm.LiteRtLmJniException"),
        )
    }

    @Test
    fun `failure compact includes gallery stack probe diagnostics when provided`() {
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            LocalInferenceFailureCompactInput(
                inputPrompt = "こんにちは",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                status = "failure",
                reason = "local_inference_failure",
                failureStage = "gpu_generate_compiled_model_invoke_failed",
                failureExceptionClass = "com.google.ai.edge.litertlm.LiteRtLmJniException",
                failureExceptionMessage = "Status Code: 13. Failed to invoke the compiled model",
                gpuGenerateExceptionSummary = "failed_to_invoke_compiled_model",
                gpuGenerateExceptionErrorFile = "runtime/executor/llm_litert_compiled_model_executor.cc",
                gpuGenerateExceptionErrorLine = "735",
                liteRtCompiledModelExecutorFailureCategory = "compiled_model_invoke",
                cpuGpuGenerateDiff = "cpu_callback_ok_gpu_compiled_model_invoke_failed",
                modelName = "gemma-4-E2B-it-edge-gallery.litertlm",
                modelFile = "/sdcard/Download/gemma-4-E2B-it-edge-gallery.litertlm",
                galleryStackProbeDiagnostics = GalleryStackGpuProbeRuntimeDiagnostics(
                    flavor = true,
                    enabled = true,
                    applicationId = "io.github.ninbyo02.lami.gallerystackgpu",
                    nativeStackSource = "not_staged",
                    libLiteRtSha256 = "unavailable",
                    libLiteRtLmJniSha256 = "unavailable",
                    libsManifestPresent = "artifact_only_not_packaged",
                    edgeGalleryModelExpected = "modelId=litert-community/gemma-4-E2B-it-litert-lm;size=2588147712",
                    modelPath = "/sdcard/Download/gemma-4-E2B-it-edge-gallery.litertlm",
                    modelExists = "true",
                    modelSizeBytes = "2588147712",
                    modelSha256IfAvailable = "script_only_not_computed_on_device",
                    allowlistConfigApplied = "true",
                    runtimeStackAlignmentLevel = "model_only",
                    thinkingApiAvailable = "false",
                    speculativeDecodingApiAvailable = "false",
                    allowlistAccelerators = "gpu,cpu",
                    allowlistVisionAccelerator = "gpu",
                    allowlistTopK = "64",
                    allowlistTopP = "0.95",
                    allowlistTemperature = "1.0",
                    allowlistMaxTokens = "4096",
                    allowlistMaxContextLength = "32000",
                ),
            ),
        )

        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("selected_backend", "GPU")
        compactFields.assertValue("route_family", "local_gpu")
        compactFields.assertValue("status", "failure")
        compactFields.assertValue("reason", "local_inference_failure")
        compactFields.assertValue("failure_stage", "gpu_generate_compiled_model_invoke_failed")
        compactFields.assertValue("gallery_stack_probe_enabled", "true")
        compactFields.assertValue("gallery_stack_probe_application_id", "io.github.ninbyo02.lami.gallerystackgpu")
        compactFields.assertValue("gallery_stack_probe_native_stack_source", "not_staged")
        compactFields.assertValue("gallery_stack_probe_liblitert_sha256", "unavailable")
        compactFields.assertValue("gallery_stack_probe_liblitertlm_jni_sha256", "unavailable")
        compactFields.assertValue("gallery_stack_probe_runtime_stack_alignment_level", "model_only")
        compactFields.assertValue("gallery_stack_probe_allowlist_config_applied", "true")
        compactFields.assertValue("litert_compiled_model_executor_failure_category", "compiled_model_invoke")
        compactFields.assertValue("gpu_generate_exception_error_file", "runtime/executor/llm_litert_compiled_model_executor.cc")
        compactFields.assertValue("gpu_generate_exception_error_line", "735")
        compactFields.assertValue("cpu_gpu_generate_diff", "cpu_callback_ok_gpu_compiled_model_invoke_failed")
    }

    @Test
    fun `failure compact includes runtime alignment probe diagnostics when provided`() {
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            LocalInferenceFailureCompactInput(
                inputPrompt = "こんにちは",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                status = "failure",
                reason = "local_inference_failure",
                failureStage = "gpu_generate_compiled_model_invoke_failed",
                failureExceptionClass = "com.google.ai.edge.litertlm.LiteRtLmJniException",
                failureExceptionMessage = "Status Code: 13. Failed to invoke the compiled model",
                gpuCallbackStreamingPathSelected = "true",
                gpuCallbackTextPromotedToUi = "false",
                gpuUiAppendFinished = "false",
                gpuStreamingCompletionReason = "unavailable",
                gpuGenerateExceptionErrorFile = "runtime/executor/llm_litert_compiled_model_executor.cc",
                gpuGenerateExceptionErrorLine = "735",
                liteRtLmErrorKind = "compiled_model_invoke_failed",
                gpuLiteRtExecutorErrorFile = "runtime/executor/llm_litert_compiled_model_executor.cc",
                gpuLiteRtExecutorErrorLine = "735",
                runtimeAlignmentProbeDiagnostics = RuntimeAlignmentProbeDiagnostics(
                    flavor = true,
                    stackSource = "dev-only GPU runtime alignment promotion candidate",
                    libLiteRtSha256 = "31b3c86cefaa0838a234af1bdff8831be4cff438c501afb9b9d50460fe83ed24",
                    libLiteRtLmJniSha256 = "ac97fd1a7e3755eb77127599928011a7ecd75f3170749f034f568de1e0d27b6f",
                    dispatchQualcommPresent = "false",
                    compilerPluginQualcommPresent = "false",
                    gemmaConstraintProviderPresent = "false",
                    resultCandidate = "failure",
                    successGate = "true",
                ),
            ),
        )

        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("runtime_alignment_probe_flavor", "true")
        compactFields.assertValue("runtime_alignment_stack_source", "dev-only GPU runtime alignment promotion candidate")
        compactFields.assertValue("runtime_alignment_liblitert_sha256", "31b3c86cefaa0838a234af1bdff8831be4cff438c501afb9b9d50460fe83ed24")
        compactFields.assertValue("runtime_alignment_liblitertlm_jni_sha256", "ac97fd1a7e3755eb77127599928011a7ecd75f3170749f034f568de1e0d27b6f")
        compactFields.assertValue("runtime_alignment_dispatch_qualcomm_present", "false")
        compactFields.assertValue("runtime_alignment_compiler_plugin_qualcomm_present", "false")
        compactFields.assertValue("runtime_alignment_gemma_constraint_provider_present", "false")
        compactFields.assertValue("runtime_alignment_result_candidate", "failure")
        compactFields.assertValue("runtime_alignment_success_gate", "true")
        compactFields.assertValue("gpu_callback_streaming_path_selected", "true")
        compactFields.assertValue("failure_stage", "gpu_generate_compiled_model_invoke_failed")
        compactFields.assertValue("litert_lm_error_kind", "compiled_model_invoke_failed")
        compactFields.assertValue("gpu_litert_executor_error_line", "735")
    }

    @Test
    fun `failure compact includes minimal runtime probe diagnostics when provided`() {
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            LocalInferenceFailureCompactInput(
                inputPrompt = "こんにちは",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                status = "success",
                reason = "gpu_callback_streaming_success",
                failureStage = "none",
                gpuCallbackStreamingPathSelected = "true",
                gpuCallbackTextPromotedToUi = "true",
                gpuUiAppendFinished = "true",
                gpuStreamingCompletionReason = "flow_completed_non_empty_response",
                gpuPrefillProbeDiagnostics = mapOf(
                    "minimal_runtime_probe_flavor" to "true",
                    "minimal_runtime_probe_liblitert_present" to "true",
                    "minimal_runtime_probe_liblitertlm_jni_present" to "true",
                    "minimal_runtime_probe_runtime_stack_source" to "core_pair_only",
                    "minimal_runtime_probe_result_candidate" to "success",
                    "minimal_runtime_probe_success_gate" to "true",
                    "minimal_runtime_probe_loaded_liblitert_sha256" to
                        "31b3c86cefaa0838a234af1bdff8831be4cff438c501afb9b9d50460fe83ed24",
                    "minimal_runtime_probe_loaded_liblitertlm_jni_sha256" to
                        "ac97fd1a7e3755eb77127599928011a7ecd75f3170749f034f568de1e0d27b6f",
                    "minimal_runtime_probe_dispatch_present" to "false",
                    "minimal_runtime_probe_compiler_plugin_present" to "false",
                    "minimal_runtime_probe_constraint_provider_present" to "false",
                ),
            ),
        )

        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("minimal_runtime_probe_flavor", "true")
        compactFields.assertValue("minimal_runtime_probe_liblitert_present", "true")
        compactFields.assertValue("minimal_runtime_probe_liblitertlm_jni_present", "true")
        compactFields.assertValue("minimal_runtime_probe_runtime_stack_source", "core_pair_only")
        compactFields.assertValue("minimal_runtime_probe_result_candidate", "success")
        compactFields.assertValue("minimal_runtime_probe_success_gate", "true")
        compactFields.assertValue(
            "minimal_runtime_probe_loaded_liblitert_sha256",
            "31b3c86cefaa0838a234af1bdff8831be4cff438c501afb9b9d50460fe83ed24",
        )
        compactFields.assertValue(
            "minimal_runtime_probe_loaded_liblitertlm_jni_sha256",
            "ac97fd1a7e3755eb77127599928011a7ecd75f3170749f034f568de1e0d27b6f",
        )
        compactFields.assertValue("minimal_runtime_probe_dispatch_present", "false")
        compactFields.assertValue("minimal_runtime_probe_compiler_plugin_present", "false")
        compactFields.assertValue("minimal_runtime_probe_constraint_provider_present", "false")
    }

    @Test
    fun `LiteRT-LM previous invocation still processing is classified`() {
        val target = IllegalStateException("Previous invocation still processing. Wait for done=true.")
        val wrapper = InvocationTargetException(target)
        val text = buildFailureText(
            setting = PreferredBackendDryRunSetting.GPU,
            throwable = wrapper,
            exceptionClass = wrapper.javaClass.name,
            exceptionMessage = wrapper.message ?: "none",
        )

        val textFields = DiagnosticFields.parse(text)
        textFields.assertValue("failure_stage", "engine-create")
        textFields.assertValue("failure_cause_class", "java.lang.IllegalStateException")
        textFields.assertValue("failure_cause_message", "Previous invocation still processing. Wait for done=true.")
        textFields.assertValue("lite_rt_lm_previous_invocation_still_processing", "true")
        textFields.assertValue("generate_concurrency_violation_suspected", "true")
        textFields.assertValue("guard_recommendation", "reset_gpu_engine_or_force_cpu")
    }

    @Test
    fun `local compact reflection keys do not change NPU S1 compact header`() {
        val localText = buildFailureText(
            setting = PreferredBackendDryRunSetting.DEFAULT,
            throwable = InvocationTargetException(IllegalStateException("local failure")),
            exceptionClass = InvocationTargetException::class.java.name,
            exceptionMessage = "none",
        )
        val npuText = buildNpuStandardRouteS1CompactDiagnosticCopyText(
            input = "こんにちは",
            result = NpuStandardRouteS1Result(
                status = "success",
                reason = "success",
                rawOutput = "こんにちは。",
                sanitizedOutput = "こんにちは。",
                qualityClassification = "natural_japanese",
                runDecodeReached = true,
                npuBackendEvidence = "QNN_HTP_V79_FastRPC_native_diag",
                fallbackUsed = false,
                timeout = false,
                freshCrash = false,
                inputPrompt = "こんにちは",
            ),
        )

        assertEquals("[DEV診断: Local inference failure compact]", localText.lineSequence().first())
        assertFalse("[DEV診断: NPU S1 compact]" in localText.lineSequence())
        assertEquals("[DEV診断: NPU S1 compact]", npuText.lineSequence().first())
        assertFalse("[DEV診断: Local inference failure compact]" in npuText.lineSequence())
        val npuTextFields = DiagnosticFields.parse(npuText)
        npuTextFields.assertAbsent("reflection_target_exception_class")
    }

    @Test
    fun `GPU callback streaming success compact includes output quality diagnostics`() {
        val context = buildGpuRouteContextForNewDiagnostics()
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "generate_streaming_completed",
            context = context,
            flags = LocalRouteDiagnosticFlags(
                heldEngineExists = true,
                heldEngineReused = true,
                engineCreateFinished = true,
                conversationCreateStarted = true,
                conversationCreateFinished = true,
                generateStarted = true,
                firstTokenReceived = true,
                failureStage = "none",
                gpuGenerateProbeMode = GPU_GENERATE_PROBE_MODE_NORMAL,
                gpuNormalRouteUseCallbackStreaming = true,
                gpuCallbackStreamingPathSelected = true,
                gpuCallbackTextPromotedToUi = true,
                gpuUiAppendFinished = true,
                gpuStreamingCompletionReason = "flow_completed_non_empty_response",
                gpuOutputRawCallbackTextLength = 18,
                gpuOutputRawCallbackTextHead = "こんにちは。材料です。",
                gpuOutputRawCallbackTextTail = "こんにちは。材料です。",
                gpuOutputPromotedTextLength = 18,
                gpuOutputPromotedTextHead = "こんにちは。材料です。",
                gpuOutputPromotedTextTail = "こんにちは。材料です。",
                gpuOutputFinalAssistantTextLength = 18,
                gpuOutputFinalAssistantTextHead = "こんにちは。材料です。",
                gpuOutputFinalAssistantTextTail = "こんにちは。材料です。",
                gpuOutputCallbackChunkCount = 3,
                gpuOutputEmptyChunkCount = 0,
                gpuOutputNonEmptyChunkCount = 3,
                gpuOutputChunkJoinStrategy = "raw_callback_append:dev_gate_normal_route",
                gpuOutputChunkBoundarySuspected = false,
                gpuOutputLastChunksSummary = "6:こん|6:材料|6:です",
                gpuOutputChunkLengthHistogram = "0=0;1_2=0;3_8=3;9_32=0;33_plus=0",
                gpuOutputQualityMatrixMode = "baseline",
                gpuOutputQualitySamplerMode = "edge_gallery_like",
                gpuOutputQualityStreamingMode = "incremental_callback_streaming",
                gpuOutputQualityEffectiveMaxTokens = "4096",
                gpuOutputQualityCollectOnlyEnabled = false,
                gpuOutputQualityUiIncrementalAppendEnabled = true,
                gpuOutputQualityCandidateResult = "quality_candidate_pass",
                gpuOutputQualityFailureBlockReason = "none",
                gpuOutputQualityRecommendation = "none",
                gpuOutputActualUiAppendedTextLength = 18,
                gpuOutputActualUiAppendedTextHead = "こんにちは。材料です。",
                gpuOutputActualUiAppendedTextTail = "こんにちは。材料です。",
                gpuOutputUiAppendChangedText = false,
                gpuOutputSourceCorruptionStage = "none",
                gpuCallbackAverageChunkLength = "6.00",
                gpuCallbackMedianChunkLength = "6",
                gpuCallbackP50ChunkLength = "6",
                gpuCallbackP90ChunkLength = "6",
                gpuCallbackP95ChunkLength = "6",
                gpuCallbackOneCharChunkCount = 0,
                gpuCallbackTwoCharOrLessChunkCount = 0,
                gpuCallbackOneCharChunkRatio = "0.000",
                gpuCallbackTwoCharOrLessChunkRatio = "0.000",
                gpuCallbackLongestChunkLength = 6,
                gpuCallbackShortestNonEmptyChunkLength = 6,
                gpuCallbackFirstChunksArtifact = "chunk_001 len=6 text=\"こん\"|chunk_002 len=6 text=\"材料\"",
                gpuCallbackLastChunksArtifact = "chunk_002 len=6 text=\"材料\"|chunk_003 len=6 text=\"です\"",
                callbackQualityClassification = "healthy_large_chunks",
                callbackCorruptionEarliestStage = "none",
            ),
            elapsedMs = 2_000L,
        )
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            buildLocalInferenceFailureCompactInputFromTrace(
                inputPrompt = "こんにちは",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                npuStandardRouteMode = NpuStandardRouteMode.OFF,
                trace = LocalInferenceTrace(localFailureDiagnosticsText = routeDiagnostics),
                status = "success",
                reason = "gpu_callback_streaming_success",
                routeContext = context,
            ),
        )

        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("gpu_output_raw_callback_text_length", "18")
        assertFalse(routeDiagnostics.contains("こんにちは。材料です。"))
        compactFields.assertValue("gpu_output_callback_chunk_count", "3")
        compactFields.assertValue("gpu_output_suspicious_fragment_detected", "false")
        compactFields.assertValue("gpu_output_suspicious_fragment_reason", "none")
        compactFields.assertValue("gpu_output_suspicious_fragment_position", "none")
        compactFields.assertValue("gpu_output_chunk_join_strategy", "raw_callback_append:dev_gate_normal_route")
        compactFields.assertValue("gpu_output_chunk_boundary_suspected", "false")
        val routeDiagnosticsFields = DiagnosticFields.parse(routeDiagnostics)
        routeDiagnosticsFields.assertAbsent("gpu_output_last_chunks_summary")
        compactFields.assertValue("gpu_output_quality_matrix_mode", "baseline")
        compactFields.assertValue("gpu_output_quality_sampler_mode", "edge_gallery_like")
        compactFields.assertValue("gpu_output_quality_streaming_mode", "incremental_callback_streaming")
        compactFields.assertValue("gpu_output_quality_effective_max_tokens", "4096")
        compactFields.assertValue("gpu_output_quality_collect_only_enabled", "false")
        compactFields.assertValue("gpu_output_quality_ui_incremental_append_enabled", "true")
        compactFields.assertValue("gpu_output_chunk_length_histogram", "0=0;1_2=0;3_8=3;9_32=0;33_plus=0")
        compactFields.assertValue("gpu_output_quality_candidate_result", "quality_candidate_pass")
        compactFields.assertValue("gpu_output_quality_recommendation", "none")
        compactFields.assertValue("gpu_output_actual_ui_appended_text_tail", "unavailable")
        compactFields.assertValue("average_chunk_length", "6.00")
        compactFields.assertValue("median_chunk_length", "6")
        compactFields.assertValue("p90_chunk_length", "6")
        compactFields.assertValue("one_char_chunk_ratio", "0.000")
        compactFields.assertValue("two_char_or_less_chunk_ratio", "0.000")
        routeDiagnosticsFields.assertAbsent("callback_first_30_chunks")
        routeDiagnosticsFields.assertAbsent("callback_last_30_chunks")
        compactFields.assertValue("callback_quality_classification", "healthy_large_chunks")
        compactFields.assertValue("callback_corruption_earliest_stage", "none")
    }

    @Test
    fun `GPU output suspicious fragment classifier detects synthetic corruption`() {
        val reason = classifyGpuOutputSuspiciousFragmentReason(
            rawSample = "材料は普通です。",
            promotedSample = "材料は普通です。",
            finalSample = "材料:** ml2 g）に）：：",
            rawLength = 8,
            finalLength = 18,
            nonEmptyChunkCount = 4,
        )

        assertEquals("final_text_only_suspicious_after_ui_or_markdown", reason)
    }

    @Test
    fun `GPU output suspicious fragment classifier detects tail tiny chunks`() {
        val reason = classifyGpuOutputSuspiciousFragmentReason(
            rawSample = "材料は普通です。 ：など易簡単いい調スパ",
            promotedSample = "材料は普通です。 ：など易簡単いい調スパ",
            finalSample = "材料は普通です。 ：など易簡単いい調スパ",
            rawLength = 45,
            finalLength = 45,
            nonEmptyChunkCount = 22,
        )

        assertEquals("tail_tiny_chunk_run", reason)
    }

    @Test
    fun `GPU output suspicious tail fragment diagnostics expose position and chunk boundary`() {
        val context = buildGpuRouteContextForNewDiagnostics()
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "generate_streaming_completed",
            context = context,
            flags = LocalRouteDiagnosticFlags(
                heldEngineExists = true,
                heldEngineReused = true,
                engineCreateFinished = true,
                conversationCreateFinished = true,
                generateStarted = true,
                firstTokenReceived = true,
                failureStage = "none",
                gpuGenerateProbeMode = GPU_GENERATE_PROBE_MODE_NORMAL,
                gpuNormalRouteUseCallbackStreaming = true,
                gpuCallbackStreamingPathSelected = true,
                gpuCallbackTextPromotedToUi = true,
                gpuUiAppendFinished = true,
                gpuStreamingCompletionReason = "flow_completed_non_empty_response",
                gpuOutputRawCallbackTextLength = 44,
                gpuOutputRawCallbackTextHead = "材料は普通です。",
                gpuOutputRawCallbackTextTail = "：など易簡単いい調スパ ml2 g）に）：：",
                gpuOutputPromotedTextLength = 44,
                gpuOutputPromotedTextHead = "材料は普通です。",
                gpuOutputPromotedTextTail = "：など易簡単いい調スパ ml2 g）に）：：",
                gpuOutputFinalAssistantTextLength = 44,
                gpuOutputFinalAssistantTextHead = "材料は普通です。",
                gpuOutputFinalAssistantTextTail = "：など易簡単いい調スパ ml2 g）に）：：",
                gpuOutputCallbackChunkCount = 30,
                gpuOutputEmptyChunkCount = 0,
                gpuOutputNonEmptyChunkCount = 30,
                gpuOutputChunkJoinStrategy = "raw_callback_append:dev_gate_normal_route",
                gpuOutputLastChunksSummary = "1:：|1:な|1:ど|1:易|1:簡|1:g|1:）",
                gpuOutputChunkLengthHistogram = "0=2;1_2=25;3_8=5;9_32=0;33_plus=0",
                gpuOutputQualityCandidateResult = "quality_candidate_fail",
                gpuOutputQualityFailureBlockReason = "chunk_boundary_or_sampler_fragmentation",
                gpuOutputQualityRecommendation = "run_collect_only_and_sampler_matrix",
                gpuCallbackAverageChunkLength = "1.50",
                gpuCallbackMedianChunkLength = "1",
                gpuCallbackP50ChunkLength = "1",
                gpuCallbackP90ChunkLength = "2",
                gpuCallbackP95ChunkLength = "2",
                gpuCallbackOneCharChunkCount = 20,
                gpuCallbackTwoCharOrLessChunkCount = 25,
                gpuCallbackOneCharChunkRatio = "0.667",
                gpuCallbackTwoCharOrLessChunkRatio = "0.833",
                gpuCallbackLongestChunkLength = 2,
                gpuCallbackShortestNonEmptyChunkLength = 1,
                gpuCallbackFirstChunksArtifact = "chunk_001 len=1 text=\"：\"|chunk_002 len=1 text=\"な\"",
                gpuCallbackLastChunksArtifact = "chunk_029 len=1 text=\"g\"|chunk_030 len=1 text=\"）\"",
                gpuPrefillProbeDiagnostics = mapOf(
                    "gpu_fragmentation_score" to "0.900",
                    "gpu_fragmentation_percentile" to "p50=1;p90=2;p95=2",
                    "gpu_fragmentation_head_score" to "0.600",
                    "gpu_fragmentation_middle_score" to "0.800",
                    "gpu_fragmentation_tail_score" to "1.000",
                    "gpu_chunk_size_distribution" to "0=2;1_2=25;3_8=5;9_32=0;33_plus=0",
                    "gpu_chunk_length_sequence" to "1,1,2,1,3,1,1",
                    "gpu_fragmentation_cluster_count" to "4",
                    "gpu_fragmentation_cluster_max_length" to "7",
                    "gpu_fragmentation_cluster_avg_length" to "4.25",
                    "gpu_sampler_root_cause_candidate" to "runtime_decode_fragmentation",
                ),
                callbackQualityClassification = "severe_fragmentation",
                callbackCorruptionEarliestStage = "raw_callback",
            ),
            elapsedMs = 2_000L,
        )
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            buildLocalInferenceFailureCompactInputFromTrace(
                inputPrompt = "カレーの材料をお願いします。",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                npuStandardRouteMode = NpuStandardRouteMode.OFF,
                trace = LocalInferenceTrace(localFailureDiagnosticsText = routeDiagnostics),
                status = "success",
                reason = "gpu_callback_streaming_success",
                routeContext = context,
            ),
        )

        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("gpu_output_suspicious_fragment_detected", "true")
        compactFields.assertValue("gpu_output_suspicious_fragment_position", "tail")
        compactFields.assertValue("gpu_output_mixed_japanese_fragment_detected", "true")
        compactFields.assertValue("gpu_output_mixed_language_fragment_detected", "true")
        compactFields.assertValue("gpu_output_chunk_boundary_suspected", "true")
        val routeDiagnosticsFields = DiagnosticFields.parse(routeDiagnostics)
        routeDiagnosticsFields.assertAbsent("gpu_output_last_chunks_summary")
        compactFields.assertValue("gpu_output_chunk_length_histogram", "0=2;1_2=25;3_8=5;9_32=0;33_plus=0")
        compactFields.assertValue("gpu_output_quality_candidate_result", "quality_candidate_fail")
        compactFields.assertValue("gpu_output_quality_failure_block_reason", "chunk_boundary_or_sampler_fragmentation")
        compactFields.assertValue("average_chunk_length", "1.50")
        compactFields.assertValue("two_char_or_less_chunk_ratio", "0.833")
        compactFields.assertValue("callback_quality_classification", "severe_fragmentation")
        compactFields.assertValue("callback_corruption_earliest_stage", "raw_callback")
        compactFields.assertValue("gpu_fragmentation_score", "0.900")
        compactFields.assertValue("gpu_fragmentation_percentile", "p50=1;p90=2;p95=2")
        compactFields.assertValue("gpu_fragmentation_tail_score", "1.000")
        compactFields.assertValue("gpu_chunk_size_distribution", "0=2;1_2=25;3_8=5;9_32=0;33_plus=0")
        compactFields.assertValue("gpu_chunk_length_sequence", "1,1,2,1,3,1,1")
        compactFields.assertValue("gpu_fragmentation_cluster_count", "4")
        compactFields.assertValue("gpu_fragmentation_cluster_max_length", "7")
        compactFields.assertValue("gpu_fragmentation_cluster_avg_length", "4.25")
        compactFields.assertValue("gpu_sampler_root_cause_candidate", "runtime_decode_fragmentation")
    }

    @Test
    fun `GPU callback quality comparison diagnostics identify smaller GPU chunks`() {
        val context = buildGpuRouteContextForNewDiagnostics()
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "generate_streaming_completed",
            context = context,
            flags = LocalRouteDiagnosticFlags(
                heldEngineExists = true,
                heldEngineReused = true,
                engineCreateFinished = true,
                conversationCreateFinished = true,
                generateStarted = true,
                firstTokenReceived = true,
                failureStage = "none",
                gpuGenerateProbeMode = GPU_GENERATE_PROBE_MODE_NORMAL,
                gpuNormalRouteUseCallbackStreaming = true,
                gpuCallbackStreamingPathSelected = true,
                gpuCallbackTextPromotedToUi = true,
                gpuUiAppendFinished = true,
                gpuStreamingCompletionReason = "flow_completed_non_empty_response",
                gpuOutputFinalAssistantTextLength = 60,
                gpuOutputCallbackChunkCount = 40,
                gpuOutputNonEmptyChunkCount = 40,
                gpuOutputSuspiciousFragmentDetected = true,
                gpuOutputQualityCandidateResult = "quality_candidate_fail",
                gpuCallbackAverageChunkLength = "1.75",
                gpuCallbackTwoCharOrLessChunkRatio = "0.900",
                cpuCompareRequested = true,
                cpuCompareEnabled = true,
                cpuCompareStarted = true,
                cpuCompareFinished = true,
                cpuCompareSkippedReason = "none",
                cpuCompareFailureStage = "none",
                cpuCompareEngineInitializeFinished = true,
                cpuCompareConversationCreateFinished = true,
                cpuCompareGenerateStarted = true,
                cpuCompareCallbackInvokedCount = 8,
                cpuCompareEmptyTextCount = 1,
                cpuCompareNonEmptyTextCount = 8,
                cpuCallbackAverageChunkLength = "12.50",
                cpuCallbackMedianChunkLength = "12",
                cpuCallbackP90ChunkLength = "16",
                cpuCallbackP95ChunkLength = "18",
                cpuCallbackOneCharChunkCount = 0,
                cpuCallbackTwoCharOrLessChunkCount = 0,
                cpuCallbackOneCharChunkRatio = "0.000",
                cpuCallbackTwoCharOrLessRatio = "0.000",
                cpuCallbackChunkLengthHistogram = "0=1;1_2=0;3_8=0;9_32=8;33_plus=0",
                cpuCallbackFirstChunksArtifact = "chunk_001 len=12 text=\"材料を\"",
                cpuCallbackLastChunksArtifact = "chunk_008 len=12 text=\"完成\"",
                cpuCallbackQualityClassification = "healthy_large_chunks",
                cpuOutputSuspiciousFragmentDetected = false,
                cpuOutputSuspiciousFragmentReason = "none",
                cpuOutputSourceCorruptionStage = "none",
                cpuGpuSamePrompt = true,
                cpuGpuSameMaxTokens = true,
                cpuGpuSameSamplerConfigHint = "edge_gallery_like",
            ),
            elapsedMs = 2_000L,
        )
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            buildLocalInferenceFailureCompactInputFromTrace(
                inputPrompt = "カレーの材料をお願いします。",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                npuStandardRouteMode = NpuStandardRouteMode.OFF,
                trace = LocalInferenceTrace(localFailureDiagnosticsText = routeDiagnostics),
                status = "success",
                reason = "gpu_callback_streaming_success",
                routeContext = context,
            ),
        )

        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("cpu_compare_requested", "true")
        compactFields.assertValue("cpu_compare_enabled", "true")
        compactFields.assertValue("cpu_compare_finished", "true")
        compactFields.assertValue("cpu_compare_skipped_reason", "none")
        compactFields.assertValue("cpu_callback_invoked_count", "8")
        compactFields.assertValue("cpu_callback_non_empty_text_count", "8")
        compactFields.assertValue("cpu_avg_chunk_length", "12.50")
        compactFields.assertValue("cpu_median_chunk_length", "12")
        compactFields.assertValue("cpu_p90_chunk_length", "16")
        compactFields.assertValue("cpu_one_char_chunk_ratio", "0.000")
        compactFields.assertValue("gpu_avg_chunk_length", "1.75")
        compactFields.assertValue("cpu_callback_count", "8")
        compactFields.assertValue("gpu_callback_count", "40")
        compactFields.assertValue("cpu_two_char_or_less_ratio", "0.000")
        compactFields.assertValue("cpu_chunk_length_histogram", "0=1;1_2=0;3_8=0;9_32=8;33_plus=0")
        compactFields.assertValue("cpu_callback_quality_classification", "healthy_large_chunks")
        compactFields.assertValue("cpu_output_suspicious_fragment_detected", "false")
        compactFields.assertValue("gpu_two_char_or_less_ratio", "0.900")
        compactFields.assertValue("callback_quality_compare_result", "gpu_only_corrupt")
        compactFields.assertValue("callback_quality_compare_reason", "gpu_chunks_much_smaller_than_cpu")
        compactFields.assertValue("cpu_gpu_avg_chunk_length_ratio", "0.140")
        compactFields.assertValue("cpu_gpu_two_char_or_less_ratio_delta", "0.900")
        compactFields.assertValue("cpu_gpu_callback_count_delta", "32")
        compactFields.assertValue("cpu_gpu_same_prompt", "true")
        compactFields.assertValue("cpu_gpu_same_max_tokens", "true")
    }

    @Test
    fun `GPU output collect only diagnostics show final commit mode`() {
        val context = buildGpuRouteContextForNewDiagnostics()
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "generate_streaming_completed",
            context = context,
            flags = LocalRouteDiagnosticFlags(
                heldEngineExists = true,
                heldEngineReused = true,
                engineCreateFinished = true,
                conversationCreateFinished = true,
                generateStarted = true,
                firstTokenReceived = true,
                failureStage = "none",
                gpuGenerateProbeMode = GPU_GENERATE_PROBE_MODE_NORMAL,
                gpuNormalRouteUseCallbackStreaming = true,
                gpuCallbackStreamingPathSelected = true,
                gpuCallbackTextPromotedToUi = true,
                gpuUiAppendFinished = true,
                gpuStreamingCompletionReason = "flow_completed_non_empty_response",
                gpuOutputQualityMatrixMode = "collect_only",
                gpuOutputQualityStreamingMode = "collect_only_final_commit",
                gpuOutputQualityCollectOnlyEnabled = true,
                gpuOutputQualityUiIncrementalAppendEnabled = false,
                gpuOutputRawCallbackTextLength = 20,
                gpuOutputRawCallbackTextHead = "材料をまとめます。",
                gpuOutputRawCallbackTextTail = "材料をまとめます。",
                gpuOutputPromotedTextLength = 20,
                gpuOutputPromotedTextHead = "材料をまとめます。",
                gpuOutputPromotedTextTail = "材料をまとめます。",
                gpuOutputFinalAssistantTextLength = 20,
                gpuOutputFinalAssistantTextHead = "材料をまとめます。",
                gpuOutputFinalAssistantTextTail = "材料をまとめます。",
                gpuOutputCallbackChunkCount = 4,
                gpuOutputEmptyChunkCount = 0,
                gpuOutputNonEmptyChunkCount = 4,
                gpuOutputChunkJoinStrategy = "raw_callback_collect_only_final_commit:dev_gate_normal_route",
                gpuOutputActualUiAppendedTextLength = 20,
                gpuOutputActualUiAppendedTextHead = "材料をまとめます。",
                gpuOutputActualUiAppendedTextTail = "材料をまとめます。",
                gpuOutputUiAppendChangedText = false,
            ),
            elapsedMs = 2_000L,
        )
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            buildLocalInferenceFailureCompactInputFromTrace(
                inputPrompt = "カレーの材料をお願いします。",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                npuStandardRouteMode = NpuStandardRouteMode.OFF,
                trace = LocalInferenceTrace(localFailureDiagnosticsText = routeDiagnostics),
                status = "success",
                reason = "gpu_callback_streaming_success",
                routeContext = context,
            ),
        )

        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("gpu_output_quality_matrix_mode", "collect_only")
        compactFields.assertValue("gpu_output_quality_streaming_mode", "collect_only_final_commit")
        compactFields.assertValue("gpu_output_quality_collect_only_enabled", "true")
        compactFields.assertValue("gpu_output_quality_ui_incremental_append_enabled", "false")
        compactFields.assertValue("gpu_output_chunk_join_strategy", "raw_callback_collect_only_final_commit:dev_gate_normal_route")
        compactFields.assertValue("gpu_output_ui_append_changed_text", "false")
    }

    @Test
    fun `Edge Gallery parity diagnostics expose candidate route differences`() {
        val context = buildGpuRouteContextForNewDiagnostics()
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "generate_streaming_completed",
            context = context,
            flags = LocalRouteDiagnosticFlags(
                heldEngineExists = true,
                heldEngineReused = false,
                engineCreateFinished = true,
                conversationCreateFinished = true,
                generateStarted = true,
                firstTokenReceived = true,
                failureStage = "none",
                gpuGenerateProbeMode = GPU_GENERATE_PROBE_MODE_NORMAL,
                gpuNormalRouteUseCallbackStreaming = true,
                gpuCallbackStreamingPathSelected = true,
                gpuCallbackStreamingReusedHeldEngine = false,
                gpuCallbackTextPromotedToUi = true,
                gpuUiAppendFinished = true,
                gpuStreamingCompletionReason = "flow_completed_non_empty_response",
                gpuConfigDiagnostics = buildGpuRouteConfigDiagnostics(
                    modelPath = "/sdcard/Download/gemma-4-E2B-it-edge-gallery.litertlm",
                    cacheDirPath = "/data/user/0/io.github.ninbyo02.lami.gpustandardminimal/cache",
                    preferredBackend = "GPU",
                    experimentMode = GPU_EXPERIMENT_MODE_NO_SAMPLING_ACCELERATION,
                ),
                gpuOutputQualityMatrixMode = GPU_OUTPUT_QUALITY_MATRIX_MODE_EDGE_GALLERY_PARITY_SAMPLER_NONE,
                gpuOutputQualitySamplerMode = GPU_OUTPUT_QUALITY_MATRIX_MODE_NO_SAMPLING_ACCELERATION,
                gpuOutputQualityStreamingMode = "incremental_callback_streaming",
                gpuOutputQualityEffectiveMaxTokens = "512",
                gpuOutputQualityCollectOnlyEnabled = false,
                gpuOutputQualityUiIncrementalAppendEnabled = true,
                gpuOutputQualityCandidateResult = "quality_candidate_fail",
                gpuOutputQualityFailureBlockReason = "callback_source_already_suspicious",
                gpuOutputQualityRecommendation = "compare_sampler_modes_and_max_tokens",
                gpuOutputSourceCorruptionStage = "raw_callback",
                gpuOutputCallbackChunkCount = 40,
                gpuOutputNonEmptyChunkCount = 40,
                gpuOutputSuspiciousFragmentDetected = true,
                gpuOutputSuspiciousFragmentReason = "many_tiny_fragments",
                gpuCallbackAverageChunkLength = "1.70",
                gpuCallbackTwoCharOrLessChunkRatio = "0.900",
                gpuPrefillProbeDiagnostics = mapOf(
                    "gpu_sampler_root_cause_candidate" to "runtime_decode_fragmentation",
                ),
                callbackQualityClassification = "severe_fragmentation",
                callbackCorruptionEarliestStage = "raw_callback",
            ),
            elapsedMs = 2_000L,
        )
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            buildLocalInferenceFailureCompactInputFromTrace(
                inputPrompt = "カレーの材料をお願いします。",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                npuStandardRouteMode = NpuStandardRouteMode.OFF,
                trace = LocalInferenceTrace(localFailureDiagnosticsText = routeDiagnostics),
                status = "success",
                reason = "gpu_callback_streaming_success",
                routeContext = context,
            ),
        )

        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("edge_gallery_parity_mode", "edge_gallery_parity_sampler_none")
        compactFields.assertValue("edge_gallery_parity_engine_config_profile", "edge_gallery_like_text_only")
        compactFields.assertValue("edge_gallery_parity_conversation_config_profile", "no_sampler_config")
        compactFields.assertValue("edge_gallery_parity_callback_mode", "incremental_callback_streaming")
        compactFields.assertValue("edge_gallery_parity_holder_reuse", "false")
        compactFields.assertValue("edge_gallery_parity_cache_dir_mode", "gallery_like_null_for_app_model_path")
        compactFields.assertValue("edge_gallery_parity_sampler_present", "false")
        compactFields.assertValue("edge_gallery_parity_candidate_result", "quality_candidate_fail")
        compactFields.assertValue("edge_gallery_parity_difference_summary", "edge_gallery_gpu_ok_lami_gpu_raw_callback_decode_fragmentation")
        compactFields.assertValue("gpu_output_quality_promotion_blocker", "true")
    }

    @Test
    fun `Edge Gallery final response probe diagnostics expose callback semantics candidates`() {
        val context = buildGpuRouteContextForNewDiagnostics()
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "generate_streaming_completed",
            context = context,
            flags = LocalRouteDiagnosticFlags(
                heldEngineExists = true,
                heldEngineReused = true,
                engineCreateFinished = true,
                conversationCreateFinished = true,
                generateStarted = true,
                firstTokenReceived = true,
                failureStage = "none",
                gpuGenerateProbeMode = GPU_GENERATE_PROBE_MODE_NORMAL,
                gpuNormalRouteUseCallbackStreaming = true,
                gpuCallbackStreamingPathSelected = true,
                gpuCallbackTextPromotedToUi = true,
                gpuUiAppendFinished = true,
                gpuStreamingCompletionReason = "flow_completed_non_empty_response",
                gpuOutputQualityMatrixMode = GPU_OUTPUT_QUALITY_MATRIX_MODE_EDGE_GALLERY_FINAL_RESPONSE_PROBE,
                gpuOutputQualitySamplerMode = "edge_gallery_like",
                gpuOutputQualityStreamingMode = "collect_only_final_commit",
                gpuOutputQualityEffectiveMaxTokens = "512",
                gpuOutputQualityCollectOnlyEnabled = true,
                gpuOutputQualityUiIncrementalAppendEnabled = false,
                gpuOutputQualityCandidateResult = "quality_candidate_fail",
                gpuOutputQualityFailureBlockReason = "callback_source_already_suspicious",
                gpuOutputSourceCorruptionStage = "raw_callback",
                gpuOutputCallbackChunkCount = 120,
                gpuOutputNonEmptyChunkCount = 110,
                gpuOutputSuspiciousFragmentDetected = true,
                gpuOutputSuspiciousFragmentReason = "many_tiny_fragments",
                gpuCallbackAverageChunkLength = "1.70",
                gpuCallbackTwoCharOrLessChunkRatio = "0.900",
                gpuPrefillProbeDiagnostics = mapOf(
                    "gpu_sampler_root_cause_candidate" to "runtime_decode_fragmentation",
                    "edge_gallery_generate_api_candidate" to "send_message_async_flow_collect_final_candidate",
                    "edge_gallery_callback_text_semantics_candidate" to "delta_chunks",
                    "edge_gallery_callback_done_semantics_candidate" to "done_true_not_seen",
                    "lami_callback_join_strategy_candidate" to "raw_callback_collect_only_final_commit:dev_gate_normal_route",
                    "gpu_callback_last_non_empty_text_length" to "2",
                    "gpu_callback_last_non_empty_text_sha256" to "lastsha",
                    "gpu_callback_accumulated_text_sha256" to "accumsha",
                    "gpu_callback_final_candidate_text_sha256" to "finalsha",
                    "gpu_callback_final_candidate_source" to "last_non_empty_callback",
                    "edge_gallery_final_response_probe_result" to "fail",
                    "edge_gallery_final_response_probe_difference_summary" to
                        "last_non_empty_callback_is_delta_not_final_response",
                ),
                callbackQualityClassification = "severe_fragmentation",
                callbackCorruptionEarliestStage = "raw_callback",
            ),
            elapsedMs = 2_000L,
        )
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            buildLocalInferenceFailureCompactInputFromTrace(
                inputPrompt = "カレーの材料をお願いします。",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                npuStandardRouteMode = NpuStandardRouteMode.OFF,
                trace = LocalInferenceTrace(localFailureDiagnosticsText = routeDiagnostics),
                status = "success",
                reason = "gpu_callback_streaming_success",
                routeContext = context,
            ),
        )

        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("gpu_output_quality_matrix_mode", "edge_gallery_final_response_probe")
        compactFields.assertValue("edge_gallery_generate_api_candidate", "send_message_async_flow_collect_final_candidate")
        compactFields.assertValue("edge_gallery_callback_text_semantics_candidate", "delta_chunks")
        compactFields.assertValue("edge_gallery_callback_done_semantics_candidate", "done_true_not_seen")
        compactFields.assertValue("lami_callback_join_strategy_candidate", "raw_callback_collect_only_final_commit:dev_gate_normal_route")
        compactFields.assertValue("gpu_callback_last_non_empty_text_length", "2")
        compactFields.assertValue("gpu_callback_final_candidate_source", "last_non_empty_callback")
        compactFields.assertValue("edge_gallery_final_response_probe_result", "fail")
        compactFields.assertValue("edge_gallery_final_response_probe_difference_summary", "last_non_empty_callback_is_delta_not_final_response")
        compactFields.assertValue("gpu_output_quality_promotion_blocker", "true")
    }

    @Test
    fun `GPU perf slow path classifier separates first token and tokenizer delays`() {
        assertEquals(
            "slow_first_token",
            classifyGpuPerfSlowPathReason(
                engineCreateOrReuse = "reuse",
                engineAcquireElapsedMs = 100,
                generateToFirstTokenMs = 2_500,
                callbackTotalElapsedMs = 500,
                visibleTokensPerSecond = "35.0",
                tokenizerCountDurationMs = 0,
            ),
        )
        assertEquals(
            "slow_tokenizer_count",
            classifyGpuPerfSlowPathReason(
                engineCreateOrReuse = "reuse",
                engineAcquireElapsedMs = 100,
                generateToFirstTokenMs = 300,
                callbackTotalElapsedMs = 500,
                visibleTokensPerSecond = "35.0",
                tokenizerCountDurationMs = 1_500,
            ),
        )
    }

    @Test
    fun `GPU perf and holder lifecycle diagnostics are copied into compact`() {
        val context = buildGpuRouteContextForNewDiagnostics()
        val routeDiagnostics = buildLocalRouteDiagnosticTrace(
            stage = "generate_streaming_completed",
            context = context,
            flags = LocalRouteDiagnosticFlags(
                heldEngineExists = true,
                heldEngineReused = true,
                failureStage = "none",
                gpuGenerateProbeMode = GPU_GENERATE_PROBE_MODE_NORMAL,
                gpuNormalRouteUseCallbackStreaming = true,
                gpuCallbackStreamingPathSelected = true,
                gpuCallbackTextPromotedToUi = true,
                gpuUiAppendFinished = true,
                gpuStreamingCompletionReason = "flow_completed_non_empty_response",
                gpuPerfEngineAcquireElapsedMs = 42,
                gpuPerfEngineCreateOrReuse = "reuse",
                gpuPerfConversationCreateElapsedMs = 12,
                gpuPerfGenerateToFirstTokenMs = 350,
                gpuPerfFirstToLastCallbackMs = 900,
                gpuPerfCallbackTotalElapsedMs = 980,
                gpuPerfLamiVisibleTokensPerSecond = "24.5",
                gpuPerfTokenizerCountDurationMs = 75,
                gpuHolderLifecycleEventAfterSuccess = "clear_after_success",
                gpuHolderLifecycleLastActivityState = "background",
                gpuHolderLifecycleLastAppVisibility = "background",
                gpuHolderLifecycleClearTriggerElapsedMs = 10_000,
                gpuHolderLifecycleClearAfterSuccessMs = 120,
                gpuHolderLifecycleClearDuringActiveGenerate = false,
                gpuHolderLifecycleClearAfterUiAppend = true,
                gpuHolderLifecycleClearReasonDetail = "app-backgrounded",
                gpuHolderLifecycleBackgroundDetectionSource = "HeldEngineLifecycleBridge.onStop",
                gpuHolderLifecycleOnStopDeferred = true,
                gpuHolderLifecycleOnStopDeferReason = "transient_onstop_after_success_ui_append",
                gpuHolderLifecycleClearSuppressedAfterSuccess = true,
                gpuHolderLifecycleClearSuppressedReason = "transient_onstop_after_success_ui_append",
                gpuHolderLifecycleActualBackgroundConfirmed = false,
                gpuHolderLifecycleReuseExpectedNextTurn = true,
            ),
            elapsedMs = 2_000L,
        )
        val compact = buildLocalInferenceFailureCompactDiagnosticsText(
            buildLocalInferenceFailureCompactInputFromTrace(
                inputPrompt = "こんにちは",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                npuStandardRouteMode = NpuStandardRouteMode.OFF,
                trace = LocalInferenceTrace(localFailureDiagnosticsText = routeDiagnostics),
                status = "success",
                reason = "gpu_callback_streaming_success",
                routeContext = context,
            ),
        )

        val compactFields = DiagnosticFields.parse(compact)
        compactFields.assertValue("gpu_perf_engine_acquire_elapsed_ms", "42")
        compactFields.assertValue("gpu_perf_engine_create_or_reuse", "reuse")
        compactFields.assertValue("gpu_perf_slow_path_detected", "false")
        compactFields.assertValue("gpu_holder_lifecycle_clear_reason_detail", "app-backgrounded")
        compactFields.assertValue("gpu_holder_lifecycle_clear_after_success_ms", "120")
        compactFields.assertValue("gpu_holder_lifecycle_background_detection_source", "HeldEngineLifecycleBridge.onStop")
        compactFields.assertValue("gpu_holder_lifecycle_onstop_deferred", "true")
        compactFields.assertValue("gpu_holder_lifecycle_clear_suppressed_after_success", "true")
        compactFields.assertValue("gpu_holder_lifecycle_actual_background_confirmed", "false")
        compactFields.assertValue("gpu_holder_lifecycle_reuse_expected_next_turn", "true")
    }

    @Test
    fun `GPU prefill probe disabled does not report normal generate blocking`() {
        val trace = buildLocalRouteDiagnosticTrace(
            stage = "generate_started",
            context = buildGpuRouteContextForNewDiagnostics(),
            flags = LocalRouteDiagnosticFlags(
                gpuPrefillProbeEnabled = false,
                gpuPrefillProbeRequested = false,
                gpuPrefillProbeBlocksNormalGenerate = false,
            ),
        )

        val traceFields = DiagnosticFields.parse(trace)
        traceFields.assertValue("gpu_prefill_probe_enabled", "false")
        traceFields.assertValue("gpu_prefill_probe_requested", "false")
        traceFields.assertValue("gpu_prefill_probe_blocks_normal_generate", "false")
        traceFields.assertValue("gpu_prefill_probe_block_reason", "none")
    }

    @Test
    fun `GPU prefill probe enabled without held engine exposes clear block reason`() {
        val probeText = buildGpuPrefillProbeStartBlockedDiagnosticsText(
            reason = "no_held_engine",
            useHeldEngineRequested = true,
            heldEnginePresentBefore = false,
            heldEngineAcquireResult = "blocked_no_held_engine",
        )
        val trace = buildLocalRouteDiagnosticTrace(
            stage = "gpu_prefill_probe_start_blocked",
            context = buildGpuRouteContextForNewDiagnostics(),
            flags = LocalRouteDiagnosticFlags(
                failureStage = "gpu_prefill_probe_start_blocked",
                gpuPrefillProbeDiagnostics = extractGpuPrefillProbeDiagnostics(probeText),
            ),
        )

        val traceFields = DiagnosticFields.parse(trace)
        traceFields.assertValue("gpu_prefill_probe_enabled", "true")
        traceFields.assertValue("gpu_prefill_probe_requested", "true")
        traceFields.assertValue("gpu_prefill_probe_blocks_normal_generate", "true")
        traceFields.assertValue("gpu_prefill_probe_block_reason", "no_held_engine")
        traceFields.assertValue("gpu_prefill_probe_requires_held_engine", "true")
        traceFields.assertValue("gpu_prefill_probe_held_engine_present", "false")
    }

    @Test
    fun `CPU compact does not include GPU quality and minimal runtime candidate diagnostics without route trace`() {
        val text = buildFailureText(PreferredBackendDryRunSetting.CPU)

        val textFields = DiagnosticFields.parse(text)
        textFields.assertAbsent("standard_gpu_minimal_runtime_candidate_flavor")
        textFields.assertAbsent("gpu_output_raw_callback_text_length")
        textFields.assertAbsent("gpu_perf_engine_acquire_elapsed_ms")
    }

    private fun buildFailureText(
        setting: PreferredBackendDryRunSetting,
        throwable: Throwable? = null,
        exceptionClass: String? = null,
        exceptionMessage: String? = null,
    ): String =
        buildLocalInferenceFailureCompactDiagnosticsText(
            buildLocalInferenceFailureCompactInputFromTrace(
                inputPrompt = "こんにちは",
                preferredBackendSetting = setting,
                npuStandardRouteMode = NpuStandardRouteMode.OFF,
                trace = LocalInferenceTrace(
                    localModelDisplayName = "gemma-local",
                    mediaPipeProbeModelPath = "/tmp/gemma-local.litertlm",
                    requestedPreferredBackend = setting.name,
                    appliedPreferredBackend = when (setting) {
                        PreferredBackendDryRunSetting.DEFAULT -> null
                        else -> setting.name
                    },
                    preferredBackendApplyResult = if (setting == PreferredBackendDryRunSetting.DEFAULT) {
                        "skipped-default"
                    } else {
                        "applied"
                    },
                    localFailureDiagnosticsText = """
                        failure stage=engine-create
                        exception class=IllegalStateException
                        exception message=create failed
                    """.trimIndent(),
                ),
                reason = "local_inference_failure",
                exceptionClass = exceptionClass,
                exceptionMessage = exceptionMessage,
                throwable = throwable,
                routeContext = buildLocalRouteDiagnosticContext(
                    selectedModelName = "gemma-local",
                    selectedModelFile = "/tmp/gemma-local.litertlm",
                    preferredBackend = setting.name,
                    npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
                    effectiveNpuStandardRouteMode = NpuStandardRouteMode.OFF.name,
                    shouldEnterNpuS1 = false,
                    localRouteEntered = true,
                ),
                ttsRequested = true,
                markdownRequested = true,
                streamingRequested = true,
                processPid = "1234",
            ),
        )

    @Test
    fun `GPU timeout with partial output remains a failure`() {
        assertTrue(
            isGpuTimeoutPartialPreservedFailure(
                isErrorState = true,
                response = "途中まで生成された応答",
                preferredBackendApplyResult = GPU_TIMEOUT_PARTIAL_PRESERVED_APPLY_RESULT,
            ),
        )
    }

    @Test
    fun `GPU timeout partial marker cannot turn READY into a failure result`() {
        assertFalse(
            isGpuTimeoutPartialPreservedFailure(
                isErrorState = false,
                response = "complete-looking but timed-out response",
                preferredBackendApplyResult = GPU_TIMEOUT_PARTIAL_PRESERVED_APPLY_RESULT,
            ),
        )
    }

    @Test
    fun `GPU timeout partial failure requires non-blank output and marker`() {
        assertFalse(
            isGpuTimeoutPartialPreservedFailure(
                isErrorState = true,
                response = " ",
                preferredBackendApplyResult = GPU_TIMEOUT_PARTIAL_PRESERVED_APPLY_RESULT,
            ),
        )
        assertFalse(
            isGpuTimeoutPartialPreservedFailure(
                isErrorState = true,
                response = "partial",
                preferredBackendApplyResult = "timeout",
            ),
        )
    }

    private fun assertStandardLiteRtLmApiFields(fields: DiagnosticFields) {
        fields.assertValue("litert_lm_backend_candidates", "CPU,GPU,NPU")
        fields.assertValue("litert_lm_backend_gpu_artisan_available", "false")
        fields.assertValue("litert_lm_backend_cpu_artisan_available", "false")
        fields.assertValue("litert_lm_backend_google_tensor_artisan_available", "false")
        fields.assertValue("litert_lm_engine_config_artisan_api_available", "false")
        fields.assertValue("litert_lm_runtime_config_available", "false")
        fields.assertValue("litert_lm_backend_constraint_api_available", "false")
        fields.assertValue("litert_lm_preferred_engine_type_api_available", "false")
        fields.assertValue("litert_runtime_executor_candidates", "Backend.GPU,GPU")
        fields.assertValue("litert_runtime_executor_selection_hint", "public_api_executor_selection_surface_unavailable")
        fields.assertValue("litert_runtime_backend_constraint_hint", "public_api_backend_constraint_surface_unavailable")
        fields.assertValue("litert_runtime_compiled_model_executor_hint", "native_or_internal_compiled_model_executor_only")
        fields.assertValue("litert_runtime_gpu_executor_hint", "public_backend_gpu_only")
        fields.assertValue("litert_runtime_artisan_evidence", "edge_gallery_static_only_public_api_unavailable")
    }

    private fun assertQairt244GpuNativeMarkerBridgeFieldsPresent(text: String) {
        val fields = DiagnosticFields.parse(text)
        fields.assertValue("qairt244_gpu_prefill_preinvoke_marker_expected", "qairt244_gpu_prefill_preinvoke_v1")
        val result = fields["qairt244_gpu_prefill_preinvoke_kotlin_bridge_call_result"]
        assertTrue("Unexpected native marker bridge result: $result", result == "success" || result == "failure")
        fields.assertValue("qairt244_gpu_prefill_preinvoke_jni_symbol_available", (result == "success").toString())
        if (result == "success") {
            val marker = fields["qairt244_gpu_prefill_preinvoke_native_marker_string"]
            assertTrue(marker.isNotBlank())
            fields.assertValue(
                "qairt244_gpu_prefill_preinvoke_native_marker_available",
                marker.contains("qairt244_gpu_prefill_preinvoke_v1").toString(),
            )
            fields.assertValue("qairt244_gpu_prefill_preinvoke_native_marker_exception_class", "none")
            fields.assertValue("qairt244_gpu_prefill_preinvoke_native_marker_exception_message", "none")
        } else {
            fields.assertValue("qairt244_gpu_prefill_preinvoke_native_marker_string", "unavailable")
            fields.assertValue("qairt244_gpu_prefill_preinvoke_native_marker_available", "false")
            fields.assertNonBlank("qairt244_gpu_prefill_preinvoke_native_marker_exception_class")
            fields.assertNonBlank("qairt244_gpu_prefill_preinvoke_native_marker_exception_message")
        }
    }

    private fun createNativeStackTestDir(
        litertLmJniPayload: String = "litertlm",
    ): File {
        val dir = Files.createTempDirectory("lami-runtime-stack-test").toFile()
        dir.resolve("libLiteRt.so").writeText("litert")
        dir.resolve("liblitertlm_jni.so").writeText(litertLmJniPayload)
        dir.resolve("libLiteRtDispatch_Qualcomm.so").writeText("dispatch")
        dir.resolve("libLiteRtCompilerPlugin_Qualcomm.so").writeText("compiler")
        dir.resolve("libGemmaModelConstraintProvider.so").writeText("constraint")
        return dir
    }

    private fun createCorePairNativeStackTestDir(): File {
        val dir = Files.createTempDirectory("lami-runtime-core-pair-test").toFile()
        dir.resolve("libLiteRt.so").writeText("litert")
        dir.resolve("liblitertlm_jni.so").writeText("litertlm")
        return dir
    }

    private fun matchingMinimalLoadedRuntimeStack(): LoadedRuntimeNativeStackDiagnostics =
        LoadedRuntimeNativeStackDiagnostics(
            sourceFlavor = "standard",
            nativeLibraryDir = "/data/app/lib/arm64-v8a",
            nativeStackSource = "standardDebug_minimal_runtime_dev_gate",
            libLiteRtPresent = "true",
            libLiteRtSha256 = STANDARD_GPU_MINIMAL_RUNTIME_CANDIDATE_LITERT_SHA256,
            libLiteRtLmJniPresent = "true",
            libLiteRtLmJniSha256 = STANDARD_GPU_MINIMAL_RUNTIME_CANDIDATE_LITERTLM_JNI_SHA256,
            dispatchQualcommPresent = "false",
            dispatchQualcommSha256 = "unavailable",
            compilerPluginQualcommPresent = "false",
            compilerPluginQualcommSha256 = "unavailable",
            gemmaConstraintProviderPresent = "false",
            gemmaConstraintProviderSha256 = "unavailable",
            fullStackCandidateUnit = "libLiteRt.so+liblitertlm_jni.so",
            alignmentInterpretation = "minimal_runtime_core_pair_candidate",
        )

    private fun buildGpuRouteContextForNewDiagnostics(): LocalRouteDiagnosticContext =
        buildLocalRouteDiagnosticContext(
            selectedModelName = "gemma-4-E2B-it-edge-gallery",
            selectedModelFile = "/models/gemma-4-E2B-it-edge-gallery.litertlm",
            selectedModelPath = "/models/gemma-4-E2B-it-edge-gallery.litertlm",
            preferredBackend = "GPU",
            npuStandardRouteMode = NpuStandardRouteMode.OFF.name,
            shouldEnterNpuS1 = false,
            localRouteEntered = true,
        )
}
