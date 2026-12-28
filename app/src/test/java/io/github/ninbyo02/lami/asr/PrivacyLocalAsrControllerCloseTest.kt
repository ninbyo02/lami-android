package io.github.ninbyo02.lami.asr

import android.Manifest
import io.github.ninbyo02.lami.asr.foundation.asr.AsrEngine
import io.github.ninbyo02.lami.asr.foundation.asr.AsrEvent
import io.github.ninbyo02.lami.asr.foundation.asr.AsrResult
import io.github.ninbyo02.lami.asr.foundation.asr.AsrSession
import io.github.ninbyo02.lami.asr.foundation.asr.VerifiedModel
import io.github.ninbyo02.lami.asr.foundation.audio.AudioCaptureInput
import io.github.ninbyo02.lami.asr.foundation.audio.Pcm16Frame
import io.github.ninbyo02.lami.asr.foundation.testing.fixtureVerifiedModel
import io.github.ninbyo02.lami.asr.foundation.transcript.TranscriptOrigin
import io.github.ninbyo02.lami.asr.foundation.transcript.TranscriptRevision
import io.github.ninbyo02.lami.asr.foundation.transcript.TranscriptTiming
import io.github.ninbyo02.lami.asr.foundation.vad.VadEndpointConfig
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class PrivacyLocalAsrControllerCloseTest {
    @Test
    fun `invalid gain is rejected before acquiring an audio input`() = runBlocking {
        for (gain in listOf(0.99, Double.NaN, Double.POSITIVE_INFINITY)) {
            val input = CaptureInput()
            var acquisitions = 0
            val controller = controller(Engine { Session() }, gain = gain) {
                acquisitions++
                input
            }
            try {
                val rejected = controller.recordUtterance()
                assertEquals(PrivacyAsrPhase.ERROR, rejected.phase)
                assertEquals("record failed: IllegalArgumentException", rejected.detail)
                assertEquals("audio input acquisitions for gain $gain", 0, acquisitions)
            } finally {
                controller.close()
            }
        }
    }

    @Test
    fun `recording before prepare releases the unused input once`() = runBlocking {
        val input = CaptureInput()
        val controller = controller(Engine { Session() }) { input }
        try {
            assertEquals(PrivacyAsrPhase.ERROR, controller.recordUtterance().phase)
            assertEquals(0, input.startCount)
            assertEquals(1, input.releaseAttempts)
        } finally {
            controller.close()
        }
        assertEquals(1, input.releaseAttempts)
    }

    @Test
    fun `recording during prepare releases the unused input once`() = runBlocking {
        val opening = NativeCall()
        val input = CaptureInput()
        val controller = controller(Engine {
            opening.pause()
            Session()
        }) { input }
        val preparation = launch { controller.prepare() }
        try {
            withTimeout(5_000) { opening.entered.await() }
            assertEquals(PrivacyAsrPhase.ERROR, controller.recordUtterance().phase)
            assertEquals(0, input.startCount)
            assertEquals(1, input.releaseAttempts)
        } finally {
            opening.resume()
            preparation.join()
            controller.close()
        }
        assertEquals(1, input.releaseAttempts)
    }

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
    fun `meeting recording keeps six seconds of audio captured during decoding`() = runBlocking {
        assertMeetingBacklogRetained(duringDecode = true)
    }

    @Test
    fun `meeting recording keeps six seconds of audio between segments`() = runBlocking {
        assertMeetingBacklogRetained(duringDecode = false)
    }

    private suspend fun assertMeetingBacklogRetained(duringDecode: Boolean) = coroutineScope {
        val decoding = NativeCall()
        val backlogFrames = 300 // 20 ms per frame.
        val decodedSamples = mutableListOf<Int>()
        val engine = Engine { index ->
            if (index == 1) {
                Session { if (duringDecode) decoding.pause() }
            } else {
                Session(acceptFrame = { frame ->
                    decodedSamples += frame.copySamples().first().toInt()
                    if (decodedSamples.size == backlogFrames) listOf(AsrEvent.Endpoint("sample")) else emptyList()
                })
            }
        }
        val input = CaptureInput(
            speechFrames = VadEndpointConfig().minimumSpeechFrames,
            queuedSpeechFrames = backlogFrames,
        )
        var acquisitions = 0
        val controller = controller(engine) {
            acquisitions++
            input
        }
        try {
            assertEquals(PrivacyAsrPhase.READY, controller.prepare().phase)
            val first = async { controller.recordMeetingUtterance() }
            if (duringDecode) {
                withTimeout(5_000) { decoding.entered.await() }
            } else {
                assertEquals(PrivacyAsrPhase.FINAL, withTimeout(5_000) { first.await() }.phase)
                controller.releaseReview()
            }

            input.allowQueuedSpeech()
            input.awaitQueuedSpeechOrCaptureExit()
            decoding.resume()
            if (duringDecode) {
                assertEquals(PrivacyAsrPhase.FINAL, withTimeout(5_000) { first.await() }.phase)
                controller.releaseReview()
            }

            val next = withTimeout(5_000) { controller.recordMeetingUtterance() }
            assertEquals(next.detail, PrivacyAsrPhase.FINAL, next.phase)
            assertEquals((backlogFrames downTo 1).map { 2_000 + it }, decodedSamples)
            assertEquals(1, acquisitions)
            assertEquals(1, input.startCount)
            assertEquals(0, input.stopCount)
        } finally {
            decoding.resume()
            controller.close()
        }
        assertEquals(1, input.stopCount)
        assertEquals(1, input.releaseCount)
    }

    @Test
    fun `meeting overflow during decoding stops capture and preserves the completed transcript`() = runBlocking {
        val decoding = NativeCall()
        val input = CaptureInput(speechFrames = VadEndpointConfig().minimumSpeechFrames, queuedSpeechFrames = 1_501)
        val replacement = CaptureInput()
        val inputs = ArrayDeque(listOf(input, replacement))
        val engine = Engine { index -> Session { if (index == 1) decoding.pause() } }
        val controller = controller(engine) { inputs.removeFirst() }
        try {
            assertEquals(PrivacyAsrPhase.READY, controller.prepare().phase)
            val recording = async { controller.recordMeetingUtterance() }
            withTimeout(5_000) { decoding.entered.await() }
            input.allowQueuedSpeech()
            input.awaitQueuedSpeechOrCaptureExit()
            assertEquals(1, input.stopCount)
            assertFalse(recording.isCompleted)

            decoding.resume()
            val completed = withTimeout(5_000) { recording.await() }
            assertEquals(PrivacyAsrPhase.FINAL, completed.phase)
            assertEquals("sample", completed.transcript?.text)
            assertTrue(completed.detail.contains("未処理の音声は破棄されました"))
            assertEquals(1, input.releaseCount)

            controller.releaseReview()
            assertEquals(PrivacyAsrPhase.FINAL, withTimeout(5_000) { controller.recordMeetingUtterance() }.phase)
        } finally {
            decoding.resume()
            controller.close()
        }
        assertEquals(1, replacement.startCount)
        assertEquals(1, replacement.releaseCount)
        assertEquals(1, input.stopCount)
    }

    @Test
    fun `meeting overflow between segments reports lost audio and permits recording after prepare`() = runBlocking {
        val input = CaptureInput(speechFrames = VadEndpointConfig().minimumSpeechFrames, queuedSpeechFrames = 1_501)
        val replacement = CaptureInput()
        val inputs = ArrayDeque(listOf(input, replacement))
        val controller = controller(Engine { Session() }) { inputs.removeFirst() }
        try {
            assertEquals(PrivacyAsrPhase.READY, controller.prepare().phase)
            assertEquals(PrivacyAsrPhase.FINAL, withTimeout(5_000) { controller.recordMeetingUtterance() }.phase)
            controller.releaseReview()

            input.allowQueuedSpeech()
            input.awaitQueuedSpeechOrCaptureExit()
            assertEquals(1, input.stopCount)
            val interrupted = withTimeout(5_000) { controller.recordMeetingUtterance() }
            assertEquals(PrivacyAsrPhase.ERROR, interrupted.phase)
            assertTrue(interrupted.detail.contains("30秒分の上限"))
            assertEquals(1, input.releaseCount)

            assertEquals(PrivacyAsrPhase.READY, controller.prepare().phase)
            assertEquals(PrivacyAsrPhase.FINAL, withTimeout(5_000) { controller.recordMeetingUtterance() }.phase)
        } finally {
            controller.close()
        }
        assertEquals(1, replacement.startCount)
        assertEquals(1, replacement.releaseCount)
        assertEquals(1, input.stopCount)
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

    private fun controller(
        engine: Engine,
        gain: Double = 1.0,
        capture: () -> CaptureInput = { error("unexpected capture") },
    ): PrivacyLocalAsrController {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        return PrivacyLocalAsrController(
            context = app,
            audioInputGain = gain,
            engine = engine,
            preparedModel = fixtureVerifiedModel(),
            captureInputFactory = capture,
        )
    }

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

    private class Session(
        private val acceptFrame: (Pcm16Frame) -> List<AsrEvent> = { listOf(AsrEvent.Endpoint("sample")) },
        private val finishing: suspend () -> Unit = {},
    ) : AsrSession {
        @Volatile var closeCount = 0
            private set

        override suspend fun accept(frame: Pcm16Frame) = acceptFrame(frame)

        override suspend fun finish(): AsrResult {
            finishing()
            val transcript = TranscriptRevision.final(
                text = "sample",
                timing = TranscriptTiming(0, 20),
                confidence = null,
                origin = TranscriptOrigin("test-engine", "test-model", "1"),
            )
            return AsrResult(transcript.text, transcript)
        }

        override fun cancel() = Unit

        override fun close() {
            closeCount++
        }
    }

    private class CaptureInput(
        private var speechFrames: Int = 16,
        private val releaseFailures: Int = 0,
        private var queuedSpeechFrames: Int = 0,
    ) : AudioCaptureInput {
        private val stopped = CountDownLatch(1)
        private val queuedSpeechAllowed = CountDownLatch(1)
        private val captureWorker = CompletableDeferred<Thread>()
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
            if (!captureWorker.isCompleted) captureWorker.complete(Thread.currentThread())
            if (speechFrames > 0) {
                speechFrames--
                target.fill(2_000, offset, offset + 320)
                return 320
            }
            if (queuedSpeechFrames > 0) {
                check(queuedSpeechAllowed.await(10, TimeUnit.SECONDS)) { "queued speech was never enabled" }
                if (stopped.count == 0L) return -1
                target.fill((2_000 + queuedSpeechFrames).toShort(), offset, offset + 320)
                queuedSpeechFrames--
                return 320
            }
            waitingForAudio.complete(Unit)
            check(stopped.await(10, TimeUnit.SECONDS)) { "microphone was never stopped" }
            return -1
        }

        fun allowQueuedSpeech() {
            queuedSpeechAllowed.countDown()
        }

        suspend fun awaitQueuedSpeechOrCaptureExit() = withTimeout(5_000) {
            val worker = captureWorker.await()
            while (!waitingForAudio.isCompleted && worker.isAlive) delay(1)
        }

        override fun stop() {
            stopCount++
            stopped.countDown()
            queuedSpeechAllowed.countDown()
        }

        override fun release() {
            releaseAttempts++
            check(releaseAttempts > releaseFailures) { "simulated native release failure" }
            releaseCount++
        }
    }
}
