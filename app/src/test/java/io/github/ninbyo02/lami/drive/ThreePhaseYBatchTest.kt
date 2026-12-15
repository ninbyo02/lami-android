package io.github.ninbyo02.lami.drive

import java.math.BigDecimal
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThreePhaseYBatchTest {
    @Test
    fun checksCalculatedAndSubmittedAnswersAgainstTheirOwnVoltage() = runBlocking {
        val input = input("200\n\n200 115.47 11.55 7200\n380.5\t219.68\t21.97\t8,686.82")
        val result = verifyThreePhaseYBatch(input, npuRequested = false)
        assertEquals(ThreePhaseYBatchBackend.CPU, result.backend)
        assertEquals(listOf(1, 3, 4), result.rows.map { it.input.line })
        assertEquals(
            listOf(ThreePhaseYVerification.VERIFIED, ThreePhaseYVerification.MISMATCH, ThreePhaseYVerification.VERIFIED),
            result.rows.map { it.verification },
        )
        assertEquals(BigDecimal("2400.00"), result.rows[1].expected.activePower)
        assertEquals(BigDecimal("8686.82"), result.rows[2].expected.activePower)
    }

    @Test
    fun matrixPathKeepsFixedCoefficientsAndChecksAcrossTileBoundary() = runBlocking {
        val voltages = (200..242).joinToString("\n")
        val widths = mutableSetOf<Int>()
        val input = input(voltages)
        val accelerator = Ozaki2ResidueBackend { left, right, columns, modulus ->
            assertEquals(5, left.size)
            assertEquals(left.size * columns, right.size)
            widths += columns
            residueProduct(left, right, columns, modulus)
        }

        val result = verifyThreePhaseYBatch(input, npuRequested = true, npu = accelerator)
        assertEquals(setOf(252, 6), widths)
        assertEquals(ThreePhaseYBatchBackend.NPU, result.backend)
        assertEquals(verifyThreePhaseYBatch(input, npuRequested = false).rows, result.rows)
        assertTrue(result.rows.all { it.verification == ThreePhaseYVerification.VERIFIED })
    }

    @Test
    fun badOrUnavailableAcceleratorCannotCertifyANumericResult() = runBlocking {
        val input = input("200 115.47 11.55 7200\n400")
        val cpu = verifyThreePhaseYBatch(input, npuRequested = false)
        val corrupt = Ozaki2ResidueBackend { left, right, columns, modulus ->
            residueProduct(left, right, columns, modulus).also { it[0] = (it[0] + 1) % modulus }
        }
        for (backend in listOf(null, corrupt, Ozaki2ResidueBackend { _, _, _, _ -> null })) {
            val result = verifyThreePhaseYBatch(input, npuRequested = true, npu = backend)
            assertEquals(ThreePhaseYBatchBackend.CPU_FALLBACK, result.backend)
            assertEquals(cpu.rows, result.rows)
        }
    }

    @Test
    fun rejectsMalformedRowsAndNonphysicalLoadWithoutDroppingInput() {
        assertEquals(ThreePhaseYBatchDraft.InvalidLoad, parseThreePhaseYBatch("0", "0", "200"))
        assertEquals(ThreePhaseYBatchDraft.Empty, parseThreePhaseYBatch("6", "8", " \n"))
        assertEquals(ThreePhaseYBatchDraft.InvalidLine(3), parseThreePhaseYBatch("6", "8", "200\n\n400 8"))
        assertEquals(ThreePhaseYBatchDraft.InvalidLine(1), parseThreePhaseYBatch("6", "8", "200 115.4701 11.55 2400"))
        assertEquals(ThreePhaseYBatchDraft.TooLarge, parseThreePhaseYBatch("6", "8", "200\n".repeat(257)))
    }

    private fun input(lines: String) = (parseThreePhaseYBatch("6", "8", lines) as ThreePhaseYBatchDraft.Ready).input

    private fun residueProduct(left: IntArray, right: IntArray, columns: Int, modulus: Int): IntArray =
        IntArray(columns) { column -> left.indices.sumOf { k -> left[k] * right[k * columns + column] } % modulus }
}
