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
        val debugSources = text.substringAfter("maybeCreate(\"standardDebug\").apply {")
            .substringBefore("maybeCreate(\"standardRelease\").apply {")
        val releaseSources = text.substringAfter("maybeCreate(\"standardRelease\").apply {")
            .substringBefore("getByName(\"debug\")")
        val debugRuntimeOption = text.substringAfter("val standardDebugQairtEnabled =")
            .substringBefore("val standardQairtDebugJni")
        val releaseRuntimeOption = text.substringAfter("val standardNpuRuntimeEnabled =")
            .substringBefore("val standardQairtSdk")

        assertTrue(text.contains("val standardQairtDebugJni = layout.buildDirectory.dir(\"generated/standardQairt250DebugJniLibs\")"))
        assertTrue(text.contains("val standardQairtReleaseJni = layout.buildDirectory.dir(\"generated/standardQairt250ReleaseJniLibs\")"))
        assertTrue(debugSources.contains("if (standardDebugQairtEnabled) jniLibs.srcDir(standardQairtDebugJni)"))
        assertTrue(releaseSources.contains("if (standardNpuRuntimeEnabled.get())"))
        assertTrue(releaseSources.contains("jniLibs.srcDir(standardQairtReleaseJni)"))
        assertFalse(debugSources.contains("customBuildExperimentDebug"))
        assertFalse(releaseSources.contains("customBuildExperimentDebug"))

        assertTrue(debugRuntimeOption.contains("!providers.gradleProperty(\"lami.allowMissingQairt244Jni\")"))
        assertTrue(debugRuntimeOption.contains("||\n    standardQairtNativeInputs.get().resolve(\"SHA256SUMS\").isFile"))
        assertTrue(releaseRuntimeOption.contains(".orElse(false)"))
    }
}
