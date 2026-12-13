package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.*
import org.junit.Test

class LiveConversationAvatarPhaseTest {
    private fun phase(
        enabled: Boolean = true,
        foreground: Boolean = true,
        microphoneGranted: Boolean = true,
        recognitionFailed: Boolean = false,
        speaking: Boolean = false,
        responding: Boolean = false,
        turnFailed: Boolean = false,
        cameraPreparing: Boolean = false,
        cameraFailed: Boolean = false,
        routeReady: Boolean = true,
        routeFailed: Boolean = false,
        capture: LiveSpeechCapturePhase = LiveSpeechCapturePhase.WAITING,
    ) = liveConversationAvatarPhase(enabled, foreground, microphoneGranted, recognitionFailed, speaking,
        responding, turnFailed, cameraPreparing, cameraFailed, routeReady, routeFailed, capture)

    @Test fun aDisabledOrBackgroundConversationCannotLookAsIfItIsListeningOrSpeaking() {
        assertEquals(LiveConversationAvatarPhase.PAUSED, phase(enabled = false, speaking = true))
        assertEquals(LiveConversationAvatarPhase.PAUSED, phase(foreground = false, responding = true))
    }

    @Test fun microphoneAndRecognitionFailuresAreVisibleEvenDuringAReply() {
        assertEquals(LiveConversationAvatarPhase.ERROR, phase(microphoneGranted = false, responding = true))
        assertEquals(LiveConversationAvatarPhase.ERROR, phase(recognitionFailed = true, speaking = true))
    }

    @Test fun playbackHasPriorityOverGenerationButDoesNotFollowAnOldError() {
        assertEquals(LiveConversationAvatarPhase.SPEAKING, phase(speaking = true, responding = true, turnFailed = true))
        assertEquals(LiveConversationAvatarPhase.THINKING, phase(responding = true, turnFailed = true))
        assertEquals(LiveConversationAvatarPhase.ERROR, phase(turnFailed = true))
    }

    @Test fun cameraAndRouteFailuresAreDistinctFromPreparation() {
        assertEquals(LiveConversationAvatarPhase.PREPARING, phase(cameraPreparing = true))
        assertEquals(LiveConversationAvatarPhase.PREPARING, phase(routeReady = false))
        assertEquals(LiveConversationAvatarPhase.ERROR, phase(cameraPreparing = true, cameraFailed = true))
        assertEquals(LiveConversationAvatarPhase.ERROR, phase(routeReady = false, routeFailed = true))
    }

    @Test fun actualCaptureStagesAreNotTreatedAsAnswerGeneration() {
        assertEquals(LiveConversationAvatarPhase.WAITING, phase())
        assertEquals(LiveConversationAvatarPhase.HEARING, phase(capture = LiveSpeechCapturePhase.HEARING))
        assertEquals(LiveConversationAvatarPhase.TRANSCRIBING, phase(capture = LiveSpeechCapturePhase.TRANSCRIBING))
    }

    @Test fun processingAndPlaybackCannotKeepAnOldNodOrItsCaption() {
        assertTrue(phase().acceptsBackchannel)
        assertTrue(phase(capture = LiveSpeechCapturePhase.HEARING).acceptsBackchannel)
        for (state in LiveConversationAvatarPhase.entries - setOf(LiveConversationAvatarPhase.WAITING, LiveConversationAvatarPhase.HEARING)) {
            assertFalse(state.name, state.acceptsBackchannel)
        }
    }
}
