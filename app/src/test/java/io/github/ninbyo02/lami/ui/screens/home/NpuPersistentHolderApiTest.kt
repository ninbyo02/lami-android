package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NpuPersistentHolderApiTest {
    @Test
    fun `create close dev ui labels are stable`() {
        assertTrue(NPU_PERSISTENT_HOLDER_CREATE_CLOSE_UI_TITLE.contains("NPU Persistent Holder Create/Close Probe"))
        assertTrue(NPU_PERSISTENT_HOLDER_CREATE_CLOSE_RUN_LABEL.contains("Run Holder Create/Close Probe"))
        assertTrue(
            NPU_PERSISTENT_HOLDER_CREATE_CLOSE_COPY_SUMMARY_LABEL.contains(
                "Copy Holder Create/Close Summary",
            ),
        )
        assertTrue(
            NPU_PERSISTENT_HOLDER_CREATE_CLOSE_COPY_FULL_DUMP_LABEL.contains(
                "Copy Holder Create/Close Full Dump",
            ),
        )
        assertTrue(
            NPU_PERSISTENT_HOLDER_CREATE_CLOSE_NO_RESULT.contains(
                "no holder create/close probe result available",
            ),
        )
        assertTrue(NPU_PERSISTENT_HOLDER_RUN_ONCE_UI_TITLE.contains("NPU Persistent Holder Run Once Probe"))
        assertTrue(NPU_PERSISTENT_HOLDER_RUN_ONCE_RUN_LABEL.contains("Run Holder Run Once Probe"))
        assertTrue(
            NPU_PERSISTENT_HOLDER_RUN_ONCE_COPY_SUMMARY_LABEL.contains(
                "Copy Holder Run Once Summary",
            ),
        )
        assertTrue(
            NPU_PERSISTENT_HOLDER_RUN_ONCE_COPY_FULL_DUMP_LABEL.contains(
                "Copy Holder Run Once Full Dump",
            ),
        )
        assertTrue(
            NPU_PERSISTENT_HOLDER_RUN_ONCE_NO_RESULT.contains(
                "no holder run once probe result available",
            ),
        )
        assertTrue(NPU_PERSISTENT_HOLDER_TWO_TURN_UI_TITLE.contains("NPU Persistent Holder Two-Turn Probe"))
        assertTrue(NPU_PERSISTENT_HOLDER_TWO_TURN_RUN_LABEL.contains("Run Holder Two-Turn Probe"))
        assertTrue(
            NPU_PERSISTENT_HOLDER_TWO_TURN_COPY_SUMMARY_LABEL.contains(
                "Copy Holder Two-Turn Summary",
            ),
        )
        assertTrue(
            NPU_PERSISTENT_HOLDER_TWO_TURN_COPY_FULL_DUMP_LABEL.contains(
                "Copy Holder Two-Turn Full Dump",
            ),
        )
        assertTrue(
            NPU_PERSISTENT_HOLDER_TWO_TURN_NO_RESULT.contains(
                "no holder two-turn probe result available",
            ),
        )
        assertTrue(NPU_PERSISTENT_HOLDER_FIVE_TURN_UI_TITLE.contains("NPU Persistent Holder Five-Turn Probe"))
        assertTrue(NPU_PERSISTENT_HOLDER_FIVE_TURN_RUN_LABEL.contains("Run Holder Five-Turn Probe"))
        assertTrue(
            NPU_PERSISTENT_HOLDER_FIVE_TURN_COPY_SUMMARY_LABEL.contains(
                "Copy Holder Five-Turn Summary",
            ),
        )
        assertTrue(
            NPU_PERSISTENT_HOLDER_FIVE_TURN_COPY_FULL_DUMP_LABEL.contains(
                "Copy Holder Five-Turn Full Dump",
            ),
        )
        assertTrue(
            NPU_PERSISTENT_HOLDER_FIVE_TURN_NO_RESULT.contains(
                "no holder five-turn probe result available",
            ),
        )
        assertTrue(NPU_PERSISTENT_HOLDER_TEN_TURN_UI_TITLE.contains("NPU Persistent Holder Ten-Turn Probe"))
        assertTrue(NPU_PERSISTENT_HOLDER_TEN_TURN_RUN_LABEL.contains("Run Holder Ten-Turn Probe"))
        assertTrue(
            NPU_PERSISTENT_HOLDER_TEN_TURN_COPY_SUMMARY_LABEL.contains(
                "Copy Holder Ten-Turn Summary",
            ),
        )
        assertTrue(
            NPU_PERSISTENT_HOLDER_TEN_TURN_COPY_FULL_DUMP_LABEL.contains(
                "Copy Holder Ten-Turn Full Dump",
            ),
        )
        assertTrue(
            NPU_PERSISTENT_HOLDER_TEN_TURN_NO_RESULT.contains(
                "no holder ten-turn probe result available",
            ),
        )
        assertTrue(
            NPU_TRUE_ENGINE_HOLDER_CREATE_CLOSE_UI_TITLE.contains(
                "NPU True Engine Holder Create/Close Probe",
            ),
        )
        assertTrue(
            NPU_TRUE_ENGINE_HOLDER_CREATE_CLOSE_RUN_LABEL.contains(
                "Run True Engine Holder Create/Close Probe",
            ),
        )
        assertTrue(
            NPU_TRUE_ENGINE_HOLDER_CREATE_CLOSE_COPY_SUMMARY_LABEL.contains(
                "Copy True Engine Holder Summary",
            ),
        )
        assertTrue(
            NPU_TRUE_ENGINE_HOLDER_CREATE_CLOSE_COPY_FULL_DUMP_LABEL.contains(
                "Copy True Engine Holder Full Dump",
            ),
        )
        assertTrue(
            NPU_TRUE_ENGINE_HOLDER_CREATE_CLOSE_NO_RESULT.contains(
                "no true engine holder create/close probe result available",
            ),
        )
        assertTrue(
            NPU_TRUE_ENGINE_HOLDER_CREATE_CLOSE_NATIVE_PROBE_MODE.contains(
                "true_engine_create_close_only",
            ),
        )
        assertTrue(
            NPU_TRUE_ENGINE_HOLDER_CREATE_CLOSE_BLOCK_REASON.contains(
                "temporarily_blocked_to_restore_startup",
            ),
        )
    }

    @Test
    fun `not exposed holder api summary does not infer persistent support`() {
        val text = formatNpuPersistentHolderApiProbeSummary()

        val textFields = DiagnosticFields.parse(text)
        textFields.assertValue("test_name", "NPU Persistent Holder API Probe")
        textFields.assertValue("holder_api_available", "false")
        textFields.assertValue("holder_api_reason", "needs_native_jni_support")
        textFields.assertValue("holder_create_supported", "false")
        textFields.assertValue("holder_run_supported", "false")
        textFields.assertValue("holder_close_supported", "false")
        textFields.assertValue("holder_diagnostics_supported", "false")
        textFields.assertValue("native_holder_stub_available", "false")
        textFields.assertValue("native_holder_create_close_available", "false")
        textFields.assertValue("native_holder_stub_version", "unavailable")
        textFields.assertValue("persistent_multi_turn_possible", "false")
        textFields.assertValue("engine_reuse_observed", "unavailable")
    }

    @Test
    fun `not exposed holder api keeps session blocked and recommends native holder work`() {
        val api: NpuPersistentHolderApi = NotExposedNpuPersistentHolderApi
        val result = api.createHolder(
            NpuPersistentHolderCreateRequest(
                modelPath = "/models/gemma.task",
                nativeLibraryDir = "/native",
                cacheDir = "/cache",
                maxTokens = 512,
            ),
        )
        assertEquals("not_exposed", result.status)
        assertEquals("needs_native_jni_support", result.reason)
        assertEquals("unavailable", result.holderId)
        val text = formatNpuPersistentHolderApiProbeSummary(result.diagnostics)

        val textFields = DiagnosticFields.parse(text)
        textFields.assertValue("session_api_supported_for_npu", "false")
        textFields.assertValue("session_api_block_reason", "session_api_logits_output_not_supported_on_npu_backend")
        textFields.assertValue("standard_route_adapter_decode_success_known", "true")
        textFields.assertValue("standard_route_backend_evidence", "QNN_HTP_V79_FastRPC_native_diag")
        textFields.assertValue("engine_lifecycle_visibility", "partial")
        textFields.assertValue("required_native_api", "create_holder,run_holder_once,close_holder,get_holder_diagnostics")
        textFields.assertValue("recommended_next_step", "implement_dev_only_native_holder_api")
    }

    @Test
    fun `unavailable holder operations preserve their typed API and report failure`() {
        val api: NpuPersistentHolderApi = NotExposedNpuPersistentHolderApi
        val holderId = "unavailable-holder"
        val run = api.runOnce(NpuPersistentHolderRunRequest(holderId, "test", 32))
        val close = api.closeHolder(NpuPersistentHolderCloseRequest(holderId, "test"))
        listOf(run, close).forEach { result ->
            assertEquals(holderId, result.holderId)
            assertEquals("not_exposed", result.status)
            assertEquals("needs_native_jni_support", result.reason)
            assertEquals(false, result.diagnostics.holderApiAvailable)
        }
        val diagnostics: NpuPersistentHolderApiDiagnostics = api.getDiagnostics(holderId)
        assertEquals(false, diagnostics.holderApiAvailable)
        assertEquals(false, diagnostics.holderDiagnosticsSupported)
    }

    @Test
    fun `holder summary reports available capabilities accurately and rejects missing success keys`() {
        val text = formatNpuPersistentHolderApiProbeSummary(
            NpuPersistentHolderApiDiagnostics(
                holderApiAvailable = true,
                holderCreateSupported = true,
                holderRunSupported = true,
                holderCloseSupported = true,
                holderDiagnosticsSupported = true,
            ),
        )
        val fields = DiagnosticFields.parse(text)
        fields.assertValue("holder_api_available", "true")
        fields.assertValue("holder_create_supported", "true")
        fields.assertValue("holder_run_supported", "true")
        fields.assertValue("holder_close_supported", "true")
        fields.assertValue("holder_diagnostics_supported", "true")

        val missing = text.lineSequence().filterNot { it.startsWith("holder_run_supported=") }.joinToString("\n")
        val incorrect = text.replace("\nholder_run_supported=true", "\nholder_run_supported=false")
        for (invalid in listOf(missing, incorrect)) {
            assertThrows(AssertionError::class.java) {
                DiagnosticFields.parse(invalid).assertValue("holder_run_supported", "true")
            }
        }
    }
}
