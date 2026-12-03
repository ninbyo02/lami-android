package io.github.ninbyo02.lami.infrared.atv

import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

/** Real utterance controller, only in-memory source/transport; no Android microphone or TV. */
class InlineTvVoiceSessionTest {
    @Test
    fun oneUtteranceKeepsItsTargetAndReleasesCaptureBeforeProcessingAndCompletion() {
        val h = Harness()
        lateinit var inline: InlineTvVoiceSession
        val states = mutableListOf<InlineTvVoiceState>()
        inline = h.session(onState = { next ->
            states += next
            if (next.phase == InlineTvVoicePhase.PROCESSING) {
                assertTrue(h.sources.single().closed)
                assertTrue(inline.isBusy)
                assertFalse(inline.start("other-tv"))
            }
        })
        h.finishCapture = { inline.finish() }
        try {
            assertTrue(inline.start("tv"))
            assertEquals("tv", inline.deviceId)
            h.executors.single().runNext()
            assertEquals(listOf(InlineTvVoicePhase.CONNECTING, InlineTvVoicePhase.PREPARING,
                InlineTvVoicePhase.LISTENING, InlineTvVoicePhase.PROCESSING, InlineTvVoicePhase.IDLE),
                states.map { it.phase })
            assertEquals(InlineTvVoiceOutcome.COMPLETED, inline.state.outcome)
            assertFalse(inline.isBusy)
            assertNull(inline.deviceId)
            assertTrue(h.transports.single().closed)
            assertEquals(1, h.transports.single().finishCalls)
            assertEquals(1, h.transports.single().audio.size)
            assertEquals(20 * 1024, h.transports.single().audio.single().size)
            assertEquals(listOf("tv"), h.createdTargets)
        } finally { inline.close() }
    }

    @Test
    fun processingCancelDiscardsTheFinalAudioAndNeverCompletesOrRestartsAnUtterance() {
        val h = Harness()
        lateinit var inline: InlineTvVoiceSession
        val phases = mutableListOf<InlineTvVoicePhase>()
        inline = h.session(onState = { next ->
            phases += next.phase
            if (next.phase == InlineTvVoicePhase.PROCESSING) {
                inline.cancel()
                inline.finish() // A late wall-clock completion must never undo cancellation.
                inline.cancel()
                assertFalse(inline.start("tv"))
            }
        })
        try {
            assertTrue(inline.start("tv"))
            h.executors.single().runNext()
            assertTrue(phases.contains(InlineTvVoicePhase.STOPPING))
            assertEquals(InlineTvVoiceOutcome.CANCELLED, inline.state.outcome)
            assertTrue(h.sources.single().closed)
            assertTrue(h.transports.single().closed)
            assertTrue(h.transports.single().audio.isEmpty())
            assertEquals(0, h.transports.single().finishCalls)
        } finally { inline.close() }
    }

    @Test
    fun cancellationRemainsBusyUntilUiCleanupAndOldCallbacksCannotAffectTheNextTarget() {
        val h = Harness(queuedDispatch = true)
        val inline = h.session()
        try {
            assertTrue(inline.start("first"))
            val firstCallbacks = h.callbacks.single()
            firstCallbacks.preparing()
            inline.cancel()
            firstCallbacks.failed(IOException("stale failure"))
            assertEquals(InlineTvVoicePhase.STOPPING, inline.state.phase)
            assertTrue(inline.isBusy)
            assertFalse(inline.start("second"))
            h.executors.single().runNext()
            assertTrue("Worker cleanup alone must not admit a second UI request.", inline.isBusy)
            h.drainUi()
            assertFalse(inline.isBusy)
            assertEquals(InlineTvVoiceOutcome.CANCELLED, inline.state.outcome)

            assertTrue(inline.start("second"))
            firstCallbacks.preparing(); firstCallbacks.listening()
            firstCallbacks.failed(IOException("another stale failure")); firstCallbacks.stopped()
            h.drainUi()
            assertEquals(InlineTvVoiceState(InlineTvVoicePhase.CONNECTING, "second"), inline.state)
            assertEquals("second", inline.deviceId)
            assertTrue(h.createdTargets.isEmpty())
            inline.cancel()
            h.executors.last().runNext()
            h.drainUi()
            assertFalse(inline.isBusy)
        } finally { inline.close() }
    }

    @Test
    fun closeSuppressesLateUiNotificationsAndCannotReopenCapture() {
        val h = Harness(queuedDispatch = true)
        val states = mutableListOf<InlineTvVoiceState>()
        var released = 0
        val inline = h.session(onState = { states += it }, onReleased = { released++ })
        assertTrue(inline.start("tv"))
        inline.close()
        h.callbacks.single().listening()
        h.executors.single().runNext()
        h.drainUi()
        assertEquals(listOf(InlineTvVoicePhase.CONNECTING), states.map { it.phase })
        assertEquals(InlineTvVoicePhase.IDLE, inline.state.phase)
        assertEquals(InlineTvVoiceOutcome.CANCELLED, inline.state.outcome)
        assertFalse(inline.isBusy)
        assertFalse(inline.start("tv"))
        assertTrue(h.sources.isEmpty())
        assertEquals("Closed UI must still release its exclusive session after cleanup.", 1, released)
        h.callbacks.single().stopped()
        h.drainUi()
        assertEquals("Late cleanup released another session.", 1, released)
    }

    @Test
    fun targetInvalidatedOnTheWorkerCannotConstructAMicrophoneOrDisplayAnOldFailure() {
        val valid = AtomicBoolean(true)
        val microphoneCreations = AtomicInteger()
        val ui = LinkedBlockingQueue<() -> Unit>()
        val states = mutableListOf<InlineTvVoiceState>()
        val transport = FakeTransport().apply { onConnect = { valid.set(false) } }
        val inline = InlineTvVoiceSession(
            transportFactory = { transport },
            sourceFactory = { microphoneCreations.incrementAndGet(); error("Invalid target opened capture") },
            isTargetValid = { valid.get() },
            dispatch = { ui.offer(it); Unit },
            onState = { states += it },
        )
        try {
            assertTrue(inline.start("tv"))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (inline.isBusy && System.nanoTime() < deadline) ui.poll(100, TimeUnit.MILLISECONDS)?.invoke()
            assertFalse(inline.isBusy)
            assertEquals(0, microphoneCreations.get())
            assertEquals("A target invalidated during connect received SEARCH.", 0, transport.beginCalls)
            assertTrue(transport.closed)
            assertEquals(InlineTvVoiceOutcome.CANCELLED, inline.state.outcome)
            assertNull(inline.state.failure)
            assertFalse(states.any { it.phase == InlineTvVoicePhase.LISTENING })
        } finally { inline.close() }
    }

    @Test
    fun invalidStartsAndReentrantCancellationNeverQueueAnyCapture() {
        val h = Harness()
        lateinit var inline: InlineTvVoiceSession
        inline = h.session(valid = { it == "tv" }, onState = { next ->
            if (next.phase == InlineTvVoicePhase.CONNECTING) inline.cancel()
        })
        try {
            assertFalse(inline.start("wrong"))
            assertFalse(inline.start(""))
            assertTrue(h.executors.isEmpty())
            assertFalse(inline.start("tv"))
            assertFalse(inline.isBusy)
            assertEquals(InlineTvVoiceOutcome.CANCELLED, inline.state.outcome)
            assertEquals(0, h.executors.single().tasks.size)
            assertTrue(h.sources.isEmpty())
        } finally { inline.close() }
    }

    private class Harness(val queuedDispatch: Boolean = false) {
        val executors = mutableListOf<ManualExecutor>()
        val callbacks = mutableListOf<InlineTvVoiceCallbacks>()
        val createdTargets = mutableListOf<String>()
        val transports = mutableListOf<FakeTransport>()
        val sources = mutableListOf<FakeSource>()
        private val ui = ArrayDeque<() -> Unit>()
        var finishCapture: (() -> Unit)? = null
        fun drainUi() { while (ui.isNotEmpty()) ui.removeFirst().invoke() }
        fun session(valid: (String) -> Boolean = { true }, onState: (InlineTvVoiceState) -> Unit = {}, onReleased: () -> Unit = {}) =
            InlineTvVoiceSession(valid, { if (queuedDispatch) ui.addLast(it) else it() }, onState, onReleased) { id, cb ->
                callbacks += cb
                val queue = ManualExecutor().also { executors += it }
                val transport = FakeTransport()
                val source = FakeSource()
                lateinit var controller: AtvVoiceController
                source.onRead = {
                    val finish = finishCapture
                    if (finish != null) finish() else controller.stop(finishUtterance = true)
                }
                controller = AtvVoiceController(
                    transportFactory = { createdTargets += id; transports += transport; transport },
                    sourceFactory = { sources += source; source },
                    onListening = cb.listening,
                    onFailure = cb.failed,
                    onStopped = cb.stopped,
                    executor = queue,
                    onProcessing = cb.processing,
                    onStartingVoice = cb.preparing,
                )
                controller
            }
    }

    private class FakeTransport : AtvVoiceTransport {
        @Volatile var closed = false
        @Volatile private var active = false
        var onConnect: () -> Unit = {}
        val audio = mutableListOf<ByteArray>()
        var finishCalls = 0
        var beginCalls = 0
        override val isVoiceActive: Boolean get() = active && !closed
        override fun connect() = onConnect()
        override fun beginVoice() { check(!closed); beginCalls++; active = true }
        override fun sendAudio(pcm: ByteArray) { check(isVoiceActive); audio += pcm.copyOf() }
        override fun finishVoice() { check(isVoiceActive); finishCalls++; endVoice() }
        override fun endVoice() { active = false }
        override fun close() { closed = true; active = false }
    }

    private class FakeSource : AtvVoiceSource {
        var closed = false
        private var stopped = false
        var onRead: () -> Unit = {}
        override fun start() { check(!stopped) }
        override fun read(buffer: ByteArray): Int {
            if (stopped) return 0
            buffer.fill(1)
            onRead()
            return buffer.size
        }
        override fun stop() { stopped = true }
        override fun close() { stopped = true; closed = true }
    }

    private class ManualExecutor : AbstractExecutorService() {
        val tasks = ArrayDeque<Runnable>()
        private var stopped = false
        override fun execute(command: Runnable) { check(!stopped); tasks.addLast(command) }
        fun runNext() = tasks.removeFirst().run()
        override fun shutdown() { stopped = true }
        override fun shutdownNow(): MutableList<Runnable> { stopped = true; return tasks.toMutableList().also { tasks.clear() } }
        override fun isShutdown() = stopped
        override fun isTerminated() = stopped && tasks.isEmpty()
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = isTerminated
    }
}
