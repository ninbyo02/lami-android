package io.github.ninbyo02.lami.ui.screens.home

import android.content.pm.ApplicationInfo
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.BuildConfig
import io.github.ninbyo02.lami.local.QnnDelegateProbe
import io.github.ninbyo02.lami.ui.model.InferenceStats
import io.github.ninbyo02.lami.ui.screens.settings.InferenceStatsDisplayMode
import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test

class DiagnosticPrivacyReleaseInstrumentedTest {
    @Test
    fun releaseProbeReportsStatusWithoutWritingDevelopmentFiles() {
        assumeFalse(BuildConfig.DEBUG)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("release", BuildConfig.BUILD_TYPE)
        assertEquals(0, context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE)

        val model = File.createTempFile("PRIVATE_2949_", ".litertlm", context.cacheDir)
        try {
            model.writeBytes(byteArrayOf(1, 2, 3, 4))
            val qnn = QnnDelegateProbe.probe(context)
            val libraryDir = context.applicationInfo.nativeLibraryDir
            assertEquals(!libraryDir.isNullOrBlank(), qnn.nativeLibraryDirConfigured)
            if (!libraryDir.isNullOrBlank()) {
                assertFalse(qnn.logLines().any { it.contains(libraryDir) })
            }
            val snapshot = AcceleratorProbe.captureSnapshot(
                context = context,
                forceRefresh = true,
                engineInitializeDryRunOptIn = true,
                engineInitializeDryRunModelPath = model.absolutePath,
            )
            assertEquals("not-debug", snapshot.engineInitializeDryRunSkipReason)
            assertEquals(true, snapshot.engineInitializeDryRunModelFileExists)
            assertEquals(4L, snapshot.engineInitializeDryRunModelFileLength)
            assertEquals(false, snapshot.engineInitializeDryRunDiagnosticFileEnabled)
            assertFalse(snapshot.toString().contains(model.absolutePath))
            listOf(
                "npu_engine_initialize_dry_run.txt",
                "npu_engine_initialize_last_stage.txt",
                "npu_engine_initialize_crash_marker.txt",
            ).forEach { assertFalse(it, File(context.filesDir, it).exists()) }
        } finally {
            model.delete()
        }
    }

    @Test
    fun releaseDiagnosticCopyKeepsClassAndTimingWithoutPrivateText() {
        assumeFalse(BuildConfig.DEBUG)
        val path = "/data/user/0/example/files/PRIVATE_2949_FILE"
        val failureSummary = buildLocalInferenceFailureCompactDiagnosticsText(
            LocalInferenceFailureCompactInput(
                inputPrompt = "",
                preferredBackendSetting = PreferredBackendDryRunSetting.GPU,
                failureExceptionClass = "IllegalStateException",
                failureExceptionMessage = "PRIVATE_2949_EXCEPTION",
                modelFile = path,
            ),
        )
        assertTrue(failureSummary.contains("failure_exception_class=IllegalStateException"))
        assertFalse(failureSummary.contains("PRIVATE_2949"))

        val text = buildInferenceStatsFullCopyText(
            stats = InferenceStats(
                modelName = "Local model at $path", timeToFirstTokenMs = 420,
                localSourceSummary = failureSummary, notes = "PRIVATE_2949_NOTE",
            ),
            displayMode = InferenceStatsDisplayMode.DEVELOPER,
            sections = emptyList(),
            detailSections = emptyList(),
        )
        assertTrue(text.contains("420 ms"))
        assertFalse(text.contains("PRIVATE_2949"))
    }
}
