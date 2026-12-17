package io.github.ninbyo02.lami.asr

import io.github.ninbyo02.lami.asr.foundation.asr.AsrEngine
import io.github.ninbyo02.lami.asr.foundation.asr.AsrEvent
import io.github.ninbyo02.lami.asr.foundation.asr.AsrResult
import io.github.ninbyo02.lami.asr.foundation.asr.AsrSession
import io.github.ninbyo02.lami.asr.foundation.asr.VerifiedModel
import io.github.ninbyo02.lami.asr.foundation.audio.AudioCaptureInput
import io.github.ninbyo02.lami.asr.foundation.audio.AudioRecordFrameSource
import io.github.ninbyo02.lami.asr.foundation.audio.MicrophonePermissionGate
import io.github.ninbyo02.lami.asr.foundation.audio.Pcm16Frame
import io.github.ninbyo02.lami.asr.foundation.testing.fixtureVerifiedModel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class PrivacyLocalAsrControllerCloseTest {
    @Test
    fun `close during prepare waits for the opened session and rejects new work`() = runBlocking {
        val opening = NativeCall()
        val session = Session()
        val engine = Engine {
            opening.pause()
            session
        }
        val controller = controller(engine)
        val preparation = launch { controller.prepare() }

        closeDuring(controller, opening) {
            assertEquals(0, engine.closeCount)
            val rejected = runCatching { controller.recordUtterance() }.exceptionOrNull()
            assertEquals("ASR controller is closing or closed", rejected?.message)
        }
        preparation.join()

        assertTrue(preparation.isCancelled)
        assertEquals(1, session.closeCount)
        assertEquals(1, engine.closeCount)
    }

    @Test
    fun `close during start releases the newly acquired microphone and session`() = runBlocking {
        val reopening = NativeCall()
        val first = Session()
        val second = Session()
        val engine = Engine { openCount ->
            if (openCount == 1) {
                first
            } else {
                reopening.pause()
                second
            }
        }
        val nextInput = CaptureInput()
        val inputs = ArrayDeque(listOf(CaptureInput(), nextInput))
        val controller = controller(engine) { inputs.removeFirst() }
        assertEquals(PrivacyAsrPhase.READY, controller.prepare().phase)
        assertEquals(PrivacyAsrPhase.FINAL, withTimeout(5_000) { controller.recordUtterance() }.phase)
        controller.releaseReview()

        val recording = launch { controller.recordUtterance() }
        closeDuring(controller, reopening) {
            assertEquals(0, engine.closeCount)
            assertEquals(0, nextInput.releaseCount)
        }
        recording.join()

        assertTrue(recording.isCancelled)
        assertEquals(0, nextInput.startCount)
        assertEquals(1, nextInput.releaseCount)
        assertEquals(1, second.closeCount)
        assertEquals(1, engine.closeCount)
    }

    @Test
    fun `close during finish waits for decoding before closing the session and engine`() = runBlocking {
        val finishing = NativeCall()
        val session = Session { finishing.pause() }
        val engine = Engine { session }
        val input = CaptureInput()
        val controller = controller(engine) { input }
        assertEquals(PrivacyAsrPhase.READY, controller.prepare().phase)

        val recording = launch { controller.recordUtterance() }
        closeDuring(controller, finishing) {
            assertEquals(1, input.releaseCount)
            assertEquals(0, session.closeCount)
            assertEquals(0, engine.closeCount)
        }
        recording.join()

        assertTrue(recording.isCancelled)
        assertEquals(1, session.closeCount)
        assertEquals(1, engine.closeCount)
    }

    @Test
    fun `cancelled screen owner can close a meeting capture blocked waiting for audio`() = runBlocking {
        val session = Session()
        val engine = Engine { session }
        val input = CaptureInput(speechFrames = 0)
        val controller = controller(engine) { input }
        assertEquals(PrivacyAsrPhase.READY, controller.prepare().phase)
        val screenCloseReturned = CompletableDeferred<Unit>()
        val screen = launch {
            try {
                awaitCancellation()
            } finally {
                controller.close()
                screenCloseReturned.complete(Unit)
            }
        }
        val recording = launch { controller.recordMeetingUtterance() }
        try {
            withTimeout(5_000) { input.waitingForAudio.await() }
        } finally {
            screen.cancelAndJoin()
        }
        recording.join()

        assertTrue(screenCloseReturned.isCompleted)
        assertTrue(recording.isCancelled)
        assertEquals(1, input.stopCount)
        assertEquals(1, input.releaseCount)
        assertEquals(1, session.closeCount)
        assertEquals(1, engine.closeCount)
    }

    @Test
    fun `closing again retries a failed meeting microphone release and keeps the engine closed`() = runBlocking {
        val session = Session()
        val engine = Engine { session }
        val input = CaptureInput(releaseFailures = 1)
        val controller = controller(engine) { input }
        assertEquals(PrivacyAsrPhase.READY, controller.prepare().phase)
        assertEquals(PrivacyAsrPhase.FINAL, withTimeout(5_000) { controller.recordMeetingUtterance() }.phase)

        val failure = runCatching { controller.close() }.exceptionOrNull()
        assertEquals("capture.close failed: IllegalStateException", failure?.message)
        assertEquals(1, input.releaseAttempts)
        assertEquals(0, input.releaseCount)
        assertEquals(1, engine.closeCount)
        assertEquals(
            "ASR controller is closing or closed",
            runCatching { controller.prepare() }.exceptionOrNull()?.message,
        )

        controller.close()
        controller.close()

        assertEquals(2, input.releaseAttempts)
        assertEquals(1, input.releaseCount)
        assertEquals(1, input.stopCount)
        assertEquals(1, session.closeCount)
        assertEquals(1, engine.closeCount)
    }

    private suspend fun closeDuring(
        controller: PrivacyLocalAsrController,
        nativeCall: NativeCall,
        whileWaiting: suspend () -> Unit,
    ) = coroutineScope {
        try {
            val owner = withTimeout(5_000) { nativeCall.entered.await() }
            val closing = launch { controller.close() }
            withTimeout(5_000) { while (!owner.isCancelled) yield() }
            assertFalse(closing.isCompleted)
            whileWaiting()
        } finally {
            nativeCall.resume()
        }
    }

    private fun controller(engine: Engine, capture: () -> CaptureInput = { error("unexpected capture") }) =
        PrivacyLocalAsrController(
            context = RuntimeEnvironment.getApplication(),
            engine = engine,
            preparedModel = fixtureVerifiedModel(),
            captureSourceFactory = { capacity ->
                AudioRecordFrameSource(capture(), MicrophonePermissionGate { true }, capacityFrames = capacity)
            },
        )

    private class NativeCall {
        val entered = CompletableDeferred<Job>()
        private val resumeCall = CompletableDeferred<Unit>()

        suspend fun pause() {
            val owner = currentCoroutineContext().job
            withContext(NonCancellable) {
                entered.complete(owner)
                resumeCall.await()
            }
        }

        fun resume() {
            resumeCall.complete(Unit)
        }
    }

    private class Engine(private val openSession: suspend (Int) -> AsrSession) : AsrEngine {
        private var openCount = 0
        @Volatile var closeCount = 0
            private set

        override suspend fun open(model: VerifiedModel): AsrSession = openSession(++openCount)

        override fun close() {
            closeCount++
        }
    }

    private class Session(private val finishing: suspend () -> Unit = {}) : AsrSession {
        @Volatile var closeCount = 0
            private set

        override suspend fun accept(frame: Pcm16Frame) = listOf(AsrEvent.Endpoint("sample"))

        override suspend fun finish(): AsrResult {
            finishing()
            return AsrResult("sample")
        }

        override fun cancel() = Unit

        override fun close() {
            closeCount++
        }
    }

    private class CaptureInput(
        private var speechFrames: Int = 16,
        private val releaseFailures: Int = 0,
    ) : AudioCaptureInput {
        private val stopped = CountDownLatch(1)
        val waitingForAudio = CompletableDeferred<Unit>()
        override val isInitialized = true
        var startCount = 0
            private set
        var stopCount = 0
            private set
        @Volatile var releaseCount = 0
            private set
        var releaseAttempts = 0
            private set

        override fun routedDeviceId() = 1

        override fun start() {
            startCount++
        }

        override fun read(target: ShortArray, offset: Int, length: Int): Int {
            if (speechFrames > 0) {
                speechFrames--
                target.fill(2_000, offset, offset + 320)
                return 320
            }
            waitingForAudio.complete(Unit)
            check(stopped.await(10, TimeUnit.SECONDS)) { "microphone was never stopped" }
            return -1
        }

        override fun stop() {
            stopCount++
            stopped.countDown()
        }

        override fun release() {
            releaseAttempts++
            check(releaseAttempts > releaseFailures) { "simulated native release failure" }
            releaseCount++
        }
    }
}
