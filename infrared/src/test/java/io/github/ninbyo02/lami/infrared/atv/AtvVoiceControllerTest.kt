package io.github.ninbyo02.lami.infrared.atv

import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

/** No real audio source, socket, TV, or recognition service is used here. */
class AtvVoiceControllerTest {
    @Test
    fun releaseFlushesOnlyCapturedPcmAfterTvReadinessAndStopsCaptureImmediately() {
        val events = mutableListOf<String>()
        val queue = ManualExecutor()
        val transport = FakeTransport(events)
        val source = FakeSource(events)
        val errors = mutableListOf<Throwable>()
        var listening = 0
        var stopped = 0
        lateinit var controller: AtvVoiceController
        source.readAction = { bytes ->
            assertTrue(controller.isListening)
            bytes.fill(0x51, toIndex = 320)
            controller.stop()
            assertTrue(source.stopped)
            assertFalse(controller.isListening)
            assertTrue(controller.isBusy)
            320
        }
        controller = AtvVoiceController({ transport }, {
            assertTrue("A microphone was created before TV voice readiness.", transport.isVoiceActive)
            events += "source.create"
            source
        }, { listening++ }, { errors += it }, { stopped++ }, queue,
            onStartingVoice = {
                assertFalse("Starting-voice callback arrived after TV voice readiness.", transport.isVoiceActive)
                assertFalse("Starting-voice callback arrived after microphone creation.", "source.create" in events)
                assertFalse("Starting-voice callback arrived after microphone start.", "source.start" in events)
                events += "startingVoice"
            })
        assertTrue(controller.start())
        assertTrue(controller.isBusy)
        assertFalse(controller.start())
        assertTrue(events.isEmpty())
        queue.runNext()
        assertEquals(listOf("connect", "startingVoice", "begin", "source.create", "source.start"), events.take(5))
        assertEquals(1, listening)
        assertEquals(1, stopped)
        assertTrue(errors.isEmpty())
        assertFalse(controller.isBusy)
        assertTrue(source.closed)
        assertTrue(transport.closed)
        assertEquals(1, transport.endCalls)
        assertEquals(1, transport.audio.size)
        assertEquals(20480, transport.audio.single().size)
        assertTrue(transport.audio.single().take(320).all { it == 0x51.toByte() })
        assertTrue(transport.audio.single().drop(320).all { it == 0.toByte() })
        controller.close()
    }

    @Test
    fun finalPaddingNeverReplaysOldAudioFromAReusedBuffer() {
        val queue = ManualExecutor()
        val transport = FakeTransport()
        val source = FakeSource()
        var reads = 0
        lateinit var controller: AtvVoiceController
        source.readAction = { bytes ->
            reads++
            if (reads <= 64) {
                bytes.fill(0x11)
                bytes.size
            } else {
                bytes.fill(0x62, toIndex = 100)
                controller.stop()
                100
            }
        }
        controller = controller(queue, transport, source)
        controller.start()
        queue.runNext()
        assertEquals(2, transport.audio.size)
        assertEquals(20480, transport.audio[0].size)
        assertTrue(transport.audio[0].all { it == 0x11.toByte() })
        assertEquals(20480, transport.audio[1].size)
        assertTrue(transport.audio[1].take(100).all { it == 0x62.toByte() })
        assertTrue("Old PCM was used instead of silence padding.", transport.audio[1].drop(100).all { it == 0.toByte() })
        controller.close()
    }

    @Test
    fun releasingBeforeQueuedWorkCreatesNeitherTransportNorMicrophone() {
        val queue = ManualExecutor()
        var stopped = 0
        val controller = AtvVoiceController({ error("Cancelled queued work created a transport") },
            { error("Cancelled queued work created a microphone") }, {}, { throw AssertionError(it) }, { stopped++ }, queue)
        assertTrue(controller.start())
        controller.stop()
        assertTrue(controller.isBusy)
        assertFalse(controller.start())
        queue.runNext()
        assertEquals(1, stopped)
        assertFalse(controller.isBusy)
        controller.close()
    }

    @Test
    fun cancellingDuringConnectionCannotStartVoiceOrCaptureWhenConnectionReturnsLate() {
        val queue = ManualExecutor()
        val transport = FakeTransport()
        val errors = mutableListOf<Throwable>()
        var stopped = 0
        lateinit var controller: AtvVoiceController
        transport.connectAction = {
            controller.stop(finishUtterance = false)
            assertTrue(transport.closed)
            assertTrue(controller.isBusy)
            assertFalse(controller.start())
        }
        controller = AtvVoiceController({ transport }, { error("Microphone created after cancellation") },
            { error("Listening callback after cancellation") }, { errors += it }, { stopped++ }, queue,
            onStartingVoice = { error("Starting-voice callback after connection cancellation") })
        controller.start()
        queue.runNext()
        assertEquals(0, transport.beginCalls)
        assertEquals(0, transport.endCalls)
        assertTrue(transport.audio.isEmpty())
        assertTrue(errors.isEmpty())
        assertEquals(1, stopped)
        assertFalse(controller.isBusy)
        controller.close()
    }

    @Test
    fun cancellationFromStartingVoiceCallbackCannotBeginVoiceOrCreateTheMicrophone() {
        val queue = ManualExecutor()
        val transport = FakeTransport()
        var starting = 0
        var stopped = 0
        lateinit var controller: AtvVoiceController
        controller = AtvVoiceController({ transport }, { error("Microphone created after cancellation") },
            {}, { throw AssertionError(it) }, { stopped++ }, queue,
            onStartingVoice = {
                starting++
                assertTrue(controller.isBusy)
                assertFalse(controller.isListening)
                assertEquals(0, transport.beginCalls)
                controller.stop(finishUtterance = false)
            })
        controller.start()
        queue.runNext()
        assertEquals(1, starting)
        assertEquals(1, stopped)
        assertEquals(0, transport.beginCalls)
        assertTrue(transport.closed)
        assertFalse(controller.isBusy)
        controller.close()
    }

    @Test
    fun cancelledConnectionDoesNotPublishTheNextGenerationsStartingVoiceStage() {
        val queue = ManualExecutor()
        val first = FakeTransport()
        val second = FakeTransport()
        var factories = 0
        var starting = 0
        var stopped = 0
        lateinit var controller: AtvVoiceController
        val lateConnection = object : AtvVoiceTransport by first {
            // Deliberately return successfully after close, as a late connection completion
            // could do. The controller must reject this old session before its callback.
            override fun connect() { controller.stop(finishUtterance = false) }
        }
        controller = AtvVoiceController({ if (factories++ == 0) lateConnection else second },
            { error("Microphone created after cancellation") }, {}, { throw AssertionError(it) }, { stopped++ }, queue,
            onStartingVoice = {
                assertEquals(2, factories)
                assertTrue(first.closed)
                starting++
                controller.stop(finishUtterance = false)
            })
        controller.start()
        queue.runNext()
        assertEquals(0, starting)
        assertTrue(controller.start())
        queue.runNext()
        assertEquals(1, starting)
        assertEquals(2, stopped)
        assertEquals(0, first.beginCalls)
        assertEquals(0, second.beginCalls)
        assertTrue(second.closed)
        controller.close()
    }

    @Test
    fun releasingDuringVoiceHandshakeClosesItAndNeverCreatesTheMicrophone() {
        val queue = ManualExecutor()
        val transport = FakeTransport()
        lateinit var controller: AtvVoiceController
        transport.beginAction = { controller.stop() }
        controller = AtvVoiceController({ transport }, { error("A late voice begin opened the microphone") },
            {}, { throw AssertionError(it) }, {}, queue)
        controller.start()
        queue.runNext()
        assertTrue(transport.closed)
        assertTrue(transport.audio.isEmpty())
        assertFalse(controller.isBusy)
        controller.close()
    }

    @Test
    fun cancellingWhileCreatingOrStartingTheSourceCannotPublishListeningOrPayload() {
        for (atFactory in listOf(true, false)) {
            val queue = ManualExecutor()
            val transport = FakeTransport()
            val source = FakeSource()
            var listening = 0
            lateinit var controller: AtvVoiceController
            if (!atFactory) source.startAction = { controller.stop(finishUtterance = false) }
            controller = AtvVoiceController({ transport }, {
                if (atFactory) controller.stop(finishUtterance = false)
                source
            }, { listening++ }, { throw AssertionError(it) }, {}, queue)
            controller.start()
            queue.runNext()
            assertEquals(0, listening)
            assertEquals(0, source.reads)
            assertTrue(source.closed)
            assertTrue(transport.closed)
            assertTrue(transport.audio.isEmpty())
            assertFalse(controller.isBusy)
            controller.close()
        }
    }

    @Test
    fun cancellationDiscardsPendingAndInFlightReadPcmAndCannotBeChangedByALateUp() {
        val queue = ManualExecutor()
        val transport = FakeTransport()
        val source = FakeSource()
        lateinit var controller: AtvVoiceController
        source.readAction = { bytes ->
            bytes.fill(0x21)
            if (source.reads == 2) {
                controller.stop(finishUtterance = false)
                controller.stop(finishUtterance = true)
                assertTrue(source.stopped)
                assertTrue(transport.closed)
            }
            bytes.size
        }
        controller = controller(queue, transport, source)
        controller.start()
        queue.runNext()
        assertEquals(2, source.reads)
        assertTrue(transport.audio.isEmpty())
        assertEquals(0, transport.endCalls)
        assertFalse(controller.isBusy)
        controller.close()
    }

    @Test
    fun cancellationDuringABlockingWriteDrainsOnlyThatReservedPayload() {
        val queue = ManualExecutor()
        val transport = FakeTransport()
        val source = FakeSource().apply { readAction = { bytes -> bytes.fill(0x33); bytes.size } }
        lateinit var controller: AtvVoiceController
        transport.sendAction = {
            controller.stop(finishUtterance = false)
            assertTrue(controller.isBusy)
        }
        controller = controller(queue, transport, source)
        controller.start()
        queue.runNext()
        assertEquals(1, transport.audio.size)
        assertEquals(64, source.reads)
        assertTrue(source.closed)
        assertTrue(transport.closed)
        assertFalse(controller.isBusy)
        controller.close()
    }

    @Test
    fun captureFailureClosesResourcesWithoutRetryAndAnotherExplicitPressCanStart() {
        val queue = ManualExecutor()
        val firstTransport = FakeTransport()
        val firstSource = FakeSource()
        val failure = IOException("fake microphone failure")
        firstSource.readAction = { throw failure }
        val secondTransport = FakeTransport()
        val secondSource = FakeSource()
        var stopped = 0
        var generation = 0
        val errors = mutableListOf<Throwable>()
        lateinit var controller: AtvVoiceController
        secondSource.readAction = { controller.stop(); 0 }
        controller = AtvVoiceController({ if (generation++ == 0) firstTransport else secondTransport },
            { if (generation == 1) firstSource else secondSource }, {}, { errors += it }, { stopped++ }, queue)
        controller.start()
        queue.runNext()
        assertEquals(listOf(failure), errors)
        assertTrue(firstSource.closed)
        assertTrue(firstTransport.closed)
        assertEquals(1, firstSource.reads)
        assertFalse(controller.isBusy)
        assertTrue(controller.start())
        queue.runNext()
        assertEquals(2, stopped)
        assertEquals(1, secondSource.reads)
        assertTrue(secondSource.closed)
        controller.close()
    }

    @Test
    fun normalTvVoiceEndStopsCaptureWithoutErrorButReaderFailureIsReported() {
        for (failed in listOf(false, true)) {
            val queue = ManualExecutor()
            val transport = FakeTransport()
            val source = FakeSource()
            val failure = IOException("fake control reader EOF")
            source.readAction = { bytes ->
                bytes.fill(0x44)
                transport.active = false
                if (failed) transport.readerFailure = failure
                bytes.size
            }
            val errors = mutableListOf<Throwable>()
            val controller = controller(queue, transport, source, onFailure = { errors += it })
            controller.start()
            queue.runNext()
            assertEquals(if (failed) listOf(failure) else emptyList<Throwable>(), errors)
            assertTrue(transport.audio.isEmpty())
            assertTrue(source.stopped)
            assertTrue(source.closed)
            assertFalse(controller.isBusy)
            controller.close()
        }
    }

    @Test
    fun transportEndingBeforeMicrophoneCreationNeverOpensCapture() {
        val queue = ManualExecutor()
        val transport = FakeTransport().apply { beginAction = { active = false } }
        val controller = AtvVoiceController({ transport }, { error("A finished TV session created capture") },
            {}, { throw AssertionError(it) }, {}, queue)
        controller.start()
        queue.runNext()
        assertFalse(controller.isBusy)
        assertTrue(transport.closed)
        controller.close()
    }

    @Test
    fun lifecycleCancellationDuringVoiceEndDoesNotReportItsExpectedCloseAsAFailure() {
        val queue = ManualExecutor()
        val transport = FakeTransport()
        val source = FakeSource()
        val errors = mutableListOf<Throwable>()
        lateinit var controller: AtvVoiceController
        source.readAction = { controller.stop(); 0 }
        transport.endAction = {
            controller.stop(finishUtterance = false)
            throw IOException("fake end write interrupted by lifecycle cancellation")
        }
        controller = controller(queue, transport, source, onFailure = { errors += it })
        controller.start()
        queue.runNext()
        assertTrue(errors.isEmpty())
        assertTrue(source.closed)
        assertTrue(transport.closed)
        assertFalse(controller.isBusy)
        controller.close()
    }

    @Test
    fun invalidPcmLengthAndFailedFinalFlushEndTheSessionAndNeverRetry() {
        for (badRead in listOf(true, false)) {
            val queue = ManualExecutor()
            val transport = FakeTransport()
            val source = FakeSource()
            var errors = 0
            lateinit var controller: AtvVoiceController
            source.readAction = { bytes ->
                bytes.fill(0x55)
                if (badRead) 319 else { controller.stop(); 100 }
            }
            if (!badRead) transport.sendAction = { throw IOException("fake final write failure") }
            controller = controller(queue, transport, source, onFailure = { errors++ })
            controller.start()
            queue.runNext()
            assertEquals(1, errors)
            assertEquals(1, source.reads)
            assertTrue(source.closed)
            assertTrue(transport.closed)
            assertFalse(controller.isBusy)
            controller.close()
        }
    }

    @Test
    fun rejectedSchedulingAndCloseNotifyOnceAndCannotRestartRecording() {
        val rejected = ManualExecutor().apply { reject = true }
        var errors = 0
        var stopped = 0
        val controller = AtvVoiceController({ error("Rejected work created transport") },
            { error("Rejected work created capture") }, {}, { errors++ }, { stopped++ }, rejected)
        assertTrue(controller.start())
        assertEquals(1, errors)
        assertEquals(1, stopped)
        assertFalse(controller.isBusy)
        controller.close()
        assertFalse(controller.start())

        val queued = ManualExecutor()
        val closed = AtvVoiceController({ error("Closed queued work created transport") },
            { error("Closed queued work created capture") }, {}, { throw AssertionError(it) }, { stopped++ }, queued)
        closed.start()
        closed.close()
        queued.runNext()
        assertEquals(2, stopped)
        assertFalse(closed.isBusy)
        assertFalse(closed.start())
    }

    @Test
    fun stoppingUnblocksAReadOnAnotherThreadAndRetainsBusyUntilCleanupDrains() {
        val reading = CountDownLatch(1)
        val sourceStopped = CountDownLatch(1)
        val allowReadToReturn = CountDownLatch(1)
        val done = CountDownLatch(1)
        val source = object : AtvVoiceSource {
            override fun start() = Unit
            override fun read(buffer: ByteArray): Int {
                reading.countDown()
                check(sourceStopped.await(2, TimeUnit.SECONDS))
                check(allowReadToReturn.await(2, TimeUnit.SECONDS))
                return 0
            }
            override fun stop() { sourceStopped.countDown() }
            override fun close() = Unit
        }
        val transport = FakeTransport()
        val errors = mutableListOf<Throwable>()
        val controller = AtvVoiceController({ transport }, { source }, {}, { synchronized(errors) { errors += it } }, { done.countDown() })
        try {
            assertTrue(controller.start())
            assertTrue(reading.await(2, TimeUnit.SECONDS))
            controller.stop(finishUtterance = false)
            assertTrue(sourceStopped.await(0, TimeUnit.SECONDS))
            assertTrue(transport.closed)
            assertTrue(controller.isBusy)
            assertFalse(controller.start())
            allowReadToReturn.countDown()
            assertTrue(done.await(2, TimeUnit.SECONDS))
            assertFalse(controller.isBusy)
            assertTrue(synchronized(errors) { errors.isEmpty() })
            assertTrue(transport.audio.isEmpty())
        } finally {
            allowReadToReturn.countDown()
            controller.close()
        }
    }

    @Test
    fun gracefulReleaseDeadlineClosesAStalledWriteWithoutRetryOrDuplicateNotification() {
        val queue = ManualExecutor()
        val transport = FakeTransport()
        val source = FakeSource()
        val socketClosed = CountDownLatch(1)
        val errors = mutableListOf<Throwable>()
        var stopped = 0
        lateinit var controller: AtvVoiceController
        source.readAction = { bytes ->
            bytes.fill(0x28)
            bytes.size
        }
        transport.closeAction = { socketClosed.countDown() }
        transport.sendAction = {
            // Release while the write is already in progress, so scheduler load cannot make
            // the deadline fire before this test has entered its deliberately blocked send.
            controller.stop()
            assertTrue(source.stopped)
            assertTrue(controller.isBusy)
            assertTrue("The graceful stop watchdog did not close the stalled transport.",
                socketClosed.await(1, TimeUnit.SECONDS))
            throw IOException("fake TLS write unblocked by close")
        }
        controller = AtvVoiceController({ transport }, { source }, {}, { errors += it },
            { stopped++ }, queue, stopTimeoutMillis = 20L)
        try {
            assertTrue(controller.start())
            queue.runNext()
            assertEquals(1, transport.audio.size) // One reserved write; never retried after close.
            assertTrue(transport.closed)
            assertTrue(source.stopped)
            assertTrue(source.closed)
            assertEquals(1, errors.size)
            assertTrue(errors.single().message.orEmpty().contains("タイムアウト"))
            assertEquals(1, stopped)
            assertFalse(controller.isBusy)
            controller.close()
            assertEquals(1, stopped)
        } finally { controller.close() }
    }

    @Test
    fun anOldGracefulDeadlineCannotCloseANewHeldSession() {
        val queue = ManualExecutor()
        val firstTransport = FakeTransport()
        val firstSource = FakeSource()
        val secondTransport = FakeTransport()
        val readingSecond = CountDownLatch(1)
        val releaseSecondRead = CountDownLatch(1)
        val secondClosed = CountDownLatch(1)
        val stoppedSecond = CountDownLatch(1)
        var generation = 0
        var stopped = 0
        val errors = mutableListOf<Throwable>()
        lateinit var controller: AtvVoiceController
        firstSource.readAction = { controller.stop(); 0 }
        val secondSource = object : AtvVoiceSource {
            override fun start() = Unit
            override fun read(buffer: ByteArray): Int {
                readingSecond.countDown()
                check(releaseSecondRead.await(2, TimeUnit.SECONDS))
                return 0
            }
            override fun stop() { releaseSecondRead.countDown() }
            override fun close() = Unit
        }
        secondTransport.closeAction = { secondClosed.countDown() }
        controller = AtvVoiceController({ if (generation++ == 0) firstTransport else secondTransport },
            { if (generation == 1) firstSource else secondSource }, {}, { synchronized(errors) { errors += it } },
            { stopped++; if (stopped == 2) stoppedSecond.countDown() }, queue, stopTimeoutMillis = 30L)
        var worker: Thread? = null
        try {
            controller.start()
            queue.runNext()
            assertEquals(1, stopped)
            assertFalse(controller.isBusy)
            assertTrue(controller.start())
            worker = Thread { queue.runNext() }.apply { start() }
            assertTrue(readingSecond.await(2, TimeUnit.SECONDS))
            assertFalse("A deadline from the previous utterance closed the new session.",
                secondClosed.await(120, TimeUnit.MILLISECONDS))
            assertTrue(controller.isBusy)
            assertFalse(secondTransport.closed)
            controller.stop(finishUtterance = false)
            assertTrue(stoppedSecond.await(2, TimeUnit.SECONDS))
            assertEquals(2, stopped)
            assertFalse(controller.isBusy)
            assertTrue(synchronized(errors) { errors.isEmpty() })
        } finally {
            releaseSecondRead.countDown()
            controller.close()
            worker?.join(2_000)
        }
    }

    @Test
    fun onePhraseStreamsLiveThenReleasesMicrophoneBeforeProcessingAndFinalTail() {
        val queue = ManualExecutor()
        val transport = FakeTransport()
        val source = FakeSource()
        val errors = mutableListOf<Throwable>()
        var processing = 0
        var stopped = 0
        lateinit var controller: AtvVoiceController
        source.readAction = { bytes -> fillPcm(bytes, if (source.reads <= 30) 2000 else 0); bytes.size }
        transport.sendAction = {
            if (transport.audio.size == 1) assertFalse("Live audio was held until finalization.", source.closed)
            else { assertTrue(source.closed); assertEquals(1, processing) }
        }
        controller = AtvVoiceController({ transport }, { source }, {}, { errors += it }, { stopped++ }, queue,
            onProcessing = {
                assertTrue(source.stopped && source.closed)
                assertTrue(controller.isBusy && controller.isProcessing)
                assertFalse(controller.isListening)
                processing++
            }, utteranceConfig = AtvUtteranceConfig())
        controller.start()
        queue.runNext()
        assertEquals(80, source.reads) // 600 ms speech plus exactly one second of silence.
        assertEquals(2, transport.audio.size)
        assertTrue(transport.audio.all { it.size == 20480 })
        assertEquals(1, processing)
        assertEquals(1, transport.endCalls)
        assertEquals(1, stopped)
        assertTrue(errors.isEmpty())
        assertFalse(controller.isBusy)
        // The first captured sample is streamed, without an onset gate or a replayed pre-roll.
        assertEquals(2000, sample(transport.audio.first(), 0))
        assertTrue(transport.audio[1].all { it == 0.toByte() })
        controller.close()
    }

    @Test
    fun noSpeechAndHardLimitsStopCaptureWithDistinctOutcomes() {
        for (silent in listOf(true, false)) {
            val queue = ManualExecutor()
            val transport = FakeTransport()
            val source = FakeSource()
            source.readAction = { bytes -> fillPcm(bytes, if (silent) 0 else 2000); bytes.size }
            val errors = mutableListOf<Throwable>()
            var processing = 0
            val config = if (silent) AtvUtteranceConfig() else AtvUtteranceConfig(
                noSpeechTimeoutMillis = 400, hardLimitMillis = 400)
            val controller = AtvVoiceController({ transport }, { source }, {}, { errors += it }, {}, queue,
                onProcessing = { assertTrue(source.closed); processing++ }, utteranceConfig = config)
            controller.start()
            queue.runNext()
            assertEquals(if (silent) 500 else 20, source.reads)
            assertTrue(source.closed)
            assertFalse(controller.isBusy)
            assertEquals(if (silent) 0 else 1, processing)
            assertEquals(if (silent) 0 else 1, transport.endCalls)
            if (silent) {
                assertEquals(1, errors.size)
                assertTrue(errors.single().message.orEmpty().contains("声を確認できなかった"))
                assertTrue(transport.audio.all { bytes -> bytes.all { it == 0.toByte() } })
            } else {
                assertTrue(errors.isEmpty())
                assertEquals(1, transport.audio.size)
            }
            controller.close()
        }
    }

    @Test
    fun tvEndingBeforeConfirmedSpeechReportsRetryButAfterSpeechCleansUpNormally() {
        for (early in listOf(true, false)) {
            val queue = ManualExecutor()
            val transport = FakeTransport()
            val source = FakeSource()
            val endAt = if (early) 5 else 70
            source.readAction = { bytes ->
                fillPcm(bytes, 2000)
                if (source.reads == endAt) transport.active = false
                bytes.size
            }
            val errors = mutableListOf<Throwable>()
            val controller = AtvVoiceController({ transport }, { source }, {}, { errors += it }, {}, queue,
                utteranceConfig = AtvUtteranceConfig())
            controller.start()
            queue.runNext()
            assertEquals(endAt, source.reads)
            assertTrue(source.closed)
            assertFalse(controller.isBusy)
            assertEquals(0, transport.endCalls) // Server already ended; do not restart or finalize it.
            if (early) {
                assertEquals(1, errors.size)
                assertEquals("TVの音声受付が終了しました。もう一度お試しください。", errors.single().message)
                assertTrue(transport.audio.isEmpty())
            } else {
                assertTrue(errors.isEmpty())
                assertEquals(1, transport.audio.size)
            }
            controller.close()
        }
    }

    @Test
    fun partialAudioReadsAreEndpointedWithoutChangingTheLiveSampleSequence() {
        val queue = ManualExecutor()
        val transport = FakeTransport()
        val source = FakeSource()
        source.readAction = { bytes ->
            fillPcm(bytes, if (source.reads <= 20) -2000 else 0, count = 160)
            160
        }
        val errors = mutableListOf<Throwable>()
        val controller = AtvVoiceController({ transport }, { source }, {}, { errors += it }, {}, queue,
            utteranceConfig = AtvUtteranceConfig())
        controller.start()
        queue.runNext()
        assertEquals(120, source.reads) // 200 ms speech + 1000 ms silence in 10 ms reads.
        assertEquals(1, transport.audio.size)
        val pcm = transport.audio.single()
        assertEquals(20480, pcm.size)
        assertTrue((0 until 1600).all { sample(pcm, it) == -2000 })
        assertTrue(pcm.drop(3200).all { it == 0.toByte() })
        assertTrue(errors.isEmpty())
        controller.close()
    }

    @Test
    fun stoppingAndroidSourceBeforeStartCannotOpenAMicrophoneEvenOnTheJvm() {
        val source = AndroidMicrophoneSource()
        source.stop()
        source.start() // Android stub calls would throw if start reached AudioRecord creation.
        assertEquals(0, source.read(ByteArray(320)))
        source.close()
        source.start()
    }

    private fun controller(
        queue: ManualExecutor,
        transport: FakeTransport,
        source: FakeSource,
        onFailure: (Throwable) -> Unit = { throw AssertionError(it) },
    ) = AtvVoiceController({ transport }, { source }, {}, onFailure, {}, queue)

    private fun fillPcm(bytes: ByteArray, amplitude: Int, count: Int = bytes.size) {
        for (offset in 0 until count step 2) {
            bytes[offset] = amplitude.toByte()
            bytes[offset + 1] = (amplitude shr 8).toByte()
        }
    }

    private fun sample(bytes: ByteArray, index: Int): Int =
        ((bytes[index * 2].toInt() and 0xff) or (bytes[index * 2 + 1].toInt() shl 8)).toShort().toInt()

    private class FakeTransport(private val events: MutableList<String> = mutableListOf()) : AtvVoiceTransport {
        var active = false
        var closed = false
        var beginCalls = 0
        var endCalls = 0
        var readerFailure: Throwable? = null
        var connectAction: (() -> Unit)? = null
        var beginAction: (() -> Unit)? = null
        var sendAction: (() -> Unit)? = null
        var endAction: (() -> Unit)? = null
        var closeAction: (() -> Unit)? = null
        val audio = mutableListOf<ByteArray>()
        override val isVoiceActive: Boolean get() = active && !closed
        override val failure: Throwable? get() = readerFailure
        override fun connect() { events += "connect"; connectAction?.invoke(); checkOpen() }
        override fun beginVoice() { checkOpen(); beginCalls++; active = true; events += "begin"; beginAction?.invoke(); checkOpen() }
        override fun sendAudio(pcm: ByteArray) {
            checkOpen()
            check(active)
            assertEquals(20480, pcm.size)
            audio += pcm.copyOf()
            events += "audio"
            sendAction?.invoke()
        }
        override fun endVoice() { endCalls++; active = false; events += "end"; endAction?.invoke() }
        override fun close() { closed = true; active = false; events += "transport.close"; closeAction?.invoke() }
        private fun checkOpen() { if (closed) throw IOException("fake closed transport") }
    }

    private class FakeSource(private val events: MutableList<String> = mutableListOf()) : AtvVoiceSource {
        var stopped = false
        var closed = false
        var reads = 0
        var startAction: (() -> Unit)? = null
        var readAction: ((ByteArray) -> Int)? = null
        override fun start() { if (!stopped && !closed) { events += "source.start"; startAction?.invoke() } }
        override fun read(buffer: ByteArray): Int { reads++; check(!closed); return checkNotNull(readAction)(buffer) }
        override fun stop() { stopped = true; events += "source.stop" }
        override fun close() { stopped = true; closed = true; events += "source.close" }
    }

    private class ManualExecutor : AbstractExecutorService() {
        private val tasks = ArrayDeque<Runnable>()
        private var shutDown = false
        var reject = false
        override fun execute(command: Runnable) {
            if (reject || shutDown) throw RejectedExecutionException("fake rejected executor")
            tasks.add(command)
        }
        fun runNext() { checkNotNull(tasks.poll()) { "No queued voice session" }.run() }
        override fun shutdown() { shutDown = true }
        override fun shutdownNow(): MutableList<Runnable> { shutDown = true; return tasks.toMutableList().also { tasks.clear() } }
        override fun isShutdown() = shutDown
        override fun isTerminated() = shutDown && tasks.isEmpty()
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = isTerminated
    }
}
