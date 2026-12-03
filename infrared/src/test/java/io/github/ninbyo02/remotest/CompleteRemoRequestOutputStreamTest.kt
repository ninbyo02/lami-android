package io.github.ninbyo02.remotest

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import org.junit.Assert.*
import org.junit.Test

class CompleteRemoRequestOutputStreamTest {
    private class RecordingOutput : OutputStream() {
        val writes = mutableListOf<ByteArray>()
        override fun write(value: Int) { writes += byteArrayOf(value.toByte()) }
        override fun write(bytes: ByteArray, offset: Int, length: Int) { writes += bytes.copyOfRange(offset, offset + length) }
    }

    @Test fun fragmentedHeadersBodyAndEarlyFlushesProduceOneUnchangedWrite() {
        val body = "{\"format\":\"us\",\"freq\":38,\"data\":[3500,1750,435]}".toByteArray()
        val headers = "POST /messages HTTP/1.1\r\nX-Requested-With: curl\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray()
        val output = RecordingOutput()
        val stream = CompleteRemoRequestOutputStream(output, body.size)
        for (byte in headers) { stream.write(byte.toInt()); stream.flush() }
        assertTrue(output.writes.isEmpty())
        stream.write(body, 0, body.size - 1); stream.flush()
        assertTrue(output.writes.isEmpty())
        stream.write(body.last().toInt()); stream.flush(); stream.close()
        assertEquals(1, output.writes.size)
        assertArrayEquals(headers + body, output.writes.single())
    }

    @Test fun incompleteOrMalformedRequestsAreNeverFlushedByCleanup() {
        val output = RecordingOutput()
        val incomplete = CompleteRemoRequestOutputStream(output, 4)
        incomplete.write("POST /messages HTTP/1.1\r\nContent-Length: 4\r\n\r\nabc".toByteArray())
        incomplete.flush(); incomplete.close()
        assertTrue(output.writes.isEmpty())
        for (headers in listOf("Content-Length: 3", "Transfer-Encoding: chunked", "Content-Length: 4\r\nContent-Length: 4")) {
            val stream = CompleteRemoRequestOutputStream(output, 4)
            assertThrows(IOException::class.java) { stream.write("POST /messages HTTP/1.1\r\n$headers\r\n\r\nabcd".toByteArray()) }
            stream.close()
        }
        assertTrue(output.writes.isEmpty())
    }

    @Test fun anUncertainUnderlyingWriteCannotBeRepeated() {
        var attempts = 0
        val stream = CompleteRemoRequestOutputStream(object : OutputStream() {
            override fun write(value: Int) { error("Expected a complete byte-array write") }
            override fun write(bytes: ByteArray, offset: Int, length: Int) { attempts++; throw IOException("lost connection") }
        }, 2)
        val request = "POST /messages HTTP/1.1\r\nContent-Length: 2\r\n\r\n{}".toByteArray()
        assertThrows(IOException::class.java) { stream.write(request) }
        assertThrows(IOException::class.java) { stream.write(request) }
        stream.flush(); stream.close()
        assertEquals(1, attempts)
    }
}
