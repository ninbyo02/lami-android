package io.github.ninbyo02.lami.tts

import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.zip.GZIPInputStream

/** Sorted records share spelling and reading prefixes in blocks, including in memory. */
internal class SpeechReadingIndex private constructor(private val data: ByteBuffer, val size: Int) {
    private val rowTable = ((size + BLOCK_SIZE - 1) / BLOCK_SIZE) * 4

    init {
        require(rowTable + (size + 1) * 4 < data.capacity())
        require(integer(rowTable + size * 4) == data.capacity())
    }

    fun keyUnit(index: Int, offset: Int): Int {
        val block = block(index)
        val sharedLength = byte(block)
        if (offset < sharedLength) return unit(block + 2 + offset * 2)
        val row = row(index)
        val suffixOffset = offset - sharedLength
        return if (suffixOffset == byte(row)) '\t'.code else unit(row + 2 + suffixOffset * 2)
    }

    fun category(index: Int): Char = byte(row(index) + 1).toChar()

    fun reading(index: Int): String {
        val block = block(index)
        val prefix = block + 2 + byte(block) * 2
        val prefixSize = byte(block + 1)
        val row = row(index)
        val suffix = row + 2 + byte(row) * 2
        val end = row(index + 1)
        return buildString(prefixSize + end - suffix) {
            for (i in prefix until prefix + prefixSize) append(KANA[byte(i)])
            for (i in suffix until end) append(KANA[byte(i)])
        }
    }

    private fun block(index: Int) = integer(index / BLOCK_SIZE * 4)
    private fun row(index: Int) = integer(rowTable + index * 4)
    private fun byte(offset: Int) = data.get(offset).toInt() and 255
    private fun unit(offset: Int) = data.getChar(offset).code
    private fun integer(offset: Int) = data.getInt(offset)

    companion object {
        private const val BLOCK_SIZE = 16
        private const val MAGIC = 0x4c505231 // LPR1
        private const val BUFFER_SIZE = 32 * 1024
        private val KANA = ('ぁ'..'ゖ').joinToString("") + "ー・"

        fun read(stream: InputStream, cacheDirectory: File? = null): SpeechReadingIndex =
            DataInputStream(GZIPInputStream(stream, BUFFER_SIZE).buffered(BUFFER_SIZE)).use { input ->
                require(input.readInt() == MAGIC)
                val length = input.readInt()
                val size = input.readInt()
                require(length in 1..64 * 1024 * 1024 && size in 1..2_000_000)
                val data = if (cacheDirectory == null) {
                    ByteBuffer.wrap(ByteArray(length).also { input.readFully(it) })
                } else {
                    mapReadings(input, length, cacheDirectory)
                }
                require(input.read() == -1)
                SpeechReadingIndex(data, size)
            }

        private fun mapReadings(input: DataInputStream, length: Int, cacheDirectory: File): ByteBuffer {
            val temporary = File.createTempFile("lami-readings-", ".bin", cacheDirectory)
            try {
                return RandomAccessFile(temporary, "rw").use { backing ->
                    // Android keeps the unlinked file alive while the mapping is in use.
                    temporary.delete()
                    val buffer = ByteArray(BUFFER_SIZE)
                    var remaining = length
                    while (remaining > 0) {
                        val count = minOf(remaining, buffer.size)
                        input.readFully(buffer, 0, count)
                        backing.write(buffer, 0, count)
                        remaining -= count
                    }
                    backing.channel.map(FileChannel.MapMode.READ_ONLY, 0, length.toLong())
                }
            } finally {
                temporary.delete()
            }
        }
    }
}
