package io.github.ninbyo02.lami.tts

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatReplyPcmTailTest {
    private fun pcm(millis: Int, amplitude: Float = 0f) =
        FloatArray(LamiPcmContract.SAMPLE_RATE * millis / 1_000) { amplitude }

    @Test fun keepsWeakEndingsAndShortensOnlyExcessTerminalSilence() = runBlocking {
        val speech = pcm(300, 0.1f) + pcm(70, -0.0008f)
        val quiet = pcm(320, 0.0003f)
        val source = speech + quiet
        for (chunkSize in listOf(137, 1_920, source.size)) {
            val output = mutableListOf<FloatArray>()
            val tail = ChatReplyPcmTail { output += it }
            for (start in source.indices step chunkSize) {
                tail.append(source.copyOfRange(start, minOf(start + chunkSize, source.size)))
            }
            val expected = speech + quiet.copyOf(pcm(100).size)
            assertEquals(expected.size, output.sumOf { it.size })
            tail.finish()
            assertArrayEquals(expected, output.toPcm(), 0f)
        }
    }

    @Test fun forwardsAQuietGapUnchangedIfVoiceResumes() = runBlocking {
        val first = pcm(200, 0.15f) + pcm(180, 0.0003f)
        val gap = pcm(220, -0.0001f)
        val second = pcm(200, -0.1f) + pcm(60)
        val output = mutableListOf<FloatArray>()
        val tail = ChatReplyPcmTail { output += it }

        tail.append(first)
        tail.append(gap)
        tail.append(second)
        tail.finish()

        assertArrayEquals(first + gap + second, output.toPcm(), 0f)
    }

    @Test fun releasesThePauseBeforeTheNextPhraseStartsSynthesis() = runBlocking {
        val first = pcm(200, 0.15f) + pcm(350)
        val nextLeading = pcm(180, 0.0001f)
        val second = pcm(200, -0.1f) + pcm(240)
        val output = mutableListOf<FloatArray>()
        val tail = ChatReplyPcmTail { output += it }

        tail.append(first)
        assertEquals(pcm(300).size, output.sumOf { it.size })
        tail.beginPhrase()
        assertArrayEquals(first, output.toPcm(), 0f)
        tail.append(nextLeading)
        assertArrayEquals(first + nextLeading, output.toPcm(), 0f)
        tail.append(second)
        tail.finish()

        assertArrayEquals(first + nextLeading + second.copyOf(pcm(300).size), output.toPcm(), 0f)
    }

    @Test fun forwardsUnusuallyLongQuietPassagesWithoutHoldingTheWholePassage() = runBlocking {
        val first = pcm(200, 0.15f)
        val gap = pcm(1_200, 0.0003f)
        val output = mutableListOf<FloatArray>()
        val tail = ChatReplyPcmTail { output += it }
        tail.append(first)
        tail.append(gap)
        assertArrayEquals(first + gap, output.toPcm(), 0f)
    }

    private fun List<FloatArray>.toPcm() = ChatReplyPcm.recorded(this).blocks()
        .flatMap { it.asSequence() }.toList().toFloatArray()
}
