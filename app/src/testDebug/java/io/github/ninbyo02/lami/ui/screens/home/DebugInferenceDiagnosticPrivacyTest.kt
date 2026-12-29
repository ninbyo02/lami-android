package io.github.ninbyo02.lami.ui.screens.home

import android.app.Application
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import io.github.ninbyo02.lami.ui.model.InferenceStats
import io.github.ninbyo02.lami.ui.screens.settings.InferenceStatsDisplayMode
import io.github.ninbyo02.lami.util.DebugTraceFile
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DebugInferenceDiagnosticPrivacyTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val trace = File(context.filesDir, "debug/local_reflection_trace.log")
    private val previousTrace = File(context.filesDir, "debug/local_reflection_trace.log.1")

    @After
    fun disableDiagnostics() {
        DebugTraceFile.setEnabled(context, false)
    }

    @Test
    fun `trace capture is opt in and disabling clears current rotated and legacy files`() {
        assertNull(DebugTraceFile.session.value)
        DebugTraceFile.append(context, "private prompt before opt-in")
        assertFalse(trace.exists())

        val legacyTrace = File(context.filesDir, "local_reflection_trace.log")
        legacyTrace.writeText("old debug trace")
        DebugTraceFile.clearIfDisabled(context)
        assertFalse(legacyTrace.exists())
        assertTrue(DebugTraceFile.setEnabled(context, true))
        val session = requireNotNull(DebugTraceFile.session.value)
        assertFalse(legacyTrace.exists())
        DebugTraceFile.append(context, "a".repeat(600_000), session)
        DebugTraceFile.append(context, "b".repeat(600_000), session)
        assertEquals(600_001L, trace.length())
        assertEquals(600_001L, previousTrace.length())

        val experimentDump = File(context.filesDir, "qairt244_standard_hidden_display_diagnostics.txt")
        experimentDump.writeText("private experimental result")
        assertTrue(DebugTraceFile.setEnabled(context, false))
        assertNull(DebugTraceFile.session.value)
        assertFalse(trace.exists())
        assertFalse(previousTrace.exists())
        assertFalse(experimentDump.exists())
        DebugTraceFile.append(context, "callback after disable", session)
        assertFalse(trace.exists())

        assertTrue(DebugTraceFile.setEnabled(context, true))
        DebugTraceFile.append(context, "callback from the previous session", session)
        assertFalse(trace.exists())
        DebugTraceFile.append(context, "new session")
        assertEquals("new session\n", trace.readText())
    }

    @Test
    fun `startup and opt-out remove legacy native conversation files`() {
        val external = requireNotNull(context.getExternalFilesDir(null))
        val persistentNames = listOf(
            "qairt244_persistent_custom_jni_probe_result.txt",
            "qairt244_persistent_custom_jni_probe_diag.txt",
        )
        val legacyFiles = listOf(context.filesDir, external).flatMap { root ->
            persistentNames.map(root::resolve)
        } + listOf(
            context.filesDir.resolve("qairt244_short_multitoken_smoke_result.txt"),
            context.filesDir.resolve("qairt244_native_diag.txt"),
        )
        val telemetry = context.filesDir.resolve("npu_kotlin_conversation_generation_telemetry.txt")
        telemetry.writeText("language_backend=NPU")

        legacyFiles.forEach { it.writeText("legacy conversation") }
        DebugTraceFile.clearIfDisabled(context)
        assertTrue(legacyFiles.none(File::exists))

        assertTrue(DebugTraceFile.setEnabled(context, true))
        legacyFiles.forEach { it.writeText("legacy conversation") }
        assertTrue(DebugTraceFile.setEnabled(context, false))
        assertTrue(legacyFiles.none(File::exists))
        assertEquals("language_backend=NPU", telemetry.readText())
    }

    @Test
    fun `first use clears native scratch left by a previous process`() {
        val processName = Application.getProcessName() ?: context.packageName
        val scratchRoot = File(context.cacheDir, "native-inference-$processName").apply { mkdirs() }
        File(scratchRoot, "previous-run/diag.txt").apply {
            parentFile?.mkdirs()
            writeText("interrupted native diagnostic")
        }
        assertEquals(scratchRoot, prepareNativeInferenceScratch(context))
        assertTrue(scratchRoot.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `full diagnostic copy requires the current session and marks the clipboard sensitive`() {
        val clipboard = requireNotNull(context.getSystemService(ClipboardManager::class.java))
        clipboard.setPrimaryClip(ClipData.newPlainText("original", "keep me"))
        copyDeveloperInferenceDiagnostics(context, null, "diagnostics") {
            error("Disabled diagnostics should not build a clipboard payload")
        }
        assertEquals("keep me", clipboard.primaryClip?.getItemAt(0)?.text?.toString())

        assertTrue(DebugTraceFile.setEnabled(context, true))
        val session = requireNotNull(DebugTraceFile.session.value)
        val sanitizedOutput = "opted-in output\nmodel_path=unavailable\nfailure_exception_message=unavailable"
        copyDeveloperInferenceDiagnostics(context, session, "diagnostics") {
            "opted-in output\nmodel_path=/data/local/private-model\nfailure_exception_message=private detail"
        }
        assertEquals(sanitizedOutput, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)

        copyDeveloperInferenceDiagnostics(context, session, "diagnostics") {
            assertTrue(DebugTraceFile.setEnabled(context, false))
            "disabled while preparing the copy"
        }
        assertEquals(sanitizedOutput, clipboard.primaryClip?.getItemAt(0)?.text?.toString())

        assertTrue(DebugTraceFile.setEnabled(context, true))
        copyDeveloperInferenceDiagnostics(context, session, "diagnostics") {
            error("A revoked session should not build a clipboard payload")
        }
        assertEquals(sanitizedOutput, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
    }

    @Test
    fun `ordinary stats copy excludes historical diagnostics and the custom JNI dump while opted in`() {
        assertTrue(DebugTraceFile.setEnabled(context, true))
        val marker = "PRIVATE_DEBUG_2941"
        val oldDetails = listOf(InferenceStatsSectionUi("old", listOf(InferenceStatItemUi("input", marker))))
        val probeState = NpuS1PersistentCustomJniProbeState(
            finalPromptTailPreview = marker,
            records = listOf(NpuS1PersistentCustomJniRunRecord(1, "success", "success", rawOutput = marker)),
        )
        val stats = InferenceStats(notes = marker, localSourceSummary = "raw_output=$marker", inputTokens = 12)
        val copy = buildInferenceStatsFullCopyText(
            stats = stats,
            displayMode = InferenceStatsDisplayMode.DEVELOPER,
            sections = oldDetails,
            detailSections = oldDetails,
            npuS1PersistentCustomJniState = probeState,
            includeDeveloperDetails = false,
        )
        assertTrue(copy.contains("推論統計"))
        assertFalse(copy.contains(marker))
        assertFalse(copy.contains("raw_output="))
        assertTrue(formatNpuS1PersistentCustomJniDiagnosticsForDev(probeState).contains(marker))
    }

    @Test
    fun `NPU runtime history purges old prompt fields and retains routing evidence`() {
        val prefs = context.getSharedPreferences("npu_s1_normal_chat_history", Context.MODE_PRIVATE)
        val oldPromptKeys = listOf(
            "last_npu_s1_prompt",
            "last_npu_s1_final_prompt_tail",
            "last_successful_npu_s1_prompt",
            "last_failed_npu_s1_prompt",
            "last_npu_s1_exception_message",
        )
        val marker = "private conversation in legacy history"
        val editor = prefs.edit().putString("last_npu_s1_reason", marker)
            .putString("last_npu_s1_model_path", "/models/local.litertlm")
            .putInt("successful_request_count", 3)
        oldPromptKeys.forEach { editor.putString(it, marker) }
        editor.apply()

        NpuStandardRouteS1AppHistory.clearLegacyConversationFields(context)
        NpuStandardRouteS1AppHistory.recordStarted(context, "/models/local.litertlm")
        NpuStandardRouteS1AppHistory.recordException(context, IllegalStateException(marker))

        assertTrue(oldPromptKeys.none(prefs::contains))
        assertEquals(3, prefs.getInt("successful_request_count", 0))
        assertTrue(NpuStandardRouteS1AppHistory.runtimeEvidence(context, "/models/local.litertlm").npuSupported)
        assertFalse(NpuStandardRouteS1AppHistory.formatForDev(context).contains(marker))
    }
}
