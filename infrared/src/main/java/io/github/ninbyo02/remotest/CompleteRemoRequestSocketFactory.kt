package io.github.ninbyo02.remotest

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.SocketFactory

/**
 * Some legacy Remo servers reject a request before its next fragment arrives. Hold the complete
 * fixed-length POST across HTTP-layer flushes and make one socket write. TCP can still segment
 * a write; this does not guarantee a packet boundary or retry a failed physical operation.
 */
internal class CompleteRemoRequestSocketFactory(private val bodyBytes: Int, private val trace: RemoTransportTrace? = null) : SocketFactory() {
    override fun createSocket(): Socket = object : Socket() {
        private var requestOutput: OutputStream? = null
        @Synchronized override fun getOutputStream(): OutputStream = requestOutput
            ?: CompleteRemoRequestOutputStream(super.getOutputStream(), bodyBytes, trace).also { requestOutput = it }
    }

    override fun createSocket(host: String, port: Int): Socket = createSocket().apply { connect(InetSocketAddress(host, port)) }
    override fun createSocket(host: InetAddress, port: Int): Socket = createSocket().apply { connect(InetSocketAddress(host, port)) }
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        createSocket().apply { bind(InetSocketAddress(localHost, localPort)); connect(InetSocketAddress(host, port)) }
    override fun createSocket(host: InetAddress, port: Int, localHost: InetAddress, localPort: Int): Socket =
        createSocket().apply { bind(InetSocketAddress(localHost, localPort)); connect(InetSocketAddress(host, port)) }
}

internal class CompleteRemoRequestOutputStream(private val output: OutputStream, private val bodyBytes: Int,
    private val trace: RemoTransportTrace? = null) : OutputStream() {
    private val pending = ByteArrayOutputStream()
    private var expectedBytes: Long? = null
    private var sent = false
    private var closed = false

    init { require(bodyBytes >= 0) }

    override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        if (closed || sent) throw IOException("The one-shot Remo request is already closed or written")
        if (length == 0) return
        pending.write(bytes, offset, length)
        if (expectedBytes == null) {
            val buffered = pending.toByteArray()
            val end = (0 until minOf(buffered.size - 3, 16_384)).firstOrNull { at ->
                buffered[at] == 13.toByte() && buffered[at + 1] == 10.toByte() &&
                    buffered[at + 2] == 13.toByte() && buffered[at + 3] == 10.toByte()
            }
            if (end == null) {
                if (buffered.size > 16_384) throw IOException("Remo request headers exceed the limit")
                return
            }
            val lines = buffered.copyOfRange(0, end).toString(Charsets.ISO_8859_1).split("\r\n")
            val lengths = lines.drop(1).filter { it.substringBefore(':').equals("Content-Length", true) }
            if (!lines.first().startsWith("POST ") || lengths.size != 1 ||
                lengths.single().substringAfter(':').trim().toLongOrNull() != bodyBytes.toLong() ||
                lines.drop(1).any { it.substringBefore(':').equals("Transfer-Encoding", true) })
                throw IOException("Remo requires one complete fixed-length POST")
            expectedBytes = end.toLong() + 4 + bodyBytes
        }
        val expected = checkNotNull(expectedBytes)
        if (pending.size().toLong() > expected) throw IOException("Remo request exceeds its declared length")
        if (pending.size().toLong() == expected) {
            // Mark before writing: an IOException may mean some bytes reached the appliance.
            sent = true
            val request = pending.toByteArray()
            pending.reset()
            trace?.writeStarted(request.size)
            output.write(request)
            output.flush()
            trace?.writeCompleted()
        }
    }

    override fun flush() { if (sent && !closed) output.flush() }

    override fun close() {
        if (!closed) {
            closed = true
            pending.reset() // An incomplete request must never be emitted during cleanup.
            output.close()
        }
    }
}
