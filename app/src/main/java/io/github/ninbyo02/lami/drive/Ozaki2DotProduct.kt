package io.github.ninbyo02.lami.drive

import java.math.BigDecimal
import java.math.BigInteger

/** One row times a row-major matrix. The backend returns one residue per output column. */
internal fun interface Ozaki2ResidueBackend {
    fun multiply(left: IntArray, right: IntArray, columns: Int, modulus: Int): IntArray?
}

/** Exact signed-grid provider: ordinary row-major right matrix. No quantization. */
internal fun interface Ozaki2ExactGridBackend {
    fun multiply(left: List<BigInteger>, right: List<BigInteger>, columns: Int): List<BigInteger>?
}

/**
 * CPU port of lami-ozaki2's signed CRT dot product (engine-core/src/modular.rs,
 * b6df2af). Decimal operands are scaled to integers exactly. Each residue is
 * computed on the CPU and reconstructed only once the signed result is unique.
 */
internal object Ozaki2DotProduct {
    private val moduli = listOf(
        256, 255, 253, 251, 247, 241, 239, 233, 229, 227, 223, 217, 211, 199, 197, 193,
        191, 181, 179, 173, 167, 163, 157, 151, 149, 139, 137, 131, 127, 113, 109, 107,
        103, 101, 97, 89, 83, 79, 73, 71, 67, 61, 59, 53, 47, 43, 41, 37, 29,
    ).map { it.toBigInteger() }

    fun dot(left: List<BigDecimal>, right: List<BigDecimal>): BigDecimal? =
        dotColumns(left, listOf(right))?.single()

    fun dotColumns(
        left: List<BigDecimal>,
        columns: List<List<BigDecimal>>,
        backend: Ozaki2ResidueBackend? = null,
        exactGridBackend: Ozaki2ExactGridBackend? = null,
    ): List<BigDecimal>? {
        require(backend == null || exactGridBackend == null)
        require(left.isNotEmpty() && columns.isNotEmpty() && columns.all { it.size == left.size })
        val leftScale = left.maxOf { it.stripTrailingZeros().scale() }
        val rightScale = columns.maxOf { column -> column.maxOf { it.stripTrailingZeros().scale() } }
        val a = left.map { it.movePointRight(leftScale).toBigIntegerExact() }
        val width = columns.size
        val b = List(a.size * width) { index ->
            columns[index % width][index / width].movePointRight(rightScale).toBigIntegerExact()
        }
        // Explicit GPU/NPU requests must fail closed; never disguise a CPU result.
        if (exactGridBackend != null) {
            val candidate = exactGridBackend.multiply(a, b, width) ?: return null
            if (candidate.size != width) return null
            return candidate.mapIndexed { col, value ->
                val exact = a.indices.fold(BigInteger.ZERO) { sum, k -> sum + a[k] * b[k * width + col] }
                if (value != exact) return null
                BigDecimal(value, leftScale + rightScale)
            }
        }
        // Optional debug CPU provider only. Explicit HTP requests retain their own path.
        if (backend == null) {
            Ozaki2RustNative.multiply(a, b, width)?.let { exact ->
                return exact.map { BigDecimal(it, leftScale + rightScale) }
            }
        }
        val bound = a.maxOf(BigInteger::abs) * b.maxOf(BigInteger::abs) * a.size.toBigInteger()
        val twiceBound = bound.shiftLeft(1)

        val values = Array(width) { BigInteger.ZERO }
        var product = BigInteger.ONE
        for (modulus in moduli) {
            val packedA = IntArray(a.size) { a[it].mod(modulus).toInt() }
            val packedB = IntArray(b.size) { b[it].mod(modulus).toInt() }
            val p = modulus.toInt()
            val residues = if (backend == null) {
                IntArray(width) { col ->
                    (a.indices.sumOf { k -> packedA[k].toLong() * packedB[k * width + col] } % p).toInt()
                }
            } else backend.multiply(packedA, packedB, width, p) ?: return null
            if (residues.size != width || residues.any { it !in 0 until p }) return null
            val inverse = product.modInverse(modulus)
            for (col in values.indices) {
                val digit = ((residues[col].toBigInteger() - values[col]) * inverse).mod(modulus)
                values[col] += product * digit
            }
            product *= modulus
            if (product > twiceBound) {
                val midpoint = product.shiftRight(1)
                return values.mapIndexed { col, value ->
                    val signed = if (value > midpoint) value - product else value
                    if (signed.abs() > bound) return null
                    if (backend != null) {
                        // Certify the reconstructed candidate against the original scaled operands.
                        var exact = BigInteger.ZERO
                        for (k in a.indices) exact += a[k] * b[k * width + col]
                        if (exact != signed) return null
                    }
                    BigDecimal(signed, leftScale + rightScale)
                }
            }
        }
        return null
    }
}
