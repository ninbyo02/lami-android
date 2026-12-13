package io.github.ninbyo02.lami.tts

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LamiSelectedVoiceEngineTest {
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

    private class FakeVoice(private val allowClose: CompletableDeferred<Unit>? = null) : LamiVoiceEngine {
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
}
