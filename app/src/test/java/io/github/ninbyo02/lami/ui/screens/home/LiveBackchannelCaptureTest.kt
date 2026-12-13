package io.github.ninbyo02.lami.ui.screens.home

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveBackchannelCaptureTest {
    @Test fun backgroundSpeechCannotTriggerAReactionInAddressedMode() = runTest {
        lateinit var callbacks: ChatLiveSpeechCallbacks
        val final = CompletableDeferred<ChatLiveSpeechResult>()
        val reactions = mutableListOf<LiveConversationBackchannelPolicy.Reaction>()
        val controller = LiveConversationBackchannelController(backgroundScope, { testScheduler.currentTime },
            { floatArrayOf(0.1f) }, {}, reactions::add).apply { speechAllowed = true }
        val capture = LiveConversationSpeechCapture(
            ChatLiveSpeechRecognition { callbacks = it; final.await() },
            current = { LiveSpeechReplyState(false, false, null) }, interrupt = { error("No answer is running") },
            framesAt = { _, _ -> emptyList() }, backchannels = controller, backchannelEnabled = true,
            headset = { true }, requireAddress = { true }, clock = { testScheduler.currentTime }, status = {}, echoReady = {})
        val task = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { capture.recognize() }
        try {
            runCurrent()
            callbacks.onSpeechStart(); callbacks.audioFeedback.onSpeechActivity(LiveSpeechActivity(speaking = true))
            callbacks.onPartialTranscript("今日の試験に合格しました")
            callbacks.audioFeedback.onSpeechActivity(LiveSpeechActivity(speaking = false))
            advanceTimeBy(320); runCurrent()
            assertTrue(reactions.isEmpty())
            callbacks.audioFeedback.onSpeechActivity(LiveSpeechActivity(speaking = true))
            callbacks.onPartialTranscript("えーと、ＬＡＭＩ、今日の試験に合格しました")
            runCurrent()
            callbacks.audioFeedback.onSpeechActivity(LiveSpeechActivity(speaking = false))
            advanceTimeBy(320); runCurrent()
            assertEquals("よかった。", reactions.single().phrase)
        } finally { task.cancelAndJoin(); controller.close() }
    }

    @Test fun anAssistantReplyOrItsEchoCannotCauseContentAwareBackchannels() = runTest {
        for (state in listOf(LiveSpeechReplyState(true, false, null), LiveSpeechReplyState(false, true, "今日の試験に合格しました"))) {
            lateinit var callbacks: ChatLiveSpeechCallbacks
            val final = CompletableDeferred<ChatLiveSpeechResult>()
            var prepared = 0
            val controller = LiveConversationBackchannelController(backgroundScope, { testScheduler.currentTime },
                { prepared++; floatArrayOf(0.1f) }, { error("An assistant reply must not be echoed") },
                { error("No nod while responding") }).apply { speechAllowed = true }
            val capture = LiveConversationSpeechCapture(
                ChatLiveSpeechRecognition { callbacks = it; final.await() }, current = { state }, interrupt = { false },
                framesAt = { _, _ -> emptyList() }, backchannels = controller, backchannelEnabled = true,
                headset = { true }, requireAddress = { false }, clock = { testScheduler.currentTime }, status = {}, echoReady = {})
            val task = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { capture.recognize() }
            try {
                callbacks.onSpeechStart(); callbacks.audioFeedback.onSpeechActivity(LiveSpeechActivity(speaking = true))
                callbacks.onPartialTranscript("今日の試験に合格しました")
                callbacks.audioFeedback.onSpeechActivity(LiveSpeechActivity(speaking = false))
                advanceTimeBy(1_000); runCurrent()
                assertEquals(0, prepared)
            } finally { task.cancelAndJoin(); controller.close() }
        }
    }

    @Test fun aHeldVowelOnlyNodsEvenWhenAnAppropriateAudioCueIsReady() = runTest {
        lateinit var callbacks: ChatLiveSpeechCallbacks
        val final = CompletableDeferred<ChatLiveSpeechResult>()
        val reactions = mutableListOf<LiveConversationBackchannelPolicy.Reaction>()
        val controller = LiveConversationBackchannelController(backgroundScope, { testScheduler.currentTime },
            { floatArrayOf(0.1f) }, { error("Hesitation must not start a spoken cue") }, reactions::add)
            .apply { speechAllowed = true }
        val capture = LiveConversationSpeechCapture(
            ChatLiveSpeechRecognition { callbacks = it; final.await() },
            current = { LiveSpeechReplyState(false, false, null) }, interrupt = { false },
            framesAt = { _, _ -> emptyList() }, backchannels = controller, backchannelEnabled = true,
            headset = { true }, requireAddress = { false }, clock = { testScheduler.currentTime }, status = {}, echoReady = {})
        val task = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { capture.recognize() }
        try {
            callbacks.onSpeechStart()
            callbacks.audioFeedback.onSpeechActivity(LiveSpeechActivity(speaking = true))
            callbacks.onPartialTranscript("今日の試験に合格した")
            runCurrent()
            callbacks.audioFeedback.onSpeechActivity(LiveSpeechActivity(speaking = false, heldVowel = true))
            advanceTimeBy(320); runCurrent()
            assertNull(reactions.single().phrase)
        } finally { task.cancelAndJoin(); controller.close() }
    }
}
