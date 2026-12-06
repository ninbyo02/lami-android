package io.github.ninbyo02.lami.infrared.atv

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** A bounded wire codec for the small, documented subset of Android TV Remote v2 messages. */
object AtvWire {
    class Field internal constructor(internal val number: Int, internal val wireType: Int, internal val value: ByteArray)

    fun int(number: Int, value: Int): Field = long(number, value.toLong())
    fun long(number: Int, value: Long): Field {
        require(value >= 0) { "Protocol values must be nonnegative." }
        return Field(validNumber(number), 0, ByteArrayOutputStream().also { writeVarint(it, value) }.toByteArray())
    }
    fun bytes(number: Int, value: ByteArray): Field {
        require(value.size <= AtvFrames.MAX_FRAME_BYTES) { "Protocol field is too large." }
        return Field(validNumber(number), 2, value.copyOf())
    }
    fun text(number: Int, value: String): Field = bytes(number, value.toByteArray(Charsets.UTF_8))
    fun nested(number: Int, vararg fields: Field): Field = bytes(number, encode(*fields))

    fun encode(vararg fields: Field): ByteArray = ByteArrayOutputStream().also { output ->
        fields.forEach { field ->
            writeVarint(output, (field.number.toLong() shl 3) or field.wireType.toLong())
            if (field.wireType == 2) writeVarint(output, field.value.size.toLong())
            output.write(field.value)
            require(output.size() <= AtvFrames.MAX_FRAME_BYTES) { "Protocol message is too large." }
        }
    }.toByteArray()

    @Throws(IOException::class)
    fun parse(data: ByteArray): AtvWireMessage {
        if (data.size > AtvFrames.MAX_FRAME_BYTES) throw IOException("Protocol message is too large.")
        val input = ByteArrayInputStream(data)
        val fields = HashMap<Int, MutableList<AtvWireValue>>()
        var count = 0
        while (input.available() > 0) {
            if (++count > 4096) throw IOException("Too many protocol fields.")
            val tag = readVarint(input)
            val number = tag ushr 3
            if (number !in 1..0x1fffffffL) throw IOException("Invalid protocol field number.")
            val value = when (val type = (tag and 7).toInt()) {
                0 -> AtvWireValue.Integer(readVarint(input))
                2 -> {
                    val size = readVarint(input)
                    if (size !in 0..input.available().toLong()) throw IOException("Truncated protocol field.")
                    AtvWireValue.Bytes(readExactly(input, size.toInt()))
                }
                1, 5 -> AtvWireValue.Fixed(readExactly(input, if (type == 1) 8 else 4))
                else -> throw IOException("Unsupported protocol wire type.")
            }
            fields.getOrPut(number.toInt()) { ArrayList() }.add(value)
        }
        return AtvWireMessage(fields)
    }

    private fun validNumber(number: Int): Int {
        require(number in 1..0x1fffffff) { "Invalid protocol field number." }
        return number
    }
}

class AtvWireMessage internal constructor(private val fields: Map<Int, List<AtvWireValue>>) {
    fun has(number: Int): Boolean = fields.containsKey(number)
    fun long(number: Int): Long? = singular(number)?.let {
        (it as? AtvWireValue.Integer)?.value ?: throw IOException("Wrong protocol field type.")
    }
    fun int(number: Int): Int? = long(number)?.let {
        if (it !in 0..Int.MAX_VALUE.toLong()) throw IOException("Protocol integer is out of range.")
        it.toInt()
    }
    fun bytes(number: Int): ByteArray? = singular(number)?.let {
        (it as? AtvWireValue.Bytes)?.value?.copyOf() ?: throw IOException("Wrong protocol field type.")
    }
    fun text(number: Int): String? = bytes(number)?.let {
        try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(it)).toString()
        } catch (_: Exception) { throw IOException("Invalid protocol text.") }
    }
    fun message(number: Int): AtvWireMessage? = bytes(number)?.let(AtvWire::parse)
    fun messages(number: Int): List<AtvWireMessage> = fields[number].orEmpty().map {
        AtvWire.parse((it as? AtvWireValue.Bytes)?.value ?: throw IOException("Wrong protocol field type."))
    }
    private fun singular(number: Int): AtvWireValue? {
        val values = fields[number] ?: return null
        if (values.size != 1) throw IOException("Duplicate protocol field.")
        return values.single()
    }
}

internal sealed class AtvWireValue {
    class Integer(val value: Long) : AtvWireValue()
    class Bytes(val value: ByteArray) : AtvWireValue()
    class Fixed(@Suppress("unused") val value: ByteArray) : AtvWireValue()
}

object AtvFrames {
    const val MAX_FRAME_BYTES = 64 * 1024

    /** EOF is accepted only between frames. Prefixes and payloads may arrive in split reads. */
    fun read(input: InputStream): ByteArray? {
        val first = input.read()
        if (first == -1) return null
        try {
            var size = (first and 0x7f).toLong()
            var current = first
            var count = 1
            while (current and 0x80 != 0) {
                if (count == 5) throw IOException("Invalid protocol frame length.")
                current = input.read()
                if (current == -1) throw EOFException("Truncated protocol frame length.")
                size = size or ((current and 0x7f).toLong() shl (count * 7))
                count++
            }
            if (size !in 1..MAX_FRAME_BYTES.toLong()) throw IOException("Invalid protocol frame size.")
            return readExactly(input, size.toInt())
        } catch (error: SocketTimeoutException) {
            // The caller may retry an idle read, but must never restart mid-frame after a timeout.
            throw IOException("Protocol frame timed out after its prefix began.", error)
        }
    }

    fun write(output: OutputStream, payload: ByteArray) {
        require(payload.size in 1..MAX_FRAME_BYTES) { "Invalid protocol frame size." }
        writeVarint(output, payload.size.toLong())
        output.write(payload)
        output.flush()
    }
}

private fun writeVarint(output: OutputStream, original: Long) {
    var value = original
    while (value and -128L != 0L) {
        output.write((value and 0x7f).toInt() or 0x80)
        value = value ushr 7
    }
    output.write(value.toInt())
}

private fun readVarint(input: InputStream): Long {
    var value = 0L
    for (index in 0..9) {
        val byte = input.read()
        if (byte < 0) throw EOFException("Truncated protocol integer.")
        if (index == 9 && byte > 1) throw IOException("Protocol integer overflow.")
        value = value or ((byte and 0x7f).toLong() shl (index * 7))
        if (byte and 0x80 == 0) return value
    }
    throw IOException("Protocol integer overflow.")
}

private fun readExactly(input: InputStream, size: Int): ByteArray {
    val result = ByteArray(size)
    var offset = 0
    while (offset < size) {
        val count = input.read(result, offset, size - offset)
        if (count < 0) throw EOFException("Truncated protocol payload.")
        if (count == 0) {
            val byte = input.read()
            if (byte < 0) throw EOFException("Truncated protocol payload.")
            result[offset++] = byte.toByte()
        } else offset += count
    }
    return result
}
