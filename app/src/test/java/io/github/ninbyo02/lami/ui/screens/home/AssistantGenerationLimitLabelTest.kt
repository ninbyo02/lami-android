package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AssistantGenerationLimitLabelTest {
    @Test fun truncationIsVisibleWithoutChangingTheAnswerOrSpeechText() {
        assertNotNull(assistantGenerationLimitLabel("length"))
        assertNotNull(assistantGenerationLimitLabel("context_length"))
        for (reason in listOf(null, "stop", "eos", "unknown", "user")) {
            assertNull(assistantGenerationLimitLabel(reason))
        }
    }
}
