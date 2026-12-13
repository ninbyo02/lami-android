package io.github.ninbyo02.lami.tts

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LamiLight5GpuStartupPreloadTest {
    @Test
    fun firstSpeechWaitsForAndTakesTheStartupSession() = runTest {
        val preload = LamiLight5GpuStartupPreload()
        val session = FakeSession()
        val model = model(session)
        val preparation = launch { preload.prepare { model } }
        runCurrent()
        assertTrue(preload.isPending)

        val chat = async { preload.claim() }
        val live = async { preload.claim() }
        runCurrent()
        assertFalse(chat.isCompleted)
        assertFalse(live.isCompleted)

        session.finishPrewarming.complete(Unit)
        val winner = chat.await()
        assertSame(model, winner?.first)
        assertSame(session, winner?.second)
        assertNull(live.await())
        preparation.join()
        assertEquals(0, session.closeCount)
        assertFalse(preload.isPending)
        winner?.second?.close()
    }

    @Test
    fun cancelledSpeechLeavesTheStartupSessionForTheNextRequest() = runTest {
        val preload = LamiLight5GpuStartupPreload()
        val session = FakeSession()
        val preparation = launch { preload.prepare { model(session) } }
        runCurrent()
        val first = async { preload.claim() }
        runCurrent()
        first.cancel()

        session.finishPrewarming.complete(Unit)
        assertSame(session, preload.claim()?.second)
        preparation.join()
        assertEquals(0, session.closeCount)
        session.close()
    }

    @Test
    fun cancellationClosesAnUnclaimedSessionAndUnblocksSpeech() = runTest {
        val preload = LamiLight5GpuStartupPreload()
        val session = FakeSession()
        val preparation = launch { preload.prepare { model(session) } }
        runCurrent()
        val waiting = async { preload.claim() }
        runCurrent()

        preload.release()

        assertNull(waiting.await())
        preparation.join()
        assertEquals(1, session.closeCount)
        assertFalse(preload.isPending)
    }

    @Test
    fun unusedPreparedSessionExpiresAndIsNotReopened() = runTest {
        val preload = LamiLight5GpuStartupPreload(idleRetentionMillis = 100)
        val session = FakeSession()
        session.finishPrewarming.complete(Unit)
        val preparation = launch { preload.prepare { model(session) } }
        runCurrent()
        assertTrue(preload.isPending)

        advanceTimeBy(100)
        preparation.join()

        assertFalse(preload.isPending)
        assertNull(preload.claim())
        assertEquals(1, session.closeCount)
        preload.prepare { error("Startup preload is one-shot") }
    }

    @Test
    fun missingGpuModelKeepsTheCpuFallbackOnItsUsualPath() = runTest {
        val preload = LamiLight5GpuStartupPreload()
        preload.prepare {
            model(FakeSession()).copy(id = LamiSupertonicNpuBundle.CPU_MODEL_ID, open = {
                error("Startup preload should never open a CPU fallback model")
            })
        }
        assertNull(preload.claim())
    }

    private fun model(session: FakeSession) = VoiceAuditionModel(
        id = LamiSupertonicGpuBundle.MODEL_ID,
        label = "Light5 GPU",
        detail = "",
        unavailableReason = null,
        open = { session },
    )

    private class FakeSession : LamiResidentPcmSession {
        val finishPrewarming = CompletableDeferred<Unit>()
        var closeCount = 0
        override suspend fun prewarm() = finishPrewarming.await()
        override suspend fun synthesize(text: String) = error("Synthesis is outside preloading")
        override suspend fun close() { closeCount++ }
    }
}
