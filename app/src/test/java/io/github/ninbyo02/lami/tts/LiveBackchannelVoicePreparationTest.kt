package io.github.ninbyo02.lami.tts

import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
class LiveBackchannelVoicePreparationTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setMain() = Dispatchers.setMain(dispatcher)
    @After fun resetMain() = Dispatchers.resetMain()

    @Test fun preparesOnOneResidentSessionWithoutPlayingOrBlockingListening() = runTest(dispatcher) {
        var opened = 0
        var closed = false
        val spoken = mutableListOf<String>()
        val session = object : LamiResidentPcmSession {
            override suspend fun synthesize(text: String): FloatArray {
                spoken += text
                return FloatArray(1_200) { 0.1f }
            }
            override suspend fun close() { closed = true }
        }
        val engine = LamiChatModelVoiceEngine(RuntimeEnvironment.getApplication(), "test-cue",
            fallback = { error("Cue preparation must not speak through the fallback") },
            resolveModel = { VoiceAuditionModel("test-cue", "test", "", null, { opened++; session }) },
            keepResident = true,
            playPcm = { _, _ -> error("Preparing a cue must not play audio") },
            captureFactory = { _, _ -> null })
        try {
            assertNotNull(engine.prepareBackchannel("うん。"))
            assertNotNull(engine.prepareBackchannel("そっか。"))
            assertEquals(1, opened)
            assertEquals(listOf("うん。", "そっか。"), spoken)
            assertFalse(engine.isSpeaking.value)
        } finally {
            engine.shutdown()
            shadowOf(Looper.getMainLooper()).idle()
            runCurrent()
            engine.shutdownAndAwait()
        }
        assertTrue(closed)
    }

    @Test fun stoppingCancelsPreparationAndClosesAnUnusableNativeSession() = runTest(dispatcher) {
        val started = CompletableDeferred<Unit>()
        var closed = false
        val session = object : LamiResidentPcmSession {
            override suspend fun synthesize(text: String): FloatArray {
                started.complete(Unit)
                awaitCancellation()
            }
            override suspend fun close() { closed = true }
        }
        val engine = LamiChatModelVoiceEngine(RuntimeEnvironment.getApplication(), "test-cue",
            fallback = { error("No speech fallback is needed") },
            resolveModel = { VoiceAuditionModel("test-cue", "test", "", null, { session }) },
            keepResident = true, captureFactory = { _, _ -> null })
        try {
            val preparation = backgroundScope.async { engine.prepareBackchannel("うん。") }
            started.await()
            assertFalse(engine.isSpeaking.value)
            engine.stop()
            shadowOf(Looper.getMainLooper()).idle()
            preparation.join()
            assertTrue(preparation.isCancelled)
            assertTrue(closed)
        } finally {
            engine.shutdown()
            shadowOf(Looper.getMainLooper()).idle()
            runCurrent()
            engine.shutdownAndAwait()
        }
    }
}
