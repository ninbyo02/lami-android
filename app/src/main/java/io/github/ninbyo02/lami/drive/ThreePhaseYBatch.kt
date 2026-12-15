package io.github.ninbyo02.lami.drive

import java.math.BigDecimal
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val THREE_PHASE_BATCH_MAX_CASES = 256
internal const val THREE_PHASE_BATCH_MAX_LENGTH = THREE_PHASE_BATCH_MAX_CASES * 232
private const val RESIDUALS_PER_CASE = 6
private const val HTP_OUTPUT_COLUMNS = 256
private val whitespace = Regex("[\\s\\u3000]+")
private val three = BigDecimal(3)

internal data class ThreePhaseYBatchCase(val line: Int, val voltage: BigDecimal, val claim: ThreePhaseYAnswer?)

internal data class ThreePhaseYBatchInput(val load: ThreePhaseYLoad, val cases: List<ThreePhaseYBatchCase>)

internal sealed interface ThreePhaseYBatchDraft {
    data class Ready(val input: ThreePhaseYBatchInput) : ThreePhaseYBatchDraft
    data object InvalidLoad : ThreePhaseYBatchDraft
    data object Empty : ThreePhaseYBatchDraft
    data object TooLarge : ThreePhaseYBatchDraft
    data class InvalidLine(val number: Int) : ThreePhaseYBatchDraft
}

internal fun parseThreePhaseYBatch(resistance: String, reactance: String, rows: String): ThreePhaseYBatchDraft {
    val load = parseThreePhaseYLoad(resistance, reactance) ?: return ThreePhaseYBatchDraft.InvalidLoad
    if (rows.length > THREE_PHASE_BATCH_MAX_LENGTH) return ThreePhaseYBatchDraft.TooLarge
    val cases = mutableListOf<ThreePhaseYBatchCase>()
    for ((index, row) in rows.lineSequence().withIndex()) {
        if (row.isBlank()) continue
        if (cases.size == THREE_PHASE_BATCH_MAX_CASES) return ThreePhaseYBatchDraft.TooLarge
        val line = index + 1
        val fields = row.trim().split(whitespace)
        if (fields.size != 1 && fields.size != 4) return ThreePhaseYBatchDraft.InvalidLine(line)
        val voltage = parseThreePhaseDecimal(fields[0])?.takeIf { it.signum() > 0 }
            ?: return ThreePhaseYBatchDraft.InvalidLine(line)
        val claim = if (fields.size == 4) {
            val values = fields.drop(1).map { field ->
                parseThreePhaseDecimal(field, maxDigits = 40)?.takeIf { it.signum() >= 0 && it.scale() <= 2 }
                    ?: return ThreePhaseYBatchDraft.InvalidLine(line)
            }
            ThreePhaseYAnswer(values[0], values[1], values[2])
        } else null
        cases += ThreePhaseYBatchCase(line, voltage, claim)
    }
    return if (cases.isEmpty()) ThreePhaseYBatchDraft.Empty else ThreePhaseYBatchDraft.Ready(ThreePhaseYBatchInput(load, cases))
}

internal enum class ThreePhaseYBatchBackend { CPU, NPU, CPU_FALLBACK }

internal data class ThreePhaseYBatchRow(
    val input: ThreePhaseYBatchCase,
    val expected: ThreePhaseYAnswer,
    val verification: ThreePhaseYVerification,
)

internal data class ThreePhaseYBatchResult(val backend: ThreePhaseYBatchBackend, val rows: List<ThreePhaseYBatchRow>)

internal suspend fun verifyThreePhaseYBatch(
    input: ThreePhaseYBatchInput,
    npuRequested: Boolean,
    npu: Ozaki2ResidueBackend? = null,
): ThreePhaseYBatchResult {
    val impedanceSquared = input.load.impedanceSquared()
    val expected = input.cases.map { case ->
        currentCoroutineContext().ensureActive()
        calculateThreePhaseYAnswer(input.load.atVoltage(case.voltage), impedanceSquared)
    }
    val claims = input.cases.mapIndexed { index, case -> case.claim ?: expected[index] }

    val npuChecks = if (npuRequested && npu != null) {
        checkBatchResiduals(input, impedanceSquared, claims, npu)
    } else null
    val backend = when {
        npuChecks != null -> ThreePhaseYBatchBackend.NPU
        npuRequested -> ThreePhaseYBatchBackend.CPU_FALLBACK
        else -> ThreePhaseYBatchBackend.CPU
    }
    val checks = npuChecks ?: checkBatchResiduals(input, impedanceSquared, claims, null)
        ?: input.cases.mapIndexed { index, case ->
            currentCoroutineContext().ensureActive()
            verifyThreePhaseY(input.load.atVoltage(case.voltage), claims[index])
        }
    return ThreePhaseYBatchResult(
        backend, input.cases.mapIndexed { index, case -> ThreePhaseYBatchRow(case, expected[index], checks[index]) },
    )
}

private suspend fun checkBatchResiduals(
    input: ThreePhaseYBatchInput,
    impedanceSquared: BigDecimal,
    claims: List<ThreePhaseYAnswer>,
    backend: Ozaki2ResidueBackend?,
): List<ThreePhaseYVerification>? {
    val zero = BigDecimal.ZERO
    // The same coefficients apply to every voltage. Each pair of columns checks the
    // lower and upper bounds of phase voltage, line current or active power.
    val coefficients = listOf(three, three * impedanceSquared, impedanceSquared, -BigDecimal.ONE, -input.load.resistance)
    val checks = mutableListOf<ThreePhaseYVerification>()
    val coroutine = currentCoroutineContext()
    val guardedBackend = backend?.let { accelerator ->
        Ozaki2ResidueBackend { left, right, columns, modulus ->
            coroutine.ensureActive()
            accelerator.multiply(left, right, columns, modulus)
        }
    }
    for (tile in input.cases.indices.chunked(HTP_OUTPUT_COLUMNS / RESIDUALS_PER_CASE)) {
        coroutine.ensureActive()
        val columns = tile.flatMap { index ->
            val voltageSquared = input.cases[index].voltage.pow(2)
            val (phase, current, power) = claims[index]
            val (voltageLow, voltageHigh) = threePhaseYRoundingBounds(phase, squared = true) ?: return null
            val (currentLow, currentHigh) = threePhaseYRoundingBounds(current, squared = true) ?: return null
            val (powerLow, powerHigh) = threePhaseYRoundingBounds(power, squared = false) ?: return null
            listOf(
                listOf(voltageLow, zero, zero, voltageSquared, zero),
                listOf(voltageHigh, zero, zero, voltageSquared, zero),
                listOf(zero, currentLow, zero, voltageSquared, zero),
                listOf(zero, currentHigh, zero, voltageSquared, zero),
                listOf(zero, zero, powerLow, zero, voltageSquared),
                listOf(zero, zero, powerHigh, zero, voltageSquared),
            )
        }
        val residuals = Ozaki2DotProduct.dotColumns(coefficients, columns, guardedBackend) ?: return null
        checks += residuals.chunked(RESIDUALS_PER_CASE).map { case ->
            if (case.chunked(2).all { (low, high) -> low.signum() <= 0 && high.signum() > 0 }) {
                ThreePhaseYVerification.VERIFIED
            } else ThreePhaseYVerification.MISMATCH
        }
    }
    return checks
}
