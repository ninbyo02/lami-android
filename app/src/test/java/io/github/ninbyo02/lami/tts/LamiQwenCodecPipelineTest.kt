package io.github.ninbyo02.lami.tts

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LamiQwenCodecPipelineTest {
    @Test
    fun nextCodecStartsBeforeThePreviousWaveformTailButDecoderResetsStaySerial() = runTest {
        val releaseTail = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        var decoderOwners = 0
        val job = launch {
            streamQwenCodecPipeline(
                inputs = flowOf("first", "second"),
                generate = { sequence, _, emit ->
                    events += "generate:$sequence"
                    emit(frame(sequence))
                },
                consume = { sequence, _, feed ->
                    assertEquals(0, decoderOwners++)
                    events += "reset:$sequence"
                    feed.forward { events += "pcm:$sequence" }
                    if (sequence == 0L) {
                        events += "tail-wait"
                        releaseTail.await()
                    }
                    events += "tail-done:$sequence"
                    decoderOwners--
                },
                checkActive = {},
                producerContext = StandardTestDispatcher(testScheduler),
            )
        }
        runCurrent()
        assertTrue(events.contains("tail-wait"))
        assertTrue(events.contains("generate:1"))
        assertFalse(events.contains("tail-done:0"))
        assertFalse(events.contains("reset:1"))

        releaseTail.complete(Unit)
        job.join()
        assertEquals(listOf("reset:0", "reset:1"), events.filter { it.startsWith("reset:") })
        assertTrue(events.indexOf("tail-done:0") < events.indexOf("reset:1"))
        assertEquals(0, decoderOwners)
    }

    @Test
    fun bookMajorCodesAndPcmProxyStayBitwiseIdenticalIncludingSourceMutation() = runTest {
        val expected = codes(startFrame = 0, frames = 17)
        val pcmBits = mutableListOf<Int>()
        val packetClocks = mutableListOf<Long>()
        var reconstructed = longArrayOf()
        var completedClock = -1L
        streamQwenCodecPipeline(
            inputs = flowOf("one"),
            generate = { sequence, input, emit ->
                assertEquals(0L, sequence)
                assertEquals("one", input)
                for ((start, count) in listOf(0 to 8, 8 to 8, 16 to 1)) {
                    delay(1)
                    val source = codes(start, count)
                    emit(source)
                    source.fill(-1)
                }
            },
            consume = { _, _, feed ->
                reconstructed = feed.forward { packet ->
                    pcmBits += pcmProxyBits(packet).toList()
                    packetClocks += feed.lastBatchProducedNanos
                }
                assertTrue(feed.fullyConsumed)
                completedClock = feed.completedNanos
            },
            checkActive = {},
            nowNanos = { testScheduler.currentTime * 1_000_000 },
            producerContext = StandardTestDispatcher(testScheduler),
        )
        assertArrayEquals(expected, reconstructed)
        assertArrayEquals(pcmProxyBits(expected), pcmBits.toIntArray())
        assertEquals(listOf(1_000_000L, 2_000_000L, 3_000_000L), packetClocks)
        assertEquals(3_000_000L, completedClock)
        assertEquals(3L, testScheduler.currentTime)
    }

    @Test
    fun theFollowingSegmentHasOnlyTwoQueuedPacketsAndOneBlockedSender() = runTest {
        val releaseTail = CompletableDeferred<Unit>()
        val attempts = mutableListOf<Int>()
        val accepted = mutableListOf<Int>()
        val started = mutableListOf<Long>()
        val consumed = mutableListOf<Long>()
        val job = launch {
            streamQwenCodecPipeline(
                inputs = flowOf(0, 1, 2),
                generate = { sequence, _, emit ->
                    started += sequence
                    if (sequence == 1L) {
                        repeat(4) { batch ->
                            attempts += batch
                            emit(codes(batch * 8, 8))
                            accepted += batch
                        }
                    } else {
                        emit(frame(sequence))
                    }
                },
                consume = { sequence, _, feed ->
                    feed.forward { consumed += sequence }
                    if (sequence == 0L) releaseTail.await()
                },
                checkActive = {},
                producerContext = StandardTestDispatcher(testScheduler),
            )
        }
        runCurrent()
        assertEquals(listOf(0L, 1L), started)
        assertEquals(listOf(0, 1, 2), attempts)
        assertEquals(listOf(0, 1), accepted)
        assertEquals(listOf(0L), consumed)

        releaseTail.complete(Unit)
        job.join()
        assertEquals(listOf(0, 1, 2, 3), accepted)
        assertEquals(listOf(0L, 1L, 1L, 1L, 1L, 2L), consumed)
    }

    @Test
    fun onlyOneFollowingSegmentCanStartWhileTheCurrentWaveformTailIsBlocked() = runTest {
        val releaseTail = CompletableDeferred<Unit>()
        val started = mutableListOf<Long>()
        val decoded = mutableListOf<Long>()
        val job = launch {
            streamQwenCodecPipeline(
                inputs = flowOf("zero", "one", "two", "three"),
                generate = { sequence, _, emit ->
                    started += sequence
                    emit(frame(sequence))
                },
                consume = { sequence, _, feed ->
                    feed.forward { decoded += sequence }
                    if (sequence == 0L) releaseTail.await()
                },
                checkActive = {},
                producerContext = StandardTestDispatcher(testScheduler),
            )
        }
        runCurrent()
        assertEquals(listOf(0L, 1L), started)
        assertEquals(listOf(0L), decoded)
        releaseTail.complete(Unit)
        job.join()
        assertEquals(listOf(0L, 1L, 2L, 3L), started)
        assertEquals(started, decoded)
    }

    @Test
    fun invalidConfigurationAndMalformedOrOversizedPacketsAreRejected() = runTest {
        listOf<() -> Unit>(
            { QwenCodecPipelineConfig(codeGroups = 0) },
            { QwenCodecPipelineConfig(codeGroups = 17) },
            { QwenCodecPipelineConfig(maxFrames = 0) },
            { QwenCodecPipelineConfig(maxFrames = 129) },
            { QwenCodecPipelineConfig(batchFrames = 0) },
            { QwenCodecPipelineConfig(batchFrames = 9) },
        ).forEach { invalid ->
            assertTrue(runCatching(invalid).exceptionOrNull() is IllegalArgumentException)
        }
        for (bad in listOf(longArrayOf(), LongArray(17), LongArray(16 * 9))) {
            var emitted = 0
            var producerJoined = false
            val failure = runCatching {
                streamQwenCodecPipeline(
                    inputs = flowOf(Unit),
                    generate = { _, _, emit ->
                        try {
                            emit(bad)
                        } finally {
                            producerJoined = true
                        }
                    },
                    consume = { _, _, feed -> feed.forward { emitted++ } },
                    checkActive = {},
                    producerContext = StandardTestDispatcher(testScheduler),
                )
            }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
            assertTrue(producerJoined)
            assertEquals(0, emitted)
        }
    }

    @Test
    fun frame129IsRejectedBeforeItCanReachTheDecoder() = runTest {
        val acknowledged = Channel<Unit>(Channel.RENDEZVOUS)
        var decodedFrames = 0
        var decoderBatches = 0
        var producerJoined = false
        val failure = runCatching {
            streamQwenCodecPipeline(
                inputs = flowOf(Unit),
                generate = { _, _, emit ->
                    try {
                        repeat(16) { batch ->
                            emit(codes(batch * 8, 8))
                            acknowledged.receive()
                        }
                        emit(codes(128, 1))
                    } finally {
                        producerJoined = true
                    }
                },
                consume = { _, _, feed ->
                    feed.forward {
                        decodedFrames += it.size / 16
                        decoderBatches++
                        acknowledged.send(Unit)
                    }
                },
                checkActive = {},
                producerContext = StandardTestDispatcher(testScheduler),
            )
        }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertEquals(128, decodedFrames)
        assertEquals(16, decoderBatches)
        assertTrue(producerJoined)
    }

    @Test
    fun externalCancellationJoinsBothOwnersWithoutReplayingTheEmittedPrefix() = runTest {
        var producerJoined = false
        var consumerJoined = false
        val emitted = mutableListOf<Long>()
        val job = launch {
            streamQwenCodecPipeline(
                inputs = flowOf("first", "never"),
                generate = { sequence, _, emit ->
                    try {
                        emit(frame(sequence))
                        awaitCancellation()
                    } finally {
                        producerJoined = true
                    }
                },
                consume = { _, _, feed ->
                    try {
                        feed.forward {
                            emitted += it[0]
                            awaitCancellation()
                        }
                    } finally {
                        consumerJoined = true
                    }
                },
                checkActive = {},
                producerContext = StandardTestDispatcher(testScheduler),
            )
        }
        runCurrent()
        assertEquals(listOf(0L), emitted)
        job.cancelAndJoin()
        assertTrue(producerJoined)
        assertTrue(consumerJoined)
        assertEquals(listOf(0L), emitted)
    }

    @Test
    fun revisionCheckCancelsAfterOnePcmPrefixAndJoinsTheGenerator() = runTest {
        val firstPcm = CompletableDeferred<Unit>()
        var revised = false
        var producerJoined = false
        var consumerJoined = false
        val emitted = mutableListOf<Long>()
        val failure = runCatching {
            streamQwenCodecPipeline(
                inputs = flowOf("first", "never"),
                generate = { _, _, emit ->
                    try {
                        emit(frame(7))
                        firstPcm.await()
                        revised = true
                        emit(frame(8))
                    } finally {
                        producerJoined = true
                    }
                },
                consume = { _, _, feed ->
                    try {
                        feed.forward {
                            emitted += it[0]
                            firstPcm.complete(Unit)
                        }
                    } finally {
                        consumerJoined = true
                    }
                },
                checkActive = { if (revised) throw CancellationException("reply revised") },
                producerContext = StandardTestDispatcher(testScheduler),
            )
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertTrue(producerJoined)
        assertTrue(consumerJoined)
        assertEquals(listOf(7L), emitted)
    }

    @Test
    fun callbackCancellationBeforeTheFirstSegmentReturnsWithoutHanging() = runTest {
        var generated = 0
        var consumed = 0
        val failure = runCatching {
            streamQwenCodecPipeline(
                inputs = flowOf("never"),
                generate = { _, _, _ -> generated++ },
                consume = { _, _, _ -> consumed++ },
                checkActive = { throw CancellationException("already revised") },
                producerContext = StandardTestDispatcher(testScheduler),
            )
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(0, generated)
        assertEquals(0, consumed)
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun sinkFailurePropagatesAndJoinsTheBlockedProducerWithoutReplay() = runTest {
        val expected = IOException("sink failed")
        var producerJoined = false
        var sinkCalls = 0
        var generated = 0
        val failure = runCatching {
            streamQwenCodecPipeline(
                inputs = flowOf("first", "never"),
                generate = { _, _, emit ->
                    generated++
                    try {
                        emit(frame(3))
                        awaitCancellation()
                    } finally {
                        producerJoined = true
                    }
                },
                consume = { _, _, feed ->
                    feed.forward {
                        sinkCalls++
                        throw expected
                    }
                },
                checkActive = {},
                producerContext = StandardTestDispatcher(testScheduler),
            )
        }.exceptionOrNull()
        assertRecoveredFailure(expected, failure)
        assertTrue(producerJoined)
        assertEquals(1, sinkCalls)
        assertEquals(1, generated)
    }

    @Test
    fun generatorFailureAfterPcmPropagatesAndJoinsTheWaveformOwner() = runTest {
        val firstPcm = CompletableDeferred<Unit>()
        val expected = IOException("codec failed")
        var producerJoined = false
        var consumerJoined = false
        val emitted = mutableListOf<Long>()
        val failure = runCatching {
            streamQwenCodecPipeline(
                inputs = flowOf("first", "never"),
                generate = { _, _, emit ->
                    try {
                        emit(frame(4))
                        firstPcm.await()
                        throw expected
                    } finally {
                        producerJoined = true
                    }
                },
                consume = { _, _, feed ->
                    try {
                        feed.forward {
                            emitted += it[0]
                            firstPcm.complete(Unit)
                        }
                    } finally {
                        consumerJoined = true
                    }
                },
                checkActive = {},
                producerContext = StandardTestDispatcher(testScheduler),
            )
        }.exceptionOrNull()
        assertRecoveredFailure(expected, failure)
        assertTrue(producerJoined)
        assertTrue(consumerJoined)
        assertEquals(listOf(4L), emitted)
    }

    @Test
    fun consumerMustDrainItsSegmentBeforeAnotherDecoderReset() = runTest {
        var producerJoined = false
        var resets = 0
        val failure = runCatching {
            streamQwenCodecPipeline(
                inputs = flowOf("first", "never"),
                generate = { _, _, emit ->
                    try {
                        emit(frame(1))
                        awaitCancellation()
                    } finally {
                        producerJoined = true
                    }
                },
                consume = { _, _, _ -> resets++ },
                checkActive = {},
                producerContext = StandardTestDispatcher(testScheduler),
            )
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertTrue(failure?.message.orEmpty().contains("did not drain"))
        assertTrue(producerJoined)
        assertEquals(1, resets)
    }

    @Test
    fun emptyFlowDoesNotGenerateDecodeOrAdvanceTheVirtualClock() = runTest {
        var callbacks = 0
        streamQwenCodecPipeline(
            inputs = emptyFlow<Unit>(),
            generate = { _, _, _ -> callbacks++ },
            consume = { _, _, _ -> callbacks++ },
            checkActive = { callbacks++ },
            producerContext = StandardTestDispatcher(testScheduler),
        )
        assertEquals(0, callbacks)
        assertEquals(0L, testScheduler.currentTime)
    }

    private fun assertRecoveredFailure(expected: Throwable, actual: Throwable?) {
        // Coroutine debug recovery may copy the exception and retain the original as its cause.
        assertEquals(expected.javaClass, actual?.javaClass)
        assertEquals(expected.message, actual?.message)
        assertTrue("Original failure must survive in the cause chain",
            generateSequence(actual) { it.cause }.any { it === expected })
    }

    private fun frame(value: Long) = LongArray(16) { group -> group * 1000L + value }

    private fun codes(startFrame: Int, frames: Int) =
        LongArray(16 * frames) { index -> (index / frames) * 1000L + startFrame + index % frames }

    /** A deterministic per-frame PCM proxy; preserves individual float bit patterns. */
    private fun pcmProxyBits(bookMajor: LongArray): IntArray {
        val frames = bookMajor.size / 16
        return IntArray(frames * 16) { index ->
            val sample = bookMajor[(index % 16) * frames + index / 16]
            Float.fromBits(0x3f800000 or sample.toInt()).toRawBits()
        }
    }
}
