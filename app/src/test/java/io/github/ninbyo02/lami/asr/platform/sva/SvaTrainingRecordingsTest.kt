package io.github.ninbyo02.lami.asr.platform.sva

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class SvaTrainingRecordingsTest {
    private fun recording(value: Int) = ShortArray(3200) { value.toShort() }

    @Test fun `additional training uses three existing and two new samples`() {
        val previous = (1..5).map(::recording)
        val fresh = (6..7).map(::recording)
        val combined = SvaTrainingRecordings.additional(previous, fresh)
        assertEquals(5, combined.size)
        assertSame(previous[0], combined[0])
        assertSame(previous[2], combined[1])
        assertSame(previous[4], combined[2])
        assertSame(fresh[0], combined[3])
        assertSame(fresh[1], combined[4])
    }

    @Test fun `recordings serialize without changing the PCM samples`() {
        val samples = List(5) { index -> ShortArray(3200 + index) { (it - 1600 + index).toShort() } }
        val encoded = SvaTrainingRecordings.encode(samples)
        val decoded = SvaTrainingRecordings.decode(encoded)
        assertEquals(samples.size, decoded.size)
        samples.indices.forEach { assertArrayEquals(samples[it], decoded[it]) }
    }

    @Test fun `truncated or extra recording data is rejected`() {
        val encoded = SvaTrainingRecordings.encode(List(5) { recording(it) })
        assertThrows(IllegalArgumentException::class.java) { SvaTrainingRecordings.decode(encoded.copyOf(encoded.size - 1)) }
        assertThrows(IllegalArgumentException::class.java) { SvaTrainingRecordings.decode(encoded + byteArrayOf(0)) }
        assertThrows(IllegalArgumentException::class.java) { SvaTrainingRecordings.encode(List(4) { recording(it) }) }
    }
}
