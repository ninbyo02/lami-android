package io.github.ninbyo02.lami.assistant

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordMicrophoneOwnershipTest {
    @Test fun interactiveCaptureAnnouncesItsRequestBeforeStandbyReleasesTheMicrophone() = runTest {
        val owner = Any()
        WakeWordStandby.microphone.lock(owner)
        val capture = async { WakeWordStandby.acquireInteractiveMicrophone() }
        try {
            runCurrent()
            assertEquals(1, WakeWordStandby.interactiveMicrophoneUsers.value)
            assertFalse(capture.isCompleted)
        } finally {
            WakeWordStandby.microphone.unlock(owner)
        }
        capture.await().use {
            assertTrue(WakeWordStandby.microphone.isLocked)
            assertEquals(1, WakeWordStandby.interactiveMicrophoneUsers.value)
        }
        assertFalse(WakeWordStandby.microphone.isLocked)
        assertEquals(0, WakeWordStandby.interactiveMicrophoneUsers.value)
    }

    @Test fun cancellingAWaitingMicrophoneRequestRestoresStandbyEligibility() = runTest {
        val owner = Any()
        WakeWordStandby.microphone.lock(owner)
        try {
            val capture = async { WakeWordStandby.acquireInteractiveMicrophone() }
            runCurrent()
            assertEquals(1, WakeWordStandby.interactiveMicrophoneUsers.value)
            capture.cancelAndJoin()
            assertEquals(0, WakeWordStandby.interactiveMicrophoneUsers.value)
        } finally {
            WakeWordStandby.microphone.unlock(owner)
        }
    }

    @Test fun overlappingPlaybackKeepsStandbyPausedUntilTheLastTrackReleases() {
        val first = WakeWordStandby.pauseForPlayback()
        val second = WakeWordStandby.pauseForPlayback()
        try {
            first.close()
            first.close()
            assertEquals(1, WakeWordStandby.playbackUsers.value)
        } finally {
            first.close()
            second.close()
        }
        assertEquals(0, WakeWordStandby.playbackUsers.value)
    }

    @Test fun interactiveRouteWaitsUntilStandbyFinishesReleasingItsHeadset() = runTest {
        val opened = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val standby = async {
            WakeWordStandby.withStandbyCommunicationRoute {
                opened.complete(Unit)
                release.await()
            }
        }
        opened.await()
        val capture = async { WakeWordStandby.acquireInteractiveCommunicationRoute() }
        try {
            runCurrent()
            assertEquals(1, WakeWordStandby.interactiveMicrophoneUsers.value)
            assertFalse(capture.isCompleted)
        } finally {
            release.complete(Unit)
        }
        standby.await()
        capture.await().use { assertEquals(1, WakeWordStandby.interactiveMicrophoneUsers.value) }
        assertEquals(0, WakeWordStandby.interactiveMicrophoneUsers.value)
    }
}
