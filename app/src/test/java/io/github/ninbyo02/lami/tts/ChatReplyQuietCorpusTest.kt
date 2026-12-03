package io.github.ninbyo02.lami.tts

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Optional replay of recorded native PCM through the real production preparer. */
class ChatReplyQuietCorpusTest {
    @Test fun preparesRecordedPhrasesForIndependentNoiseAndPronunciationReview() {
        val source = System.getenv("LAMI_QUIET_REPLAY")
        assumeTrue("Set LAMI_QUIET_REPLAY to the archived phrase TSV", source != null)
        val input = File(requireNotNull(source))
        val rows = input.readLines().drop(1).filter(String::isNotBlank)
        assertTrue(rows.isNotEmpty())
        for (line in rows) {
            val fields = line.split('\t')
            val bytes = File(fields[3]).readBytes()
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals("RIFF", String(bytes, 0, 4))
            assertEquals(1, buffer.getShort(22).toInt())
            assertEquals(LamiPcmContract.SAMPLE_RATE, buffer.getInt(24))
            assertEquals(16, buffer.getShort(34).toInt())
            assertEquals("data", String(bytes, 36, 4))
            buffer.position(44)
            val pcm = FloatArray((bytes.size - 44) / 2) { buffer.short / 32768f }
            val prepared = ChatReplyPacing.prepare(fields[2], listOf(pcm))
            val output = prepared.blocks().flatMap { it.asSequence() }.toList().toFloatArray()
            assertTrue(output.isNotEmpty() && output.all { it.isFinite() && it in -1f..1f })
            assertEquals(0f, output.first(), 0f)
            assertEquals(0f, output.last(), 0f)
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".encodeToByteArray()).putInt(output.size * 2 + 36).put("WAVEfmt ".encodeToByteArray())
                .putInt(16).putShort(1).putShort(1).putInt(LamiPcmContract.SAMPLE_RATE)
                .putInt(LamiPcmContract.SAMPLE_RATE * 2).putShort(2).putShort(16)
                .put("data".encodeToByteArray()).putInt(output.size * 2)
            val data = ByteBuffer.allocate(output.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            output.forEach { data.putShort((it * Short.MAX_VALUE).toInt().toShort()) }
            File(fields[4]).apply { parentFile.mkdirs() }.outputStream().use {
                it.write(header.array()); it.write(data.array())
            }
        }
    }
}
