package io.github.ninbyo02.lami.util

import java.io.InputStream
import java.io.OutputStream
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ChatAttachmentAudioSourceTest {
    private val limit = ChatAttachmentAudioPreparer.MAX_CACHED_SOURCE_BYTES

    @Test
    fun unknownLengthAtTheByteLimitIsAccepted() {
        val source = GeneratedSource(limit)
        val output = CountingOutput()

        ChatAttachmentAudioPreparer.copySourceBytes(source, output, EmptyCoroutineContext)

        assertEquals(0, source.available())
        assertEquals(limit, source.bytesRead)
        assertEquals(limit, output.bytesWritten)
    }

    @Test
    fun oversizedUnknownLengthSourceStopsBeforeWritingBeyondTheLimit() {
        val source = GeneratedSource(limit + 1024)
        val output = CountingOutput()

        val failure = assertThrows(ChatAttachmentAudioPreparer.InvalidAttachmentException::class.java) {
            ChatAttachmentAudioPreparer.copySourceBytes(source, output, EmptyCoroutineContext)
        }

        assertEquals("音声の一時読み込みは 64 MB 以下にしてください", failure.message)
        assertEquals(limit + 1, source.bytesRead)
        assertEquals(limit, output.bytesWritten)
    }

    @Test
    fun cancellationDuringAReadStopsBeforeWritingThatChunk() {
        val job = Job()
        var reads = 0
        val source = GeneratedSource(limit) {
            if (++reads == 2) job.cancel()
        }
        val output = CountingOutput()

        assertThrows(CancellationException::class.java) {
            ChatAttachmentAudioPreparer.copySourceBytes(source, output, job)
        }

        assertEquals(2, reads)
        assertEquals(64 * 1024, output.bytesWritten)
    }

    private class GeneratedSource(
        private val length: Int,
        private val onRead: () -> Unit = {},
    ) : InputStream() {
        var bytesRead = 0
            private set

        override fun read(): Int {
            if (bytesRead == length) return -1
            bytesRead++
            onRead()
            return 0
        }

        override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
            if (bytesRead == length) return -1
            val size = minOf(count, length - bytesRead)
            buffer.fill(0, offset, offset + size)
            bytesRead += size
            onRead()
            return size
        }
    }

    private class CountingOutput : OutputStream() {
        var bytesWritten = 0
            private set

        override fun write(value: Int) {
            bytesWritten++
        }

        override fun write(buffer: ByteArray, offset: Int, count: Int) {
            bytesWritten += count
        }
    }
}
