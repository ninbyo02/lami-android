package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.ui.components.InferenceTarget
import org.junit.Assert.*
import org.junit.Test

class LiveConversationAvailabilityTest {
    @Test fun localTextOnlyModelsCanStartWithoutImageCapability() {
        assertTrue(liveConversationAvailable(InferenceTarget.LOCAL, InferenceTarget.LOCAL, true, true, false))
    }
    @Test fun serverTextModelsCanStartWithoutALocalModel() {
        assertTrue(liveConversationAvailable(InferenceTarget.SERVER, InferenceTarget.SERVER, true, false, true))
    }
    @Test fun changingDestinationsOrMissingModelsCannotStartATurn() {
        assertFalse(liveConversationAvailable(InferenceTarget.SERVER, InferenceTarget.LOCAL, true, true, true))
        assertFalse(liveConversationAvailable(InferenceTarget.LOCAL, InferenceTarget.LOCAL, false, true, true))
        assertFalse(liveConversationAvailable(InferenceTarget.SERVER, InferenceTarget.SERVER, true, true, false))
    }
}
