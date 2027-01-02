package io.github.ninbyo02.lami.drive

import java.math.BigInteger
import java.math.BigDecimal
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
    fun explicitProviderNeverFallsBack() {
        val a = listOf(BigDecimal("1.25"), BigDecimal("-2"))
        val b = listOf(listOf(BigDecimal("3.2"), BigDecimal("1.5")))
        val correct = Ozaki2ExactGridBackend { left, right, width ->
            assertEquals(1, width)
            listOf(left.indices.fold(BigInteger.ZERO) { sum, k -> sum + left[k] * right[k] })
        }
        assertEquals(0, Ozaki2DotProduct.dotColumns(a, b, exactGridBackend = correct)!!.single().compareTo(BigDecimal.ONE))
        assertNull(Ozaki2DotProduct.dotColumns(a, b, exactGridBackend = Ozaki2ExactGridBackend { _, _, _ -> null }))
        assertNull(Ozaki2DotProduct.dotColumns(a, b, exactGridBackend = Ozaki2ExactGridBackend { _, _, _ -> listOf(BigInteger.ZERO) }))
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
