package io.github.ninbyo02.lami.ui.screens.home

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class LiveConversationSpeechCaptureTest {
    private class Fixture(enableFollowUp: Boolean = false) : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val final = CompletableDeferred<ChatLiveSpeechResult>()
        lateinit var callbacks: ChatLiveSpeechCallbacks
        var reply = LiveSpeechReplyState(true, true, "京都なら嵐山がおすすめです。")
        var stops = 0
        var now = 100L
        val followUp = if (enableFollowUp) LiveConversationFollowUp({ now }) else null
        var echoReady = false
        var requireAddress = false
        var continuation: LiveSpeechContinuation? = null
        var cameraControls = false
        val phases = mutableListOf<LiveSpeechCapturePhase>()
        val frames = listOf(ChatLiveCameraFrame(byteArrayOf(1), 100))
        val backchannels = LiveConversationBackchannelController(scope, { now }, { null }, {}, {})
        val capture = LiveConversationSpeechCapture(
            recognition = ChatLiveSpeechRecognition { callbacks = it; final.await() },
            current = { reply }, interrupt = { stops++; reply = reply.copy(busy = false, speaking = false); true },
            framesAt = { _, _ -> frames }, backchannels = backchannels, backchannelEnabled = false,
            headset = { false }, requireAddress = { requireAddress }, clock = { now },
            status = { phases += it }, echoReady = { echoReady = it },
            continuation = { continuation },
            appControl = { cameraControls && (!requireAddress || liveSpeechHasAddress(it)) &&
                liveCameraVoiceCommand(it)?.enabled != null },
            followUp = followUp,
        )
        suspend fun begin(safe: Boolean = true) {
            callbacks.audioFeedback.onEchoCancellationReady(safe)
            callbacks.onSpeechStart()
        }
        fun finish(text: String) {
            callbacks.onPartialTranscript(text)
            now = maxOf(now, 500)
            callbacks.onSpeechEnd()
            final.complete(ChatLiveSpeechResult.Recognized(text))
        }
        override fun close() { backchannels.close(); scope.cancel() }
    }

    @Test fun addressedCameraControlsBypassPartialInterruptionAndKeepTheirFinalText() = runBlocking {
        val f = Fixture(); f.cameraControls = true; f.requireAddress = true
        try {
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            f.callbacks.onPartialTranscript("ラミィ、カメラを切って")
            assertEquals(0, f.stops)
            f.finish("ラミィ、カメラを切って")
            val result = task.await()
            assertEquals(0, f.stops); assertEquals(LiveSpeechIntent.REQUEST, result.decision!!.intent)
            assertEquals("カメラを切って", result.decision.text); assertTrue(result.frames.isEmpty())
        } finally { f.close() }
    }

    @Test fun aFollowUpRemembersTheDeadlineAtSpeechOnsetAndCarriesNoImages() = runBlocking {
        val f = Fixture(enableFollowUp = true)
        try {
            f.requireAddress = true
            f.reply = LiveSpeechReplyState(false, false, "先ほどの説明です。")
            f.followUp!!.observe(LiveMemoryTurn(""), ready = true)
            f.now += LIVE_CONVERSATION_FOLLOW_UP_MS - 1
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            f.now += 900
            f.finish("もう少し短く")
            val captured = task.await()
            assertEquals(LiveSpeechAddress.FOLLOW_UP, captured.decision!!.address)
            assertTrue(captured.frames.isEmpty())
            assertEquals(0, f.stops)
        } finally { f.close() }
    }

    @Test fun aReplacementReplyCannotAuthorizeAnEarlierVoiceCapture() = runBlocking {
        val f = Fixture(enableFollowUp = true)
        try {
            f.requireAddress = true
            f.reply = LiveSpeechReplyState(false, false, "先ほどの説明です。")
            f.followUp!!.observe(LiveMemoryTurn(""), ready = true)
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            f.followUp.observe(LiveMemoryTurn("新しい説明"), ready = true)
            f.finish("もう少し短く")
            assertEquals(LiveSpeechIntent.IGNORE, task.await().decision!!.intent)
            assertEquals(0, f.stops)
        } finally { f.close() }
    }

    @Test fun aCameraControlStillNeedsTheRequiredAddressAndEchoProtection() = runBlocking {
        val f = Fixture(); f.cameraControls = true; f.requireAddress = true
        try {
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin(); f.finish("カメラをつけて")
            assertEquals(LiveSpeechIntent.IGNORE, task.await().decision!!.intent); assertEquals(0, f.stops)
        } finally { f.close() }
    }

    @Test fun explicitCameraOffWorksDuringUnsafeSpeakerPlaybackWithoutStoppingTheReply() = runBlocking {
        val f = Fixture(); f.cameraControls = true; f.requireAddress = true
        try {
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin(safe = false); f.finish("ラミィ、カメラをオフにして")
            val result = task.await()
            assertEquals(LiveSpeechIntent.REQUEST, result.decision!!.intent)
            assertEquals(false, liveCameraVoiceCommand(result.decision.text)?.enabled)
            assertTrue(result.frames.isEmpty()); assertEquals(0, f.stops)
        } finally { f.close() }
    }

    @Test fun cameraOnStillRequiresEchoProtectionAndOffStillRequiresTheConfiguredAddress() = runBlocking {
        for (text in listOf("ラミィ、カメラをオンにして", "カメラをオフにして", "ラミィ、『カメラをオフにして』と言って")) {
            val f = Fixture(); f.cameraControls = true; f.requireAddress = true
            try {
                val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
                f.begin(safe = false); f.finish(text)
                assertEquals(text, LiveSpeechIntent.IGNORE, task.await().decision!!.intent)
                assertEquals(0, f.stops)
            } finally { f.close() }
        }
    }

    @Test fun aBackchannelDoesNotStopPlaybackEvenWhenTheFinalArrivesAfterPlaybackEnded() = runBlocking {
        val f = Fixture()
        try {
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            f.callbacks.onPartialTranscript("うん")
            f.reply = f.reply.copy(busy = false, speaking = false)
            f.finish("うん。")
            val captured = task.await()
            assertEquals(0, f.stops)
            assertEquals(LiveSpeechIntent.BACKCHANNEL, captured.decision!!.intent)
            assertTrue(captured.frames.isEmpty())
        } finally { f.close() }
    }

    @Test fun aPartialStopsImmediatelyAndTheFullCorrectionIsReturnedOnceWithItsFrames() = runBlocking {
        val f = Fixture()
        try {
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            f.callbacks.onPartialTranscript("待って")
            assertEquals(1, f.stops)
            assertFalse(task.isCompleted)
            f.callbacks.onPartialTranscript("待って、違う")
            f.finish("待って、違う、25度にして。")
            val captured = task.await()
            assertEquals(1, f.stops)
            assertEquals("違う、25度にして。", captured.decision!!.text)
            assertSame(f.frames, captured.frames)
            assertEquals(500L, captured.speechEndedAt)
            // Results from the finished recognition session no longer own any response.
            f.reply = LiveSpeechReplyState(true, true, "別の回答です。")
            f.callbacks.onPartialTranscript("待って")
            assertEquals(1, f.stops)
        } finally { f.close() }
    }

    @Test fun cancellationRevokesPartialAndAudioFeedbackCallbacks() = runBlocking {
        val f = Fixture()
        try {
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            task.cancelAndJoin()
            val phasesBeforeOldCallbacks = f.phases.toList()
            f.callbacks.onListening()
            f.callbacks.onSpeechStart()
            f.callbacks.onSpeechEnd()
            f.callbacks.onPartialTranscript("待って")
            f.callbacks.audioFeedback.onEchoCancellationReady(false)
            assertEquals(0, f.stops)
            assertTrue(f.echoReady)
            assertEquals(phasesBeforeOldCallbacks, f.phases)
        } finally { f.close() }
    }

    @Test fun captureReportsTypedListeningHearingAndTranscribingStagesInOrder() = runBlocking {
        val f = Fixture()
        try {
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.callbacks.onListening()
            f.begin()
            f.finish("今日の天気を教えて")
            task.await()
            assertEquals(listOf(LiveSpeechCapturePhase.WAITING, LiveSpeechCapturePhase.HEARING,
                LiveSpeechCapturePhase.TRANSCRIBING), f.phases)
        } finally { f.close() }
    }

    @Test fun unsafeSpeakerOverlapNeverReturnsARequestOrStopsPlayback() = runBlocking {
        val f = Fixture()
        try {
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin(safe = false)
            f.finish("ラミィ、エアコンをオンにして")
            val result = task.await()
            assertEquals(LiveSpeechIntent.IGNORE, result.decision!!.intent)
            assertEquals(0, f.stops)
            assertTrue(result.frames.isEmpty())
        } finally { f.close() }
    }

    @Test fun addressedModeIgnoresAnUnaddressedCompleteCommand() = runBlocking {
        val f = Fixture()
        try {
            f.requireAddress = true
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            f.finish("エアコンを25度にして")
            assertEquals(LiveSpeechIntent.IGNORE, task.await().decision!!.intent)
            assertEquals(0, f.stops)
        } finally { f.close() }
    }

    @Test fun anAddressedSearchFilterWaitsForTheFinalWithoutInterruptingTheTask() = runBlocking {
        val f = Fixture()
        val accepted = mutableListOf<String>()
        var released = 0
        f.continuation = LiveSpeechContinuation({ true }, { accepted += it; true }, { released++ })
        try {
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            f.callbacks.onPartialTranscript("ラミィ、予算は")
            assertEquals(0, f.stops)
            assertTrue(accepted.isEmpty())
            f.finish("ラミィ、予算は1万円まで")
            val result = task.await()
            assertTrue(result.continued)
            assertTrue(result.frames.isEmpty())
            assertEquals(listOf("予算は1万円まで"), accepted)
            assertEquals(0, f.stops)
            assertEquals(1, released)
        } finally { f.close() }
    }

    @Test fun anUnrelatedRequestInterruptsAtTheFinalAndAnExplicitStopDoesNotWait() = runBlocking {
        for (text in listOf("ラミィ、エアコンを25度にして", "検索をやめて")) {
            val f = Fixture()
            f.continuation = LiveSpeechContinuation({ true }, { false })
            try {
                val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
                f.begin()
                f.callbacks.onPartialTranscript(text)
                assertEquals(if (text == "検索をやめて") 1 else 0, f.stops)
                f.finish(text)
                assertFalse(task.await().continued)
                assertEquals(1, f.stops)
            } finally { f.close() }
        }
    }

    @Test fun addressedModeAndEchoChecksRunBeforeAnyFilterIsAccepted() = runBlocking {
        for (safe in listOf(true, false)) {
            val f = Fixture()
            f.requireAddress = true
            f.continuation = LiveSpeechContinuation({ true }, { error("Must not update a search") })
            try {
                val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
                f.begin(safe)
                f.finish(if (safe) "予算は1万円まで" else "ラミィ、予算は1万円まで")
                assertEquals(LiveSpeechIntent.IGNORE, task.await().decision!!.intent)
                assertEquals(0, f.stops)
            } finally { f.close() }
        }
    }

    @Test fun aCancelledRecognitionReleasesItsPendingSpeechReservation() = runBlocking {
        val f = Fixture()
        var released = 0
        f.continuation = LiveSpeechContinuation({ true }, { true }, { released++ })
        try {
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            task.cancelAndJoin()
            assertEquals(1, released)
        } finally { f.close() }
    }

    @Test fun speechBelongingToAReplacedSearchCannotInterruptTheNewTask() = runBlocking {
        val f = Fixture()
        var current = true
        f.continuation = LiveSpeechContinuation({ current }, { error("Old search token") })
        try {
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            current = false
            f.reply = LiveSpeechReplyState(true, true, "新しい依頼の返答です。")
            f.finish("ラミィ、予算は1万円まで")
            assertEquals(LiveSpeechIntent.IGNORE, task.await().decision!!.intent)
            assertEquals(0, f.stops)
        } finally { f.close() }
    }
}
