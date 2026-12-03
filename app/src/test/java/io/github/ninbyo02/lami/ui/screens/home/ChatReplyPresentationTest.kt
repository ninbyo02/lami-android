package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatReplyPresentationTest {
    @Test fun firstTextIsObservedWithoutAnySpeechReadinessSignal() {
        val presentation = ChatReplyPresentation()
        presentation.track(42)
        assertTrue(presentation.markFirstPresentation(42))
        assertFalse(presentation.markFirstPresentation(42))
    }

    @Test fun lateCallbacksCannotMarkAnotherReplyAsPresented() {
        val presentation = ChatReplyPresentation()
        presentation.track(42)
        presentation.track(43)
        assertFalse(presentation.markFirstPresentation(42))
        assertTrue(presentation.markFirstPresentation(43))
        assertFalse(presentation.markFirstPresentation(43))
    }
}
