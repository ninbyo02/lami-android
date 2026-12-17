package io.github.ninbyo02.lami.drive

import java.math.BigInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Ozaki2RustGridTest {
    private fun ints(vararg values: Long) = values.map(BigInteger::valueOf)

    @Test
    fun exactRectangularSignedGrid() {
        val result = verifiedRustGrid(ints(-32768, 32767), ints(32767, 1, -32768, -2), 2) { a, b, width ->
            assertEquals(2, width)
            LongArray(width) { col -> a.indices.sumOf { k -> a[k].toLong() * b[k * width + col] } }
        }
        assertEquals(ints(-2147418112, -98302), result)
    }

    @Test
    fun rejectsUnsupportedAndWrongNativeResults() {
        assertNull(verifiedRustGrid(ints(32768), ints(1), 1) { _, _, _ -> error("not eligible") })
        assertNull(verifiedRustGrid(ints(1), ints(2), 2) { _, _, _ -> error("not eligible") })
        assertNull(verifiedRustGrid(ints(-2), ints(3), 1) { _, _, _ -> longArrayOf(6) })
        assertNull(verifiedRustGrid(ints(1), ints(2), 1) { _, _, _ -> longArrayOf() })
        assertNull(verifiedRustGrid(ints(1), ints(2), 1) { _, _, _ -> null })
    }
}
