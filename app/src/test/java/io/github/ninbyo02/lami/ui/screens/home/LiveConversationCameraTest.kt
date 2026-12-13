package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.*
import org.junit.Test

class LiveConversationCameraTest {
    private val frame = ChatLiveCameraFrame(byteArrayOf(1), 1_000)
    @Test fun audioOnlyIsTheInitialStateAndHasNoFrames() {
        val camera = LiveConversationCamera()
        assertFalse(camera.enabled); assertFalse(camera.ready)
        camera.offer(frame, camera.epoch)
        assertTrue(camera.frames(0, 1_000).isEmpty())
    }
    @Test fun offPurgesFramesAndRejectsAQueuedEncoderCallback() {
        val camera = LiveConversationCamera(); camera.request(true)
        val old = camera.epoch
        camera.offer(frame, old); assertTrue(camera.ready)
        camera.request(false); camera.offer(frame.copy(elapsedRealtimeMs = 2_000), old)
        assertFalse(camera.ready); assertTrue(camera.frames(0, 2_000).isEmpty())
        assertTrue(camera.buffer.snapshot(2_000).isEmpty())
    }
    @Test fun repeatedOffCannotToggleTheCameraBackOn() {
        val camera = LiveConversationCamera(); camera.request(true); camera.request(false)
        val epoch = camera.epoch
        camera.request(false)
        assertFalse(camera.enabled); assertEquals(epoch, camera.epoch)
    }
    @Test fun restartingCannotReuseFramesOrFailuresFromTheOldBinding() {
        val camera = LiveConversationCamera(); camera.request(true)
        val old = camera.epoch; camera.offer(frame, old)
        camera.request(false); camera.request(true)
        camera.fail("old failure", old); camera.offer(frame, old); camera.clearFrames(old)
        assertNull(camera.error); assertFalse(camera.ready)
        camera.offer(frame.copy(elapsedRealtimeMs = 2_000), camera.epoch)
        camera.clearFrames(old)
        assertTrue(camera.ready); assertEquals(1, camera.frames(0, 2_000).size)
    }
    @Test fun aCameraFailureDiscardsStaleImagesAndCanBeRetried() {
        val camera = LiveConversationCamera(); camera.request(true)
        camera.offer(frame, camera.epoch); camera.fail("unavailable", camera.epoch)
        assertFalse(camera.ready); assertTrue(camera.frames(0, 1_000).isEmpty())
        val old = camera.epoch; camera.request(true)
        assertTrue(camera.epoch > old); assertNull(camera.error)
    }
    @Test fun invalidFramesCannotMarkTheCameraAsReady() {
        val camera = LiveConversationCamera(); camera.request(true)
        camera.offer(frame.copy(jpeg = byteArrayOf()), camera.epoch)
        assertFalse(camera.ready)
    }
    @Test fun ambiguousVisualRequestsDoNotEnableTheCameraAndConfirmationExpires() {
        val camera = LiveConversationCamera(); camera.ask(1_000)
        assertFalse(camera.enabled); assertEquals(true, camera.confirmation("はい", 2_000))
        assertEquals(false, camera.confirmation("いいえ", 2_000))
        assertNull(camera.confirmation("はい", 16_001))
    }
    @Test fun endingTheSessionRevokesItsCameraAndConfirmation() {
        val camera = LiveConversationCamera(); camera.request(true)
        val old = camera.epoch; camera.ask(1_000); camera.close()
        camera.offer(frame, old)
        assertFalse(camera.enabled); assertFalse(camera.ready); assertNull(camera.notice)
        assertNull(camera.confirmation("はい", 1_001))
    }
    @Test fun aVisualQuestionIsAnAppControlOnlyWhenCameraIsOff() {
        val camera = LiveConversationCamera()
        assertTrue(camera.acceptsControl("これ何？", 0))
        camera.request(true)
        assertFalse(camera.acceptsControl("これ何？", 0))
        assertTrue(camera.acceptsControl("カメラを切って", 0))
    }
}
