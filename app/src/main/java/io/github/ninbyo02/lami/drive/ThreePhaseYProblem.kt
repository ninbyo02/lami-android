package io.github.ninbyo02.lami.drive

import io.github.ninbyo02.lami.math.ElectricalDimension
import io.github.ninbyo02.lami.math.ElectricalUnit
import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext
import java.math.RoundingMode
import java.text.Normalizer

internal data class ThreePhaseYFields(
    val lineVoltage: String = "",
    val resistance: String = "",
    val reactance: String = "",
) {
    fun conditions(): ThreePhaseYConditions? {
        val voltage = parseThreePhaseDecimal(lineVoltage)?.takeIf { it.signum() > 0 } ?: return null
        return parseThreePhaseYLoad(resistance, reactance)?.atVoltage(voltage)
    }
}

internal data class ThreePhaseYLoad(val resistance: BigDecimal, val reactance: BigDecimal) {
    fun atVoltage(voltage: BigDecimal) = ThreePhaseYConditions(voltage, resistance, reactance)
    fun impedanceSquared(): BigDecimal = resistance.pow(2) + reactance.pow(2)
}

internal fun parseThreePhaseYLoad(resistance: String, reactance: String): ThreePhaseYLoad? {
    val r = parseThreePhaseDecimal(resistance)?.takeIf { it.signum() >= 0 } ?: return null
    val x = parseThreePhaseDecimal(reactance) ?: return null
    if (r.signum() == 0 && x.signum() == 0) return null
    return ThreePhaseYLoad(r, x)
}

internal data class ThreePhaseYConditions(
    val lineVoltage: BigDecimal,
    val resistance: BigDecimal,
    val reactance: BigDecimal,
)

internal data class ThreePhaseYAnswer(
    val phaseVoltage: BigDecimal,
    val lineCurrent: BigDecimal,
    val activePower: BigDecimal,
)

internal enum class ThreePhaseYVerification { VERIFIED, MISMATCH, UNAVAILABLE }

internal data class ThreePhaseYSolution(
    val conditions: ThreePhaseYConditions,
    val impedance: BigDecimal,
    val answer: ThreePhaseYAnswer,
    val verification: ThreePhaseYVerification,
)

private val three = BigDecimal(3)
private val halfDisplayUnit = BigDecimal("0.005")
private const val decimalPlaces = 2
internal const val THREE_PHASE_MAX_FIELD_LENGTH = 32

internal fun solveThreePhaseY(conditions: ThreePhaseYConditions): ThreePhaseYSolution {
    val (_, resistance, reactance) = conditions
    val impedanceSquared = resistance.pow(2) + reactance.pow(2)
    val answer = calculateThreePhaseYAnswer(conditions, impedanceSquared)
    return ThreePhaseYSolution(
        conditions, impedanceSquared.sqrt(MathContext(6, RoundingMode.HALF_UP)), answer,
        verifyThreePhaseY(conditions, answer),
    )
}

internal fun calculateThreePhaseYAnswer(conditions: ThreePhaseYConditions, impedanceSquared: BigDecimal): ThreePhaseYAnswer {
    val lineVoltageSquared = conditions.lineVoltage.pow(2)
    val currentDenominator = three * impedanceSquared
    return ThreePhaseYAnswer(
        phaseVoltage = roundedRootRatio(lineVoltageSquared, three),
        lineCurrent = roundedRootRatio(lineVoltageSquared, currentDenominator),
        activePower = (three * lineVoltageSquared * conditions.resistance)
            .divide(currentDenominator, decimalPlaces, RoundingMode.HALF_UP),
    )
}

private fun roundedRootRatio(numerator: BigDecimal, denominator: BigDecimal): BigDecimal {
    val scaled = numerator.scaleByPowerOfTen(2 * decimalPlaces)
    val floor = scaled.divideToIntegralValue(denominator).toBigInteger().sqrt()
    val midpointTwice = floor.shiftLeft(1) + BigInteger.ONE
    val roundsUp = scaled * BigDecimal(4) >= denominator * BigDecimal(midpointTwice.pow(2))
    return BigDecimal(if (roundsUp) floor + BigInteger.ONE else floor, decimalPlaces)
}

/** Check the displayed answers against the original conditions, including the rounding interval. */
internal fun verifyThreePhaseY(conditions: ThreePhaseYConditions, answer: ThreePhaseYAnswer): ThreePhaseYVerification {
    val (voltage, resistance, reactance) = conditions
    val load = listOf(resistance, reactance)
    val impedanceSquared = Ozaki2DotProduct.dot(load, load) ?: return ThreePhaseYVerification.UNAVAILABLE
    val voltSquared = voltage.pow(2)
    val checks = listOf(
        verifyRoundedRatio(answer.phaseVoltage, voltSquared, three, squared = true),
        verifyRoundedRatio(answer.lineCurrent, voltSquared, three * impedanceSquared, squared = true),
        verifyRoundedRatio(answer.activePower, voltSquared * resistance, impedanceSquared, squared = false),
    )
    return when {
        false in checks -> ThreePhaseYVerification.MISMATCH
        null in checks -> ThreePhaseYVerification.UNAVAILABLE
        else -> ThreePhaseYVerification.VERIFIED
    }
}

private fun verifyRoundedRatio(
    claim: BigDecimal,
    numerator: BigDecimal,
    denominator: BigDecimal,
    squared: Boolean,
): Boolean? {
    val (lower, upper) = threePhaseYRoundingBounds(claim, squared) ?: return false
    val coefficients = listOf(denominator, -BigDecimal.ONE)
    fun residual(bound: BigDecimal) = Ozaki2DotProduct.dot(coefficients, listOf(bound, numerator))
    val low = residual(lower) ?: return null
    val high = residual(upper) ?: return null
    return low.signum() <= 0 && high.signum() > 0
}

internal fun threePhaseYRoundingBounds(claim: BigDecimal, squared: Boolean): Pair<BigDecimal, BigDecimal>? {
    if (claim.signum() < 0 || claim.stripTrailingZeros().scale() > decimalPlaces) return null
    val lower = (claim - halfDisplayUnit).max(BigDecimal.ZERO)
    val upper = claim + halfDisplayUnit
    return if (squared) lower.pow(2) to upper.pow(2) else lower to upper
}

private const val decimalLiteral = "[+-]?(?:(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(?:\\.[0-9]+)?|\\.[0-9]+)"
private val decimalPattern = Regex(decimalLiteral)
private val yConnection = Regex("""Y\s*(?:結線|接続)|スター\s*(?:結線|接続)|星形結線|\b(?:wye|star)[ -](?:connection|connected)\b""", RegexOption.IGNORE_CASE)
private val deltaConnection = Regex("""(?:Δ|∆|デルタ|三角)\s*(?:結線|接続)|\bdelta[ -](?:connection|connected)\b""", RegexOption.IGNORE_CASE)
private val connectionOverview = Regex("""Y\s*結線\s*[・/]\s*(?:Δ|∆|デルタ)\s*結線""", RegexOption.IGNORE_CASE)
private val balanced = Regex("""平衡|対称|各相同一|\bbalanced\b""", RegexOption.IGNORE_CASE)
private val unsupported = Regex("""不平衡|非対称|並列|\bunbalanced\b|\bparallel\b""", RegexOption.IGNORE_CASE)
private val solveIntent = Regex("""解いて|解き方|求めて|計算して|検算|\bsolve\b|\bcalculate\b""", RegexOption.IGNORE_CASE)
private val requestedQuantity = Regex("""相電圧|線電流|相電流|有効電力|消費電力""")
private val quantityQuestion = Regex("""いくつ|どれくらい|どのくらい|何\s*(?:V|A|W|ボルト|アンペア|ワット|ですか)|いくら|教えて""", RegexOption.IGNORE_CASE)

internal fun isThreePhaseYSolveRequest(prompt: String, imageCount: Int): Boolean {
    if (imageCount !in 0..1) return false
    val explicit = solveIntent.containsMatchIn(prompt)
    if (explicit && imageCount == 1) return true
    return readThreePhaseYFields(prompt) != null &&
        (explicit || requestedQuantity.containsMatchIn(prompt) && quantityQuestion.containsMatchIn(prompt))
}

private val voltageValues = quantityPattern(
    """線間電圧(?:\s*\(?\s*V(?:\s*_?\s*[Lℓ])?\s*\)?)?|(?<![A-Z])V\s*_\s*[Lℓ]|line[- ]to[- ]line voltage""",
    ElectricalDimension.VOLTAGE,
)
private val resistanceValues = quantityPattern(
    """抵抗(?:\s*値)?(?:\s*\(?\s*R\s*\)?)?|(?<![A-Z0-9_])R|resistance""",
    ElectricalDimension.RESISTANCE,
)
private val reactanceValues = quantityPattern(
    """リアクタンス(?:\s*\(?\s*X\s*_?\s*[LCℓ]?\s*\)?)?|(?<![A-Z0-9_])X\s*_?\s*[LCℓ]?|reactance""",
    ElectricalDimension.RESISTANCE,
)

private fun quantityPattern(label: String, dimension: ElectricalDimension): Regex {
    val units = ElectricalUnit.entries.filter { it.dimension == dimension }
        .flatMap { listOf(it.symbol, it.japanese) }.sortedByDescending(String::length)
        .joinToString("|", transform = Regex::escape)
    // Case-insensitive labels, with SI prefixes kept case-sensitive (mΩ and MΩ).
    return Regex("""(?i:$label)\s*(?:=|:|は|が)?\s*($decimalLiteral)\s*\[?\s*($units)(?![A-Za-z0-9_])""")
}

private val electricalUnits = ElectricalUnit.entries.flatMap { listOf(it.symbol to it, it.japanese to it) }.toMap()

internal fun readThreePhaseYFields(raw: String): ThreePhaseYFields? {
    val text = normalize(raw.take(24_000)).replace(Regex("""[${'$'}{}\\]"""), "")
    val circuit = text.replace(connectionOverview, "")
    if (!yConnection.containsMatchIn(circuit) || !balanced.containsMatchIn(circuit) ||
        deltaConnection.containsMatchIn(circuit) || unsupported.containsMatchIn(circuit)
    ) return null
    return ThreePhaseYFields(
        lineVoltage = readQuantity(text, voltageValues),
        resistance = readQuantity(text, resistanceValues),
        reactance = readQuantity(text, reactanceValues),
    )
}

private fun readQuantity(text: String, pattern: Regex): String = pattern.findAll(text).mapNotNull { match ->
    val (literal, symbol) = match.destructured
    parseThreePhaseDecimal(literal)?.scaleByPowerOfTen(electricalUnits.getValue(symbol).scalePower)
        ?.stripTrailingZeros()?.toPlainString()?.takeIf { parseThreePhaseDecimal(it) != null }
}.distinct().take(2).toList().singleOrNull().orEmpty()

private fun normalize(raw: String): String = Normalizer.normalize(ElectricalUnit.normalizeTex(raw), Normalizer.Form.NFKC)
    .replace('−', '-').replace('μ', 'µ')

internal fun parseThreePhaseDecimal(raw: String, maxDigits: Int = 12): BigDecimal? {
    if (raw.length > maxOf(THREE_PHASE_MAX_FIELD_LENGTH, maxDigits + 16)) return null
    val text = normalize(raw).trim()
    if (!decimalPattern.matches(text)) return null
    return text.replace(",", "").toBigDecimalOrNull()?.stripTrailingZeros()?.takeIf {
        it.precision() <= maxDigits && it.scale() <= 12 && it.precision() - it.scale() <= maxDigits
    }
}
