package io.github.ninbyo02.lami.tts

import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalCoroutinesApi::class)
class LiveOpeningPcmEngineTest {
    private val dispatcher = StandardTestDispatcher()
    private val phrase = "わかりました。"

    @Before fun setMain() = Dispatchers.setMain(dispatcher)
    @After fun resetMain() = Dispatchers.resetMain()

    @Test fun preparingDoesNotOpenAColdModelAndAnUnsupportedVoiceCannotOptIn() = runTest(dispatcher) {
        val cold = fixture()
        val unsupported = fixture("unsupported-voice")
        try {
            assertNull(cold.engine.prepareLiveOpening(phrase))
            assertEquals(0, cold.opened)
            unsupported.engine.prewarm()
            runCurrent()
            assertEquals(1, unsupported.opened)
            assertNull(unsupported.engine.prepareLiveOpening(phrase))
            assertEquals(0, unsupported.source.preparations)
            assertFalse(cold.played.isCompleted)
            assertFalse(unsupported.played.isCompleted)
        } finally {
            cold.engine.shutdown()
            unsupported.engine.shutdown()
            shadowOf(Looper.getMainLooper()).idle()
            runCurrent()
            cold.engine.shutdownAndAwait()
            unsupported.engine.shutdownAndAwait()
        }
    }

    @Test fun aReadyCandidateEntersTheOrdinaryStreamOnlyAfterCommitAndIsNotSynthesizedTwice() = runTest(dispatcher) {
        val f = fixture()
        try {
            f.engine.prewarm()
            runCurrent()
            val candidate = checkNotNull(f.engine.prepareLiveOpening(phrase))
            runCurrent()
            assertEquals(1, f.source.preparations)
            assertEquals(0, f.source.ordinary)
            assertFalse(f.engine.isSpeaking.value)
            assertFalse(f.played.isCompleted)

            val committed = checkNotNull(f.engine.commitLiveOpening(candidate, null))
            candidate.close()
            f.engine.speakStream(input(phrase), preparedOpening = committed)
            runCurrent()
            assertTrue(f.played.await() > 0)
            assertEquals(0, f.source.ordinary)
            assertEquals(1, f.source.replayed)
            assertEquals(1, f.opened)
            assertFalse(committed.replay(f.source, phrase, f.source.signature(phrase)) {
                error("The ordinary path consumed this capability already")
            })
        } finally {
            f.engine.shutdown()
            shadowOf(Looper.getMainLooper()).idle()
            runCurrent()
            f.engine.shutdownAndAwait()
        }
    }

    @Test fun changedVoiceSettingsFallBackToNormalSynthesisWithoutReplayingThePreparedPcm() = runTest(dispatcher) {
        val f = fixture()
        try {
            f.engine.prewarm()
            runCurrent()
            val candidate = checkNotNull(f.engine.prepareLiveOpening(phrase))
            runCurrent()
            val committed = checkNotNull(f.engine.commitLiveOpening(candidate, null))
            f.source.settingsVersion++
            f.engine.speakStream(input(phrase), preparedOpening = committed)
            runCurrent()
            assertTrue(f.played.await() > 0)
            assertEquals(1, f.source.ordinary)
            assertEquals(0, f.source.replayed)
        } finally {
            f.engine.shutdown()
            shadowOf(Looper.getMainLooper()).idle()
            runCurrent()
            f.engine.shutdownAndAwait()
        }
    }

    @Test fun unfinishedPreparationIsCancelledAndNativeCleanupCompletesBeforeOrdinarySynthesis() = runTest(dispatcher) {
        val f = fixture()
        val entered = CompletableDeferred<Unit>()
        val releaseNative = CompletableDeferred<Unit>()
        val drained = CompletableDeferred<Unit>()
        f.source.prepareBody = { emit ->
            entered.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    releaseNative.await()
                    emit(FloatArray(2_400) { 0.8f }) // A late native callback must stay private.
                    drained.complete(Unit)
                }
            }
        }
        try {
            f.engine.prewarm()
            runCurrent()
            val candidate = checkNotNull(f.engine.prepareLiveOpening(phrase))
            runCurrent()
            entered.await()
            assertNull(f.engine.commitLiveOpening(candidate, null))
            f.engine.speakStream(input(phrase))
            runCurrent()
            assertFalse(f.played.isCompleted)
            assertEquals(0, f.source.ordinary)
            assertFalse(drained.isCompleted)

            releaseNative.complete(Unit)
            runCurrent()
            assertTrue(f.played.await() > 0)
            assertTrue(drained.isCompleted)
            assertEquals(1, f.source.ordinary)
            assertEquals(0, f.source.replayed)
            assertFalse(f.source.closed)
        } finally {
            releaseNative.complete(Unit)
            f.engine.shutdown()
            shadowOf(Looper.getMainLooper()).idle()
            runCurrent()
            f.engine.shutdownAndAwait()
        }
    }

    @Test fun acceptanceDeadlineDisablesFurtherPreparationButKeepsOrdinaryPlaybackAvailable() = runTest(dispatcher) {
        val f = fixture()
        f.source.prepareBody = { emit ->
            delay(LIVE_OPENING_PCM_ACCEPTANCE_BUDGET_MS + 1_000)
            emit(FloatArray(2_400) { 0.2f })
        }
        try {
            f.engine.prewarm()
            runCurrent()
            val candidate = checkNotNull(f.engine.prepareLiveOpening(phrase))
            runCurrent()
            advanceTimeBy(LIVE_OPENING_PCM_ACCEPTANCE_BUDGET_MS + 1)
            runCurrent()
            assertNull(f.engine.commitLiveOpening(candidate, null))
            assertTrue(f.source.disabled)
            assertFalse(f.played.isCompleted)
            assertNull(f.engine.prepareLiveOpening(phrase))
            f.engine.speakStream(input(phrase))
            runCurrent()
            assertTrue(f.played.await() > 0)
            assertEquals(1, f.source.preparations)
            assertEquals(1, f.source.ordinary)
        } finally {
            f.engine.shutdown()
            shadowOf(Looper.getMainLooper()).idle()
            runCurrent()
            f.engine.shutdownAndAwait()
        }
    }

    private fun input(text: String) = Channel<String>(1).also {
        it.trySend(text).getOrThrow()
        it.close()
    }

    private class FakeSource : LamiResidentPcmSession, LiveOpeningPcmSource {
        var warm = false
        var disabled = false
        var closed = false
        var preparations = 0
        var ordinary = 0
        var replayed = 0
        var settingsVersion = 1
        var prepareBody: suspend (suspend (FloatArray) -> Unit) -> Unit = { emit -> emit(FloatArray(2_400) { 0.2f }) }
        data class Signature(val text: String, val settings: Int, val pronunciation: String)
        fun signature(text: String) = Signature(text, settingsVersion,
            liveOpeningPronunciationFingerprint(SpeechQualityCapture.current()?.snapshot))
        override val canPrepareLiveOpening: Boolean get() = warm && !disabled && !closed
        override suspend fun prewarm() { warm = true }
        override suspend fun prepareLiveOpening(text: String, emit: suspend (FloatArray) -> Unit): Any {
            preparations++
            val signature = signature(text)
            prepareBody(emit)
            return signature
        }
        override fun disableLiveOpeningPreparation() { disabled = true }
        override suspend fun synthesize(text: String): FloatArray {
            ordinary++
            return FloatArray(2_400) { 0.1f }
        }
        override suspend fun stream(text: String, emit: suspend (FloatArray) -> Unit) {
            val prepared = currentCoroutineContext()[CommittedLiveOpeningPcm]
            if (prepared != null && prepared.replay(this, text, signature(text), emit)) replayed++
            else emit(synthesize(text))
        }
        override suspend fun close() { closed = true }
    }

    private class Fixture(val engine: LamiChatModelVoiceEngine, val source: FakeSource, val played: CompletableDeferred<Int>) {
        var opened = 0
    }

    private fun fixture(modelId: String = LamiSupertonicNpuBundle.CPU_MODEL_ID): Fixture {
        val source = FakeSource()
        val played = CompletableDeferred<Int>()
        lateinit var fixture: Fixture
        val engine = LamiChatModelVoiceEngine(
            RuntimeEnvironment.getApplication(), modelId,
            fallback = { error("This warm local voice must not invoke Android TTS") },
            resolveModel = { VoiceAuditionModel(modelId, "fake", "", null, { fixture.opened++; source }) },
            keepResident = true,
            playPcm = { chunks, started ->
                var frames = 0
                for (block in chunks) {
                    if (!started.isCompleted) started.complete(0L)
                    frames += block.size
                }
                played.complete(frames)
            },
            captureFactory = { _, _ -> null },
            preparationDispatcher = dispatcher,
        )
        return Fixture(engine, source, played).also { fixture = it }
    }
}
