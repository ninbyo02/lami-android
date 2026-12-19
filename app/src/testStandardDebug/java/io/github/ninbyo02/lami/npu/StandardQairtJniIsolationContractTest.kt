package io.github.ninbyo02.lami.npu

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StandardQairtJniIsolationContractTest {
    @Test
    fun `standard debug and release use isolated QAIRT inputs`() {
        val buildFile = sequenceOf(
            File("app/build.gradle.kts"),
            File("build.gradle.kts"),
        ).firstOrNull { candidate ->
            candidate.isFile && candidate.readText().contains("val standardQairtDebugJni")
        } ?: error("could not locate the Standard QAIRT configuration in app/build.gradle.kts")
        val text = buildFile.readText()
        val releaseSources = text.substringAfter("maybeCreate(\"standardRelease\").apply {")
            .substringBefore("getByName(\"debug\")")
        val runtimeSources = text.substringAfter("androidComponents.onVariants(androidComponents.selector().withFlavor(\"dispatchExperiment\" to \"standard\")) { variant ->")
            .substringBefore("if (ozaki2HtpContext != null)")
        val debugRuntimeOption = text.substringAfter("val standardDebugQairtEnabled =")
            .substringBefore("val standardQairtDebugJni")
        val releaseRuntimeOption = text.substringAfter("val standardNpuRuntimeEnabled =")
            .substringBefore("val standardQairtSdk")

        assertTrue(text.contains("val standardQairtDebugJni = layout.buildDirectory.dir(\"generated/standardQairt250DebugJniLibs\")"))
        assertTrue(text.contains("val standardQairtReleaseJni = layout.buildDirectory.dir(\"generated/standardQairt250ReleaseJniLibs\")"))
        assertTrue(releaseSources.contains("if (standardNpuRuntimeEnabled.get())"))
        assertTrue(runtimeSources.contains("\"debug\" -> standardDebugQairtEnabled"))
        assertTrue(runtimeSources.contains("\"release\" -> standardNpuRuntimeEnabled.get()"))
        assertTrue(runtimeSources.contains("if (!enabled) return@onVariants"))
        assertTrue(runtimeSources.contains("if (variant.buildType == \"debug\") standardQairtDebugJni else standardQairtReleaseJni"))
        assertTrue(runtimeSources.contains("libraries.set(output)"))
        assertTrue(runtimeSources.contains("variant.sources.jniLibs?.addGeneratedSourceDirectory(stageRuntime, StageStandardQairt::libraries)"))
        assertFalse(runtimeSources.contains("customBuildExperimentDebug"))
        assertFalse(releaseSources.contains("customBuildExperimentDebug"))

        assertTrue(debugRuntimeOption.contains("!providers.gradleProperty(\"lami.allowMissingQairt244Jni\")"))
        assertTrue(debugRuntimeOption.contains("||\n    standardQairtNativeInputs.get().resolve(\"SHA256SUMS\").isFile"))
        assertTrue(releaseRuntimeOption.contains(".orElse(false)"))
    }
}
