package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.tts.LiveConversationSpeech
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class LiveCameraNoticePlaybackTest {
    private class Voice : LiveConversationSpeech {
        override val isSpeaking = MutableStateFlow(false)
        override val offlineVoiceAvailable = MutableStateFlow<Boolean?>(true)
        val prepared = mutableListOf<String>()
        var prepare: suspend () -> FloatArray? = { floatArrayOf(0.1f) }
        var play: suspend () -> Unit = {}
        var plays = 0
        var stops = 0
        override fun speak(text: String) { error("Camera notices must not enter the reply queue") }
        override suspend fun prepareAnnouncement(text: String): FloatArray? {
            prepared += text
            return prepare()
        }
        override suspend fun playBackchannel(samples: FloatArray) { plays++; play() }
        override fun stop() { stops++ }
        override fun shutdown() = Unit
    }
    private fun cameraOn() = LiveConversationCamera().apply {
        request(true, announce = true); offer(ChatLiveCameraFrame(byteArrayOf(1), 100), epoch)
    }

    @Test fun hearingTheOppositeStatusDuringAnAnnouncementCannotStartAConversation() {
        for (spoken in listOf("オンです。", "オフです。")) {
            val policy = LiveConversationTurnTakingPolicy()
            policy.observe(false, true, true, liveCameraNoticeEchoText(spoken))
            for (heard in listOf("オンです", "オフです")) {
                assertEquals(LiveSpeechIntent.IGNORE, policy.decide(heard, true, false).intent)
            }
            assertEquals(LiveSpeechIntent.REQUEST, policy.decide("カメラをオフにして", true, false).intent)
        }
        assertNull(liveCameraNoticeEchoText(null))
    }

    @Test fun offAfterSlowOnPreparationCannotPlayTheOldConfirmation() = runBlocking {
        val camera = cameraOn(); val voice = Voice(); val ready = CompletableDeferred<FloatArray?>()
        voice.prepare = { ready.await() }
        val task = launch(start = CoroutineStart.UNDISPATCHED) {
            playLiveCameraNotice(camera, camera.notice!!, camera.epoch, voice)
        }
        camera.request(false)
        ready.complete(floatArrayOf(0.1f)); task.join()
        assertEquals(listOf("オンです。"), voice.prepared)
        assertEquals(0, voice.plays); assertEquals(0, voice.stops)
        assertFalse(camera.enabled); assertNull(camera.spokenNotice)
    }

    @Test fun losingThePreviewInvalidatesAnOnConfirmationThatIsStillBeingPrepared() = runBlocking {
        val camera = cameraOn(); val voice = Voice(); val ready = CompletableDeferred<FloatArray?>()
        voice.prepare = { ready.await() }
        val task = launch(start = CoroutineStart.UNDISPATCHED) {
            playLiveCameraNotice(camera, camera.notice!!, camera.epoch, voice)
        }
        camera.clearFrames(camera.epoch)
        ready.complete(floatArrayOf(0.1f)); task.join()
        assertEquals(0, voice.plays); assertFalse(camera.ready); assertNull(camera.noticeSpeech)
    }

    @Test fun aCameraFailureReplacesTheSuccessNotice() {
        val camera = cameraOn()
        camera.fail("カメラを利用できませんでした。", camera.epoch)
        assertFalse(camera.ready); assertEquals(camera.error, camera.notice)
        assertNull(camera.noticeSpeech)
    }

    @Test fun cancellingPreparationCannotLeaveSpeechQueued() = runBlocking {
        val camera = cameraOn(); val voice = Voice()
        voice.prepare = { awaitCancellation() }
        val task = launch(start = CoroutineStart.UNDISPATCHED) {
            playLiveCameraNotice(camera, camera.notice!!, camera.epoch, voice)
        }
        camera.request(false); task.cancelAndJoin()
        assertEquals(0, voice.plays); assertEquals(0, voice.stops); assertNull(camera.spokenNotice)
    }

    @Test fun switchingOffCancelsOnlyTheOwnedNoticeAndClearsEchoStateAfterRelease() = runBlocking {
        val camera = cameraOn(); val voice = Voice(); var releases = 0
        voice.play = { try { awaitCancellation() } finally { releases++ } }
        val task = launch(start = CoroutineStart.UNDISPATCHED) {
            playLiveCameraNotice(camera, camera.notice!!, camera.epoch, voice)
        }
        assertEquals("オンです。", camera.spokenNotice)
        camera.request(false); task.cancelAndJoin()
        assertEquals(1, releases); assertNull(camera.spokenNotice)
        assertEquals(0, voice.stops); assertFalse(camera.enabled)
    }

    @Test fun cleanupOfAnOldNoticeCannotClearItsReplacement() {
        val camera = cameraOn()
        val old = camera.beginNoticeSpeech(camera.notice!!, camera.epoch, "オンです。")!!
        camera.request(false, announce = true)
        val current = camera.beginNoticeSpeech(camera.notice!!, camera.epoch, "オフです。")!!
        camera.endNoticeSpeech(old); assertEquals("オフです。", camera.spokenNotice)
        camera.endNoticeSpeech(current); assertNull(camera.spokenNotice)
    }

    @Test fun offAnnouncementUsesTheCurrentStateAndPreparationHasNoSuccessAnnouncement() = runBlocking {
        val camera = LiveConversationCamera(); val voice = Voice()
        camera.request(true, announce = true)
        playLiveCameraNotice(camera, camera.notice!!, camera.epoch, voice)
        assertTrue(voice.prepared.isEmpty())
        camera.request(false, announce = true)
        playLiveCameraNotice(camera, camera.notice!!, camera.epoch, voice)
        assertEquals(listOf("オフです。"), voice.prepared)
        assertEquals(1, voice.plays); assertNull(camera.spokenNotice)
    }

    @Test fun unavailableStatusAudioDoesNotBreakTheCameraOrLeaveAnEchoOwner() = runBlocking {
        val camera = cameraOn(); val voice = Voice()
        voice.prepare = { throw IllegalStateException("Unavailable") }
        playLiveCameraNotice(camera, camera.notice!!, camera.epoch, voice)
        camera.request(true, announce = true)
        voice.prepare = { floatArrayOf(0.1f) }; voice.play = { throw IllegalStateException("Output failed") }
        playLiveCameraNotice(camera, camera.notice!!, camera.epoch, voice)
        assertTrue(camera.enabled); assertTrue(camera.ready); assertNull(camera.spokenNotice)
    }

    @Test fun manualSwitchesAndPreviewRecoveryAreSilent() = runBlocking {
        val camera = LiveConversationCamera(); val voice = Voice()
        repeat(5) {
            camera.request(true); camera.offer(ChatLiveCameraFrame(byteArrayOf(1), 100), camera.epoch)
            playLiveCameraNotice(camera, camera.notice!!, camera.epoch, voice)
            camera.clearFrames(camera.epoch)
            camera.offer(ChatLiveCameraFrame(byteArrayOf(1), 200), camera.epoch)
            playLiveCameraNotice(camera, camera.notice!!, camera.epoch, voice)
            camera.request(false)
            playLiveCameraNotice(camera, camera.notice!!, camera.epoch, voice)
        }
        assertTrue(voice.prepared.isEmpty()); assertEquals(0, voice.plays)
    }

    @Test fun voiceNoticeIsConsumedByTheSessionEvenIfTheViewIsRecreated() = runBlocking {
        val camera = cameraOn(); val voice = Voice()
        repeat(5) { playLiveCameraNotice(camera, camera.notice!!, camera.epoch, voice) }
        assertEquals(listOf("オンです。"), voice.prepared); assertEquals(1, voice.plays)
        camera.clearFrames(camera.epoch)
        camera.offer(ChatLiveCameraFrame(byteArrayOf(1), 200), camera.epoch)
        playLiveCameraNotice(camera, camera.notice!!, camera.epoch, voice)
        assertEquals(1, voice.plays)
    }

    @Test fun busyOrUnavailableNoticesAreDroppedInsteadOfSpeakingAfterTheAnswer() = runBlocking {
        val camera = cameraOn(); val voice = Voice()
        camera.discardNoticeSpeech(camera.noticeSpeechRevision)
        playLiveCameraNotice(camera, camera.notice!!, camera.epoch, voice)
        assertTrue(voice.prepared.isEmpty())
        camera.request(false)
        camera.request(true, announce = true)
        camera.discardNoticeSpeech(camera.noticeSpeechRevision)
        camera.offer(ChatLiveCameraFrame(byteArrayOf(1), 200), camera.epoch)
        playLiveCameraNotice(camera, camera.notice!!, camera.epoch, voice)
        assertTrue("A pending camera start must not speak after an intervening answer", voice.prepared.isEmpty())
    }

    @Test fun aSlowCameraOrSlowSynthesisCannotDeliverAnExpiredNotice() = runBlocking {
        var now = 0L
        val camera = LiveConversationCamera { now }; val voice = Voice()
        camera.request(true, announce = true); now = 5_001
        camera.offer(ChatLiveCameraFrame(byteArrayOf(1), 100), camera.epoch)
        playLiveCameraNotice(camera, camera.notice!!, camera.epoch, voice)
        assertTrue(voice.prepared.isEmpty())
        camera.request(false, announce = true)
        voice.prepare = { now += 5_001; floatArrayOf(0.1f) }
        playLiveCameraNotice(camera, camera.notice!!, camera.epoch, voice)
        assertEquals(listOf("オフです。"), voice.prepared); assertEquals(0, voice.plays)
    }

    @Test fun failureSpeaksOnlyForAnUnfinishedVoiceRequest() = runBlocking {
        val camera = LiveConversationCamera(); val voice = Voice()
        voice.play = { assertEquals("使えません。", camera.spokenNotice) }
        camera.request(true, announce = true); camera.fail("起動できません。", camera.epoch)
        playLiveCameraNotice(camera, camera.notice!!, camera.epoch, voice)
        camera.fail("起動できません。", camera.epoch)
        playLiveCameraNotice(camera, camera.notice!!, camera.epoch, voice)
        assertEquals(listOf("使えません。"), voice.prepared)
        assertEquals(1, voice.plays)
        assertNull(camera.spokenNotice)
    }
}
