package io.github.ninbyo02.lami.assistant

import org.junit.Assert.*
import org.junit.Test

class AssistantPackagePolicyTest {
    @Test fun combinedDeliveryAndExistingProbeAreEligible() {
        assertTrue(AssistantPackagePolicy.enabled("io.github.ninbyo02.lami.voiceintegrationtrial", true))
        assertTrue(AssistantPackagePolicy.enabled("io.github.ninbyo02.lami.assistantprobe", true))
    }

    @Test fun otherDiagnosticPackagesStayExcluded() {
        for (name in listOf("other.voiceintegrationtrial",
                "io.github.ninbyo02.lami.pcmhybridfixedprobe", "io.github.ninbyo02.lami.npuvalidation")) {
            assertFalse(name, AssistantPackagePolicy.enabled(name, true))
        }
    }

    @Test fun ordinaryPackageSupportsIntegratedAssistantInDebugAndRelease() {
        assertTrue(AssistantPackagePolicy.enabled("io.github.ninbyo02.lami", true))
        assertTrue(AssistantPackagePolicy.enabled("io.github.ninbyo02.lami", false))
    }

    @Test fun releaseBuildCannotEnableHeadsetExperiment() {
        assertFalse(AssistantPackagePolicy.enabled("io.github.ninbyo02.lami.voiceintegrationtrial", false))
        assertFalse(AssistantPackagePolicy.enabled("io.github.ninbyo02.lami.assistantprobe", false))
    }
}
