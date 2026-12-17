package io.github.ninbyo02.lami.drive

import io.github.ninbyo02.lami.BuildConfig
import java.math.BigInteger

/** Debug-only, optional exact signed-i16 grid. No accelerator/floating-point claim. */
internal object Ozaki2RustNative {
    private val loaded by lazy {
        if (!BuildConfig.OZAKI2_RUST_GRID) false else try {
            System.loadLibrary("lami_ozaki2_rust_jni")
            true
        } catch (_: LinkageError) {
            false
        }
    }

    fun multiply(a: List<BigInteger>, b: List<BigInteger>, columns: Int): List<BigInteger>? {
        if (!loaded) return null
        return verifiedRustGrid(a, b, columns) { left, right, width ->
            try {
                grid(1, left.size, width, left, right)
            } catch (_: LinkageError) {
                null
            }
        }
    }

    private external fun grid(m: Int, k: Int, n: Int, a: ShortArray, b: ShortArray): LongArray?
}

/** Never quantize decimal operands. Reject unsupported grids and wrong native results. */
internal fun verifiedRustGrid(
    a: List<BigInteger>,
    b: List<BigInteger>,
    columns: Int,
    native: (ShortArray, ShortArray, Int) -> LongArray?,
): List<BigInteger>? {
    if (a.isEmpty() || columns !in 1..100_000 ||
        a.size.toLong() * columns > 1_000_000L ||
        b.size.toLong() != a.size.toLong() * columns) return null
    val min = BigInteger.valueOf(Short.MIN_VALUE.toLong())
    val max = BigInteger.valueOf(Short.MAX_VALUE.toLong())
    if (a.any { it < min || it > max } || b.any { it < min || it > max }) return null
    val candidate = native(ShortArray(a.size) { a[it].toShort() }, ShortArray(b.size) { b[it].toShort() }, columns)
        ?: return null
    if (candidate.size != columns) return null
    return List(columns) { col ->
        val exact = a.indices.fold(BigInteger.ZERO) { sum, k -> sum + a[k] * b[k * columns + col] }
        if (exact != BigInteger.valueOf(candidate[col])) return null
        exact
    }
}
