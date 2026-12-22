package io.github.ninbyo02.lami.tts

import io.github.ninbyo02.lami.assistant.WakeWordStandby
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LamiSelectedVoiceEngineTest {
    @Test
    fun modelVoicePlaybackPausesWakeStandbyAndReleasesItAfterSpeech() = runTest {
        val voice = FakeVoice()
        val engine = LamiSelectedVoiceEngine(MutableStateFlow("kokoro-stage17"), { voice },
            StandardTestDispatcher(testScheduler))
        try {
            engine.speakQueued("読み上げ。")
            runCurrent()
            assertTrue(engine.isSpeaking.value)
            assertEquals(1, WakeWordStandby.playbackUsers.value)
            voice.finish()
            runCurrent()
            assertFalse(engine.isSpeaking.value)
            assertEquals(0, WakeWordStandby.playbackUsers.value)
        } finally {
            engine.shutdownAndAwait()
        }
    }

    @Test
    fun shutdownCancelsSettingsCollectionBeforeTheFirstSelection() = runTest {
        val firstSelection = CompletableDeferred<String>()
        var collectionStarted = false
        var collectionStopped = false
        var creations = 0
        val engine = LamiSelectedVoiceEngine(flow {
            collectionStarted = true
            try {
                emit(firstSelection.await())
                awaitCancellation()
            } finally {
                collectionStopped = true
            }
        }, { creations++; FakeVoice() }, StandardTestDispatcher(testScheduler))
        try {
            engine.speakQueued("設定を待つ読み上げ。")
            engine.prepareForReply()
            runCurrent()
            assertTrue(collectionStarted)
            assertEquals(0, creations)

            withTimeout(1_000) { engine.shutdownAndAwait() }
            runCurrent()
            assertTrue(collectionStopped)
            assertFalse(firstSelection.isCompleted)
            assertEquals(0, creations)
            assertFalse(engine.isSpeaking.value)
            withTimeout(1_000) { engine.stopForVoiceInput() }
        } finally {
            // Release a broken worker as well, so the regression fails without leaking it.
            firstSelection.complete(ANDROID_VOICE_MODEL_ID)
            withTimeout(1_000) { engine.shutdownAndAwait() }
        }
    }

    @Test
    fun microphoneStopBeforeTheFirstSelectionDiscardsOnlyOlderRequests() = runTest {
        val firstSelection = CompletableDeferred<String>()
        val voice = FakeVoice()
        val created = mutableListOf<String>()
        val engine = LamiSelectedVoiceEngine(flow { emit(firstSelection.await()) }, { id ->
            created += id
            voice
        }, StandardTestDispatcher(testScheduler))
        try {
            engine.prepareForReply()
            engine.speakQueued("停止する読み上げ。")
            engine.appendReplySpeech(1, "停止する返答。")
            engine.finishReplySpeech()
            runCurrent()

            withTimeout(1_000) { engine.stopForVoiceInput() }
            assertFalse(firstSelection.isCompleted)
            assertTrue(created.isEmpty())
            assertFalse(engine.isSpeaking.value)

            firstSelection.complete(ANDROID_VOICE_MODEL_ID)
            runCurrent()
            assertTrue(created.isEmpty())
            assertTrue(voice.requests.isEmpty())

            engine.speakQueued("停止後の読み上げ。")
            runCurrent()
            assertEquals(listOf(ANDROID_VOICE_MODEL_ID), created)
            assertEquals(listOf("停止後の読み上げ。"), voice.requests)
        } finally {
            firstSelection.complete(ANDROID_VOICE_MODEL_ID)
            withTimeout(1_000) { engine.shutdownAndAwait() }
        }
    }

    @Test
    fun aDelayedFirstSelectionPlaysUncancelledRequestsInOrder() = runTest {
        val firstSelection = CompletableDeferred<String>()
        val voice = FakeVoice()
        val created = mutableListOf<String>()
        val engine = LamiSelectedVoiceEngine(flow { emit(firstSelection.await()) }, { id ->
            created += id
            voice
        }, StandardTestDispatcher(testScheduler))
        try {
            engine.speakQueued("最初の読み上げ。")
            engine.speakQueued("続きの読み上げ。")
            runCurrent()
            assertTrue(created.isEmpty())

            firstSelection.complete("kokoro-stage17")
            runCurrent()
            assertEquals(listOf("kokoro-stage17"), created)
            assertEquals(listOf("最初の読み上げ。", "続きの読み上げ。"), voice.requests)
        } finally {
            firstSelection.complete("kokoro-stage17")
            withTimeout(1_000) { engine.shutdownAndAwait() }
        }
    }

    @Test
    fun stopBeforeTheFirstSelectionDoesNotResumeStaleSpeech() = runTest {
        for (keepIdleVoice in listOf(false, true)) {
            val firstSelection = CompletableDeferred<String>()
            val voice = FakeVoice()
            var creations = 0
            val engine = LamiSelectedVoiceEngine(flow { emit(firstSelection.await()) }, {
                creations++
                voice
            }, StandardTestDispatcher(testScheduler))
            try {
                engine.speakForReply(1, "取り消す返答。")
                runCurrent()
                if (keepIdleVoice) engine.stopForNewReply() else engine.stop()
                runCurrent()

                firstSelection.complete(ANDROID_VOICE_MODEL_ID)
                runCurrent()
                assertEquals(0, creations)
                assertTrue(voice.requests.isEmpty())

                engine.speakForReply(2, "新しい返答。")
                runCurrent()
                assertEquals(listOf("新しい返答。"), voice.requests)
            } finally {
                firstSelection.complete(ANDROID_VOICE_MODEL_ID)
                withTimeout(1_000) { engine.shutdownAndAwait() }
            }
        }
    }

    @Test
    fun selectionReadFailureBeforeTheFirstValueAllowsStopAndShutdown() = runTest {
        for (failure in listOf(IOException("settings read failed"), IllegalStateException("settings unavailable"))) {
            val voice = FakeVoice()
            val created = mutableListOf<String>()
            val engine = LamiSelectedVoiceEngine(flow { throw failure }, { id ->
                created += id
                voice
            }, StandardTestDispatcher(testScheduler))
            try {
                engine.speak("設定読み込み失敗後の返答。")
                runCurrent()
                assertEquals(listOf(ANDROID_VOICE_MODEL_ID), created)
                assertEquals(listOf("設定読み込み失敗後の返答。"), voice.requests)

                withTimeout(1_000) { engine.stopForVoiceInput() }
                assertTrue(voice.cleanupComplete)
                assertFalse(engine.isSpeaking.value)
                withTimeout(1_000) { engine.shutdownAndAwait() }
            } finally {
                withTimeout(1_000) { engine.shutdownAndAwait() }
            }
        }
    }

    @Test
    fun emptyOrCancelledSettingsFlowAllowsStopAndShutdown() = runTest {
        val selections = listOf(emptyFlow<String>(), flow { throw CancellationException("settings read cancelled") })
        for (selection in selections) {
            var creations = 0
            val engine = LamiSelectedVoiceEngine(selection, { creations++; FakeVoice() }, StandardTestDispatcher(testScheduler))
            try {
                engine.speakQueued("設定がないときの読み上げ。")
                runCurrent()
                withTimeout(1_000) { engine.stopForVoiceInput() }
                withTimeout(1_000) { engine.shutdownAndAwait() }
                assertEquals(0, creations)
                assertFalse(engine.isSpeaking.value)
            } finally {
                withTimeout(1_000) { engine.shutdownAndAwait() }
            }
        }
    }

    @Test
    fun stoppingWhileSettingsLoadCompletesPendingBackchannel() = runTest {
        for (microphoneStop in listOf(false, true)) {
            val firstSelection = CompletableDeferred<String>()
            val voice = FakeCueVoice()
            var creations = 0
            val engine = LamiSelectedVoiceEngine(flow { emit(firstSelection.await()) }, {
                creations++
                voice
            }, StandardTestDispatcher(testScheduler))
            try {
                val olderCue = async { engine.prepareBackchannel("はい。") }
                runCurrent()
                assertFalse(olderCue.isCompleted)

                if (microphoneStop) {
                    withTimeout(1_000) { engine.stopForVoiceInput() }
                } else {
                    engine.stop()
                    runCurrent()
                }
                assertNull(withTimeout(1_000) { olderCue.await() })
                assertFalse(firstSelection.isCompleted)
                assertEquals(0, creations)

                val newCue = async { engine.prepareBackchannel("どうぞ。") }
                runCurrent()
                assertFalse(newCue.isCompleted)
                firstSelection.complete("kokoro-stage17")
                assertEquals(listOf(0.25f, -0.25f), withTimeout(1_000) { newCue.await() }?.toList())
                assertEquals(listOf("どうぞ。"), voice.cueRequests)
                assertEquals(1, creations)
            } finally {
                firstSelection.complete("kokoro-stage17")
                withTimeout(1_000) { engine.shutdownAndAwait() }
            }
        }
    }

    @Test
    fun aBusyQueueStaysVisuallySilentUntilPlaybackAndStopRevokesTheTrack() = runTest {
        val playback = LiveVoicePlayback()
        val engine = LamiSelectedVoiceEngine(
            MutableStateFlow("kokoro-stage17"), { FakeVoice() }, StandardTestDispatcher(testScheduler),
            playback = playback,
        )
        try {
            engine.speakQueued("あとで読み上げます。")
            runCurrent()
            assertTrue(engine.isSpeaking.value)
            assertEquals(LiveVoicePlaybackState(), engine.playbackState.value)
            val old = requireNotNull(playback.begin(LiveVoiceOutput.PCM_REPLY))
            old.present(LiveVoiceMouth.OPEN)
            assertEquals(LiveVoiceMouth.OPEN, engine.playbackState.value.mouth)

            engine.stop()
            runCurrent()
            old.present(LiveVoiceMouth.OPEN)
            old.close()
            assertEquals(LiveVoicePlaybackState(), engine.playbackState.value)
        } finally {
            engine.shutdownAndAwait()
        }
    }

    @Test
    fun microphoneBarrierWaitsForNativeVoiceCleanup() = runTest {
        val allowClose = CompletableDeferred<Unit>()
        val voice = FakeVoice(allowClose)
        val engine = LamiSelectedVoiceEngine(
            MutableStateFlow("kokoro-stage17"), { voice }, StandardTestDispatcher(testScheduler),
        )
        try {
            engine.speak("読み上げ中です。")
            runCurrent()
            val barrier = async { engine.stopForVoiceInput() }
            runCurrent()
            assertFalse(barrier.isCompleted)
            assertFalse(voice.cleanupComplete)
            allowClose.complete(Unit)
            runCurrent()
            barrier.await()
            assertTrue(voice.cleanupComplete)
            assertFalse(engine.isSpeaking.value)
        } finally {
            allowClose.complete(Unit)
            engine.shutdownAndAwait()
        }
    }

    @Test
    fun listeningCueUsesSelectedLocalVoiceWithoutStartingChatPlayback() = runTest {
        val voice = FakeCueVoice()
        val engine = LamiSelectedVoiceEngine(
            MutableStateFlow("kokoro-stage17"), { voice }, StandardTestDispatcher(testScheduler),
        )
        try {
            val prepared = async { engine.prepareBackchannel("はい。") }
            runCurrent()
            assertEquals(listOf("はい。"), voice.cueRequests)
            assertEquals(listOf(0.25f, -0.25f), prepared.await()?.toList())
            assertTrue(voice.requests.isEmpty())
            assertFalse(engine.isSpeaking.value)
        } finally {
            engine.shutdownAndAwait()
        }
    }

    @Test
    fun cancellingListeningCueLetsLaterVoiceCommandsProceed() = runTest {
        val voice = FakeCueVoice(CompletableDeferred())
        val engine = LamiSelectedVoiceEngine(
            MutableStateFlow("kokoro-stage17"), { voice }, StandardTestDispatcher(testScheduler),
        )
        try {
            val prepared = async { engine.prepareBackchannel("はい。") }
            runCurrent()
            assertFalse(prepared.isCompleted)
            prepared.cancel()
            runCurrent()
            assertTrue(voice.cueFinished)
            engine.speak("通常の読み上げ")
            runCurrent()
            assertEquals(listOf("通常の読み上げ"), voice.requests)
        } finally {
            engine.shutdownAndAwait()
        }
    }

    @Test
    fun cachedWakeCuePreparationRejectsAChangedVoiceSelection() = runTest {
        val selection = MutableStateFlow("voice-a")
        val gate = CompletableDeferred<Unit>()
        val first = FakeCueVoice(gate)
        val second = FakeCueVoice()
        val engine = LamiSelectedVoiceEngine(selection, { if (it == "voice-a") first else second },
            StandardTestDispatcher(testScheduler))
        try {
            val cue = async { engine.prepareBackchannel("はい！", expectedModelId = "voice-a") }
            runCurrent()
            assertEquals(listOf("はい！"), first.cueRequests)
            selection.value = "voice-b"
            runCurrent()
            gate.complete(Unit)
            assertNull(cue.await())
            assertNull(engine.prepareBackchannel("どうぞ。", expectedModelId = "voice-a"))
            assertTrue(second.cueRequests.isEmpty())
            assertEquals(listOf(0.25f, -0.25f), engine.prepareBackchannel("どうぞ。", expectedModelId = "voice-b")?.toList())
            assertEquals(listOf("どうぞ。"), second.cueRequests)
        } finally {
            gate.complete(Unit)
            engine.shutdownAndAwait()
        }
    }

    @Test
    fun qwenPlaybackIsCreatedOnSpeechInsteadOfDuringAnswerGeneration() = runTest {
        val selections = MutableStateFlow(QWEN_LAMI_GPU_VOICE_MODEL_ID)
        val voice = FakeVoice()
        val created = mutableListOf<String>()
        val engine = LamiSelectedVoiceEngine(selections, { id ->
            created += id
            voice
        }, StandardTestDispatcher(testScheduler))
        try {
            engine.prepareForReply()
            runCurrent()
            assertTrue(created.isEmpty())

            engine.appendReplySpeech(1, "最初の文。")
            engine.finishReplySpeech()
            runCurrent()
            assertEquals(listOf(QWEN_LAMI_GPU_VOICE_MODEL_ID), created)
            assertEquals(listOf("最初の文。"), voice.requests)
        } finally {
            engine.shutdownAndAwait()
        }
    }

    @Test
    fun preferenceChangesAfterAnActiveQueue() = runTest {
        val selections = MutableStateFlow(ANDROID_VOICE_MODEL_ID)
        val android = FakeVoice()
        val kokoro = FakeVoice()
        val engine = LamiSelectedVoiceEngine(selections, { id ->
            if (id == ANDROID_VOICE_MODEL_ID) android else kokoro
        }, StandardTestDispatcher(testScheduler))
        try {
            engine.speakQueued("最初の文")
            runCurrent()
            selections.value = "kokoro-stage17"
            runCurrent()
            engine.speakQueued("続きの文")
            runCurrent()

            assertEquals(listOf("最初の文", "続きの文"), android.requests)
            assertTrue(kokoro.requests.isEmpty())

            android.finish()
            engine.speakQueued("次の読み上げ")
            runCurrent()

            assertTrue(android.closed)
            assertEquals(listOf("次の読み上げ"), kokoro.requests)
        } finally {
            engine.shutdownAndAwait()
        }
    }

    @Test
    fun aReplacementWaitsForThePreviousEngineToClose() = runTest {
        val allowClose = CompletableDeferred<Unit>()
        val selections = MutableStateFlow("kokoro-stage17")
        val kokoro = FakeVoice(allowClose)
        val android = FakeVoice()
        val engine = LamiSelectedVoiceEngine(selections, { id ->
            if (id == ANDROID_VOICE_MODEL_ID) android else kokoro
        }, StandardTestDispatcher(testScheduler))
        try {
            engine.speak("前の読み上げ")
            runCurrent()
            selections.value = ANDROID_VOICE_MODEL_ID
            runCurrent()
            engine.speak("次の読み上げ")
            runCurrent()

            assertFalse(kokoro.closed)
            assertTrue(android.requests.isEmpty())

            allowClose.complete(Unit)
            runCurrent()
            assertTrue(kokoro.closed)
            assertEquals(listOf("次の読み上げ"), android.requests)
        } finally {
            allowClose.complete(Unit)
            engine.shutdownAndAwait()
        }
    }

    @Test
    fun busyPlaybackKeepsOnePendingReplyStreamInFifoOrder() = runTest {
        val voice = FakeReplyStreamVoice()
        val engine = LamiSelectedVoiceEngine(
            MutableStateFlow(QWEN_LAMI_REALTIME_VOICE_MODEL_ID),
            { voice },
            StandardTestDispatcher(testScheduler),
        )
        try {
            engine.speak("前の音声を再生中。")
            runCurrent()
            assertTrue(voice.isSpeaking.value)

            engine.appendReplySpeech(10, "最初の文。")
            runCurrent()
            engine.appendReplySpeech(10, "次の文。")
            engine.appendReplySpeech(10, "最後の文。")
            engine.finishReplySpeech()
            runCurrent()

            assertEquals(listOf("前の音声を再生中。"), voice.requests)
            assertEquals(1, voice.streams.size)
            assertClosedPhrases(voice.streams.single(), listOf("最初の文。", "次の文。", "最後の文。"))
            assertEquals(0, voice.stopCalls)
        } finally {
            engine.shutdownAndAwait()
        }
    }

    @Test
    fun aNewMessageClosesThePreviousReplyWithoutMixingItsPhrases() = runTest {
        val voice = FakeReplyStreamVoice()
        val engine = LamiSelectedVoiceEngine(
            MutableStateFlow(QWEN_LAMI_REALTIME_VOICE_MODEL_ID),
            { voice },
            StandardTestDispatcher(testScheduler),
        )
        try {
            engine.appendReplySpeech(10, "前の返答の先頭。")
            engine.appendReplySpeech(10, "前の返答の末尾。")
            runCurrent()
            val previous = voice.streams.single()
            engine.appendReplySpeech(11, "新しい返答。")
            engine.finishReplySpeech()
            runCurrent()

            assertEquals(2, voice.streams.size)
            assertClosedPhrases(previous, listOf("前の返答の先頭。", "前の返答の末尾。"))
            assertClosedPhrases(voice.streams.last(), listOf("新しい返答。"))
            assertTrue(voice.requests.isEmpty())
        } finally {
            engine.shutdownAndAwait()
        }
    }

    @Test
    fun stopAndRevisionCloseTheOldReplyAndGiveTheReplacementANewChannel() = runTest {
        for (keepIdleVoice in listOf(false, true)) {
            val voice = FakeReplyStreamVoice()
            val engine = LamiSelectedVoiceEngine(
                MutableStateFlow(QWEN_LAMI_REALTIME_VOICE_MODEL_ID),
                { voice },
                StandardTestDispatcher(testScheduler),
            )
            try {
                engine.appendReplySpeech(10, "取り消す返答。")
                runCurrent()
                val previous = voice.streams.single()
                if (keepIdleVoice) engine.stopForNewReply() else engine.stop()
                runCurrent()
                assertEquals(1, voice.stopCalls)
                assertFalse(engine.isSpeaking.value)
                assertClosedPhrases(previous, listOf("取り消す返答。"))

                // A revision may reuse its message id; it must never reuse the closed owner.
                engine.appendReplySpeech(10, "修正後の返答。")
                engine.finishReplySpeech()
                runCurrent()
                assertEquals(2, voice.streams.size)
                assertTrue(previous !== voice.streams.last())
                assertClosedPhrases(voice.streams.last(), listOf("修正後の返答。"))
                assertTrue(voice.requests.isEmpty())
            } finally {
                engine.shutdownAndAwait()
            }
        }
    }

    @Test
    fun aBusyReplyKeepsItsVoiceUntilTheNextCompletedPlaybackBoundary() = runTest {
        val selections = MutableStateFlow(QWEN_LAMI_REALTIME_VOICE_MODEL_ID)
        val voice = FakeReplyStreamVoice()
        val android = FakeVoice()
        val created = mutableListOf<String>()
        val engine = LamiSelectedVoiceEngine(selections, { id ->
            created += id
            if (id == ANDROID_VOICE_MODEL_ID) android else voice
        }, StandardTestDispatcher(testScheduler))
        try {
            engine.speak("前の音声。")
            runCurrent()
            selections.value = ANDROID_VOICE_MODEL_ID
            runCurrent()
            engine.appendReplySpeech(10, "同じ声で続ける文。")
            runCurrent()
            assertEquals(listOf(QWEN_LAMI_REALTIME_VOICE_MODEL_ID), created)
            assertTrue(android.requests.isEmpty())

            // Even a temporary idle signal cannot transfer an unfinished reply to another voice.
            voice.finish()
            engine.appendReplySpeech(10, "同じ返答の最後の文。")
            engine.finishReplySpeech()
            runCurrent()
            assertClosedPhrases(voice.streams.single(), listOf("同じ声で続ける文。", "同じ返答の最後の文。"))
            assertTrue(android.requests.isEmpty())

            engine.appendReplySpeech(11, "次の返答は選択した声。")
            engine.finishReplySpeech()
            runCurrent()
            assertTrue(voice.closed)
            assertEquals(listOf(QWEN_LAMI_REALTIME_VOICE_MODEL_ID, ANDROID_VOICE_MODEL_ID), created)
            assertEquals(listOf("次の返答は選択した声。"), android.requests)
        } finally {
            engine.shutdownAndAwait()
        }
    }

    @Test
    fun aClosedConsumerKeepsTheExistingQueuedSpeechFallback() = runTest {
        val voice = FakeReplyStreamVoice()
        val engine = LamiSelectedVoiceEngine(
            MutableStateFlow(QWEN_LAMI_REALTIME_VOICE_MODEL_ID),
            { voice },
            StandardTestDispatcher(testScheduler),
        )
        try {
            engine.appendReplySpeech(10, "受信済みの文。")
            runCurrent()
            val phrases = voice.streams.single()
            assertEquals("受信済みの文。", phrases.tryReceive().getOrThrow())
            phrases.cancel()
            engine.appendReplySpeech(10, "閉じた後の文。")
            engine.finishReplySpeech()
            runCurrent()

            assertEquals(1, voice.streams.size)
            assertEquals(listOf("閉じた後の文。"), voice.requests)
        } finally {
            engine.shutdownAndAwait()
        }
    }

    @Test
    fun idleReleaseDoesNotTruncateAnOpenPreparedReplyOrAttachDuplicateEngines() = runTest {
        val voice = FakeReplyStreamVoice()
        var creations = 0
        val engine = LamiSelectedVoiceEngine(
            MutableStateFlow(QWEN_LAMI_REALTIME_VOICE_MODEL_ID),
            { creations++; voice },
            StandardTestDispatcher(testScheduler),
        )
        try {
            engine.prepareForReply()
            engine.prepareForReply()
            runCurrent()
            assertEquals(1, creations)
            assertEquals(2, voice.prewarmCalls)
            assertFalse(engine.isSpeaking.value)
            assertTrue(voice.requests.isEmpty())
            assertTrue(voice.streams.isEmpty())

            engine.appendReplySpeech(10, "解放前の文。")
            runCurrent()
            engine.releaseIdlePreparedModel()
            engine.prepareForReply()
            engine.appendReplySpeech(10, "解放要求後の文。")
            engine.finishReplySpeech()
            runCurrent()
            assertEquals(1, voice.idleReleaseCalls)
            assertEquals(2, voice.prewarmCalls)
            assertEquals(1, voice.streams.size)
            assertClosedPhrases(voice.streams.single(), listOf("解放前の文。", "解放要求後の文。"))
            assertTrue(voice.requests.isEmpty())
            assertEquals(0, voice.stopCalls)

            voice.finish()
            engine.prepareForReply()
            runCurrent()
            assertEquals(3, voice.prewarmCalls)
            assertEquals(1, creations)
        } finally {
            engine.shutdownAndAwait()
        }
    }

    @Test
    fun idleReleaseTargetsTheCurrentReplyOwnerThenTheFutureSelectedOwner() = runTest {
        val selections = MutableStateFlow(QWEN_LAMI_REALTIME_VOICE_MODEL_ID)
        val current = FakeReplyStreamVoice()
        val future = FakeReplyStreamVoice()
        val created = mutableListOf<String>()
        val engine = LamiSelectedVoiceEngine(selections, { id ->
            created += id
            if (id == QWEN_LAMI_REALTIME_VOICE_MODEL_ID) current else future
        }, StandardTestDispatcher(testScheduler))
        try {
            engine.prepareForReply()
            engine.appendReplySpeech(10, "現在の返答。")
            runCurrent()
            selections.value = LamiSupertonicNpuBundle.CPU_MODEL_ID
            runCurrent()
            engine.releaseIdlePreparedModel()
            engine.prepareForReply()
            engine.appendReplySpeech(10, "同じ声の末尾。")
            engine.finishReplySpeech()
            runCurrent()
            assertEquals(1, current.idleReleaseCalls)
            assertEquals(0, future.idleReleaseCalls)
            assertEquals(listOf(QWEN_LAMI_REALTIME_VOICE_MODEL_ID), created)
            assertClosedPhrases(current.streams.single(), listOf("現在の返答。", "同じ声の末尾。"))

            current.finish()
            engine.prepareForReply()
            runCurrent()
            assertTrue(current.closed)
            assertEquals(1, future.prewarmCalls)
            assertEquals(listOf(QWEN_LAMI_REALTIME_VOICE_MODEL_ID, LamiSupertonicNpuBundle.CPU_MODEL_ID), created)
            engine.releaseIdlePreparedModel()
            engine.appendReplySpeech(11, "次の声の返答。")
            engine.finishReplySpeech()
            runCurrent()
            assertEquals(1, current.idleReleaseCalls)
            assertEquals(1, future.idleReleaseCalls)
            assertClosedPhrases(future.streams.single(), listOf("次の声の返答。"))
            assertTrue(current.requests.isEmpty())
            assertTrue(future.requests.isEmpty())
        } finally {
            engine.shutdownAndAwait()
        }
    }

    private fun assertClosedPhrases(channel: ReceiveChannel<String>, expected: List<String>) {
        expected.forEach { assertEquals(it, channel.tryReceive().getOrThrow()) }
        assertTrue("Reply channel should close after its final phrase", channel.tryReceive().isClosed)
    }

    /** Holds the stream unconsumed, like playback queued behind an existing AudioTrack owner. */
    private class FakeReplyStreamVoice : LamiReplyStreamVoiceEngine, LamiPreparedVoiceEngine {
        override val isSpeaking = MutableStateFlow(false)
        val requests = mutableListOf<String>()
        val streams = mutableListOf<ReceiveChannel<String>>()
        var prewarmCalls = 0
        var idleReleaseCalls = 0
        var stopCalls = 0
        var closed = false
        private var listener: (Boolean) -> Unit = {}

        override fun setOnPlaybackStateChanged(listener: (Boolean) -> Unit) { this.listener = listener }
        override fun speak(text: String) {
            requests += text
            isSpeaking.value = true
            listener(true)
        }
        override fun speakQueued(text: String) = speak(text)
        override fun prewarm() { prewarmCalls++ }
        override fun releaseWhenIdle() { idleReleaseCalls++ }
        override fun speakReplyStream(phrases: ReceiveChannel<String>) {
            streams += phrases
            isSpeaking.value = true
            listener(true)
        }
        override fun stop() {
            stopCalls++
            finish()
        }
        override fun shutdown() {
            closed = true
            finish()
        }
        override suspend fun shutdownAndAwait() = shutdown()
        fun finish() {
            isSpeaking.value = false
            listener(false)
        }
    }

    private open class FakeVoice(private val allowClose: CompletableDeferred<Unit>? = null) : LamiVoiceEngine {
        override val isSpeaking = MutableStateFlow(false)
        val requests = mutableListOf<String>()
        var closed = false
        var cleanupComplete = false
        private var listener: (Boolean) -> Unit = {}

        override fun setOnPlaybackStateChanged(listener: (Boolean) -> Unit) { this.listener = listener }
        override fun speak(text: String) {
            requests += text
            isSpeaking.value = true
            listener(true)
        }
        override fun speakQueued(text: String) = speak(text)
        override fun stop() = finish()
        override fun shutdown() {
            closed = true
            finish()
        }
        override suspend fun shutdownAndAwait() {
            allowClose?.await()
            cleanupComplete = true
            shutdown()
        }
        fun finish() {
            isSpeaking.value = false
            listener(false)
        }
    }

    private class FakeCueVoice(private val cueGate: CompletableDeferred<Unit>? = null) : FakeVoice(), LamiPreparedVoiceEngine {
        val cueRequests = mutableListOf<String>()
        var cueFinished = false
        override fun prewarm() = Unit
        override fun releaseWhenIdle() = Unit
        override suspend fun prepareBackchannel(text: String, maxDurationMs: Int): FloatArray {
            cueRequests += text
            return try {
                cueGate?.await()
                floatArrayOf(0.25f, -0.25f)
            } finally {
                cueFinished = true
            }
        }
    }
}
