package io.github.ninbyo02.lami.tts

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.GZIPInputStream

/** Sorted UTF-8 records; the 328k entries do not become hundreds of thousands of heap objects. */
internal class UniDicPronunciationLexicon private constructor(private val bytes: ByteArray) {
    data class Entry(val pronunciation: String, val modelSpelling: String, val accentTypes: String)
    val entryCount = integer(4)
    private val blob = 8 + (entryCount + 1) * 4

    init {
        require(bytes.take(4).toByteArray().contentEquals("LUD2".toByteArray()))
        require(entryCount in 1..1_000_000 && blob < bytes.size)
        require(integer(8) == 0 && blob + integer(8 + entryCount * 4) == bytes.size)
        var previous = -1
        for (index in 0..entryCount) {
            val offset = integer(8 + index * 4)
            require(offset > previous)
            previous = offset
        }
    }

    fun lookup(surface: String): Entry? {
        val key = surface.toByteArray(Charsets.UTF_8)
        val index = lowerBound(key)
        if (index == entryCount || compare(index, key) != 0) return null
        val start = position(index) + key.size + 1
        val end = position(index + 1)
        val readingEnd = (start until end).first { bytes[it] == 0.toByte() }
        val spellingEnd = (readingEnd + 1 until end).first { bytes[it] == 0.toByte() }
        val accentEnd = (spellingEnd + 1 until end).first { bytes[it] == 0.toByte() }
        return Entry(String(bytes, start, readingEnd - start, Charsets.UTF_8),
            String(bytes, readingEnd + 1, spellingEnd - readingEnd - 1, Charsets.UTF_8),
            String(bytes, spellingEnd + 1, accentEnd - spellingEnd - 1, Charsets.UTF_8))
    }

    fun hasLongerPrefix(prefix: String): Boolean {
        val key = prefix.toByteArray(Charsets.UTF_8)
        var index = lowerBound(key)
        if (index < entryCount && compare(index, key) == 0) index++
        if (index == entryCount) return false
        val start = position(index)
        return start + key.size < position(index + 1) &&
            key.indices.all { bytes[start + it] == key[it] } && bytes[start + key.size] != 0.toByte()
    }

    private fun lowerBound(key: ByteArray): Int {
        var low = 0
        var high = entryCount
        while (low < high) {
            val middle = (low + high) ushr 1
            if (compare(middle, key) < 0) low = middle + 1 else high = middle
        }
        return low
    }

    private fun compare(index: Int, key: ByteArray): Int {
        val start = position(index)
        for (i in key.indices) {
            val actual = bytes[start + i].toInt() and 255
            if (actual == 0) return -1
            val difference = actual - (key[i].toInt() and 255)
            if (difference != 0) return difference
        }
        return if (bytes[start + key.size] == 0.toByte()) 0 else 1
    }

    private fun position(index: Int): Int = blob + integer(8 + index * 4)
    private fun integer(at: Int): Int = (bytes[at].toInt() and 255 shl 24) or
        (bytes[at + 1].toInt() and 255 shl 16) or (bytes[at + 2].toInt() and 255 shl 8) or
        (bytes[at + 3].toInt() and 255)

    companion object {
        fun read(compressed: InputStream): UniDicPronunciationLexicon {
            val output = ByteArrayOutputStream()
            GZIPInputStream(compressed).use { input ->
                val block = ByteArray(16_384)
                while (true) {
                    val size = input.read(block)
                    if (size < 0) break
                    require(output.size() + size <= 32 * 1024 * 1024)
                    output.write(block, 0, size)
                }
            }
            return UniDicPronunciationLexicon(output.toByteArray())
        }
    }
}
