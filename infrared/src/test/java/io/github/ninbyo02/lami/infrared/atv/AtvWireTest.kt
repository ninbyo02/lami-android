package io.github.ninbyo02.lami.infrared.atv

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import org.junit.Assert.*
import org.junit.Test

class AtvWireTest {
    @Test fun fixedKnownPairingAndVoiceFixturesHaveCorrectTagsAndValues() {
        val pairing = AtvWire.encode(AtvWire.int(1, 2), AtvWire.int(2, 200),
            AtvWire.nested(10, AtvWire.text(1, "atvremote"), AtvWire.text(2, "LAMI")))
        assertEquals("080210c80152110a0961747672656d6f746512044c414d49", pairing.hex())
        val decoded = AtvWire.parse(pairing)
        assertEquals(200, decoded.int(2))
        assertEquals("LAMI", decoded.message(10)!!.text(2))
        val voice = AtvWire.parse(byteArrayOf(0xfa.toByte(), 1, 7, 8, 3, 18, 3, 1, 2, 3))
        assertEquals(3, voice.message(31)!!.int(1))
        assertArrayEquals(byteArrayOf(1, 2, 3), voice.message(31)!!.bytes(2))
    }

    @Test fun framingHandlesSplitReadsAndMultibyteLengths() {
        for (length in listOf(1, 127, 128, 16383, 16384, 65536)) {
            val payload = ByteArray(length) { (it * 31).toByte() }
            val output = ByteArrayOutputStream()
            AtvFrames.write(output, payload)
            val source = ByteArrayInputStream(output.toByteArray())
            val split = object : InputStream() {
                override fun read() = source.read()
                override fun read(b: ByteArray, off: Int, len: Int) = source.read(b, off, minOf(1, len))
            }
            assertArrayEquals(payload, AtvFrames.read(split))
            assertNull(AtvFrames.read(split))
        }
    }

    @Test fun truncatedOrOverflowingFramesAndFieldsAreRejected() {
        listOf(byteArrayOf(0), byteArrayOf(0x80.toByte()), byteArrayOf(2, 1),
            byteArrayOf(0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0x7f),
            byteArrayOf(0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0))
            .forEach { assertThrows(IOException::class.java) { AtvFrames.read(ByteArrayInputStream(it)) } }
        listOf(byteArrayOf(0), byteArrayOf(10, 5, 1), byteArrayOf(8, 0x80.toByte()), byteArrayOf(11),
            byteArrayOf(9, 1), ByteArray(11) { if (it == 0) 8 else 0xff.toByte() })
            .forEach { assertThrows(IOException::class.java) { AtvWire.parse(it) } }
    }

    @Test fun singularTypeChecksAndRepeatedMessagesCannotBeConfused() {
        val repeated = AtvWire.parse(AtvWire.encode(AtvWire.nested(3, AtvWire.int(1, 1)), AtvWire.nested(3, AtvWire.int(1, 2))))
        assertEquals(listOf(1, 2), repeated.messages(3).map { it.int(1) })
        assertThrows(IOException::class.java) { repeated.message(3) }
        val integer = AtvWire.parse(AtvWire.encode(AtvWire.int(1, 99)))
        assertThrows(IOException::class.java) { integer.bytes(1) }
        val bytes = AtvWire.parse(AtvWire.encode(AtvWire.bytes(1, byteArrayOf(0xff.toByte()))))
        assertThrows(IOException::class.java) { bytes.text(1) }
    }

    @Test fun unknownFixedFieldsAndImmutableCopiesAreHandled() {
        val decoded = AtvWire.parse(byteArrayOf(13, 1, 2, 3, 4, 17, 1, 2, 3, 4, 5, 6, 7, 8, 24, 7))
        assertEquals(7, decoded.int(3))
        val payload = byteArrayOf(1, 2, 3)
        val field = AtvWire.bytes(1, payload)
        payload[0] = 9
        val message = AtvWire.parse(AtvWire.encode(field))
        val copy = message.bytes(1)!!; copy[0] = 9
        assertArrayEquals(byteArrayOf(1, 2, 3), message.bytes(1))
    }

    @Test fun idleTimeoutCanBeRetriedButPartialFrameTimeoutMustCloseTheStream() {
        fun stream(prefix: ByteArray) = object : InputStream() {
            var index = 0
            override fun read(): Int = if (index < prefix.size) prefix[index++].toInt() and 255
                else throw SocketTimeoutException("fake idle")
        }
        assertThrows(SocketTimeoutException::class.java) { AtvFrames.read(stream(byteArrayOf())) }
        for (prefix in listOf(byteArrayOf(0x80.toByte()), byteArrayOf(2, 1))) {
            val failure = assertThrows(IOException::class.java) { AtvFrames.read(stream(prefix)) }
            assertFalse(failure is SocketTimeoutException)
            assertTrue(failure.cause is SocketTimeoutException)
        }
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 255) }
}
