package io.github.ninbyo02.lami.drive

import io.github.ninbyo02.lami.math.ElectricalDimension
import io.github.ninbyo02.lami.math.ElectricalUnit
import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext
import java.math.RoundingMode
import kotlin.math.abs

internal data class DriveLiteExpressionRequest(
    val source: String,
    val formula: DriveLiteFormula,
    val answerText: String,
    val answer: DriveLiteFormula,
    val rounding: RoundingMode? = null,
    val inferApproximation: Boolean = false,
) : DriveLiteRequest

internal fun verifyDriveLiteExpression(request: DriveLiteExpressionRequest): DriveLiteResult = try {
    verifyExpression(request)
} catch (failure: ExpressionFailure) {
    DriveLiteResult.CouldNotVerify(failure.reason)
}

private fun verifyExpression(request: DriveLiteExpressionRequest): DriveLiteResult {
    val sourceDimension = request.formula.dimension()
    val answerDimension = request.answer.dimension() ?: ElectricalDimension.SCALAR
    if (sourceDimension == null && answerDimension != ElectricalDimension.SCALAR) unsupported()
    val dimension = sourceDimension ?: ElectricalDimension.SCALAR
    val sameDimension = dimension == answerDimension
    val unit = request.answer.literalUnit?.takeIf { sameDimension } ?: ElectricalUnit.base(dimension)
    if (dimension != ElectricalDimension.SCALAR && unit == null) unsupported()
    val outputScale = unit?.takeIf { it.scalePower != 0 }?.let { Exact.fromRational(scale(-it.scalePower)) }
    fun inOutputUnits(formula: DriveLiteFormula): ExpressionValue {
        val value = evaluate(formula)
        return if (outputScale == null) value else multiply(value, outputScale)
    }
    val value = inOutputUnits(request.formula)
    val answer = inOutputUnits(request.answer)
    val exact = (value as? Exact)?.rational()
    val places = request.answer.literalPlaces
    val rounding = if (sameDimension) {
        request.rounding ?: RoundingMode.HALF_UP.takeIf {
            request.inferApproximation && exact == null && places != null && places > 0
        }
    } else {
        null
    }
    if (rounding != null && places != null) {
        val rounded = if (exact != null) {
            BigDecimal(exact.numerator).divide(BigDecimal(exact.denominator), places, rounding)
        } else {
            val range = value.bounds()
            val lower = range.lower.setScale(places, rounding)
            val upper = range.upper.setScale(places, rounding)
            if (lower != upper) unsupported()
            lower
        }
        val matches = (answer as? Exact)?.rational() == Rational.fromDecimal(rounded)
        return result(matches, rounded.toPlainString().withUnit(unit), approximate = true)
    }

    val equal = if (!sameDimension) {
        false
    } else if (value is Exact && answer is Exact) {
        value == answer
    } else {
        val actual = value.bounds()
        val claimed = answer.bounds()
        if (actual.lower <= claimed.upper && claimed.lower <= actual.upper) unsupported()
        false
    }
    if (exact != null) return result(equal, exact.display().withUnit(unit))
    if (equal) return result(true, request.answerText)

    val bounds = value.bounds()
    val lower = bounds.lower.round(displayPrecision)
    val upper = bounds.upper.round(displayPrecision)
    if (lower.compareTo(upper) != 0) unsupported()
    return result(false, lower.stripTrailingZeros().toPlainString().withUnit(unit), approximate = true)
}

private fun String.withUnit(unit: ElectricalUnit?): String = if (unit == null) this else "$this " + unit.symbol

private fun scale(power: Int): Rational =
    Rational.of(BigInteger.TEN.pow(power.coerceAtLeast(0)), BigInteger.TEN.pow((-power).coerceAtLeast(0)))

private fun DriveLiteFormula.dimension(): ElectricalDimension? = when (this) {
    is DriveLiteFormula.Number -> null
    is DriveLiteFormula.Quantity -> unit.dimension
    is DriveLiteFormula.Negate -> operand.dimension()
    is DriveLiteFormula.SquareRoot -> operand.dimension().also {
        if (it != null && it != ElectricalDimension.SCALAR) unsupported()
    }
    is DriveLiteFormula.Power -> {
        val baseDimension = base.dimension()
        val exponentDimension = exponent.dimension()
        if (listOfNotNull(baseDimension, exponentDimension).any { it != ElectricalDimension.SCALAR }) unsupported()
        baseDimension ?: exponentDimension
    }
    is DriveLiteFormula.Arithmetic -> {
        val leftDimension = left.dimension()
        val rightDimension = right.dimension()
        if (leftDimension == null && rightDimension == null) {
            null
        } else {
            val left = leftDimension ?: ElectricalDimension.SCALAR
            val right = rightDimension ?: ElectricalDimension.SCALAR
            when (operator) {
                DriveLiteOperator.ADD, DriveLiteOperator.SUBTRACT -> {
                    if (left != right) fail(DriveLiteFailure.INCOMPATIBLE_UNITS)
                    left
                }
                DriveLiteOperator.MULTIPLY -> left + right
                DriveLiteOperator.DIVIDE -> left - right
            }
        }
    }
}

private fun result(matches: Boolean, expected: String, approximate: Boolean = false): DriveLiteResult =
    if (matches) DriveLiteResult.Verified(expected, approximate) else DriveLiteResult.Corrected(expected, approximate)

private fun evaluate(formula: DriveLiteFormula): ExpressionValue = when (formula) {
    is DriveLiteFormula.Number -> Exact.fromRational(formula.value)
    is DriveLiteFormula.Quantity -> Exact.fromRational(formula.number.value * scale(formula.unit.scalePower))
    is DriveLiteFormula.Negate -> -evaluate(formula.operand)
    is DriveLiteFormula.SquareRoot -> squareRoot(evaluate(formula.operand))
    is DriveLiteFormula.Power -> {
        val base = evaluate(formula.base)
        val exponent = (evaluate(formula.exponent) as? Exact)?.rational() ?: unsupported()
        if (exponent.denominator != BigInteger.ONE || exponent.numerator.abs() > maxPower) unsupported()
        power(base, exponent.numerator.toInt())
    }
    is DriveLiteFormula.Arithmetic -> {
        val left = evaluate(formula.left)
        val right = evaluate(formula.right)
        when (formula.operator) {
            DriveLiteOperator.ADD -> add(left, right)
            DriveLiteOperator.SUBTRACT -> add(left, -right)
            DriveLiteOperator.MULTIPLY -> multiply(left, right)
            DriveLiteOperator.DIVIDE -> multiply(left, reciprocal(right))
        }
    }
}

private fun add(left: ExpressionValue, right: ExpressionValue): ExpressionValue {
    if (left is Exact && right is Exact) {
        val leftSquare = left.signedSquare
        val rightSquare = right.signedSquare
        val cross = (leftSquare * rightSquare).abs().squareRoot()
        if (cross != null) {
            val sameSign = leftSquare.sign == rightSquare.sign
            val crossTerm = if (sameSign) cross + cross else -cross - cross
            val square = leftSquare.abs() + rightSquare.abs() + crossTerm
            return Exact(if ((leftSquare + rightSquare).sign < 0) -square else square)
        }
    }
    val a = left.bounds()
    val b = right.bounds()
    return Bounds(a.lower.add(b.lower, down), a.upper.add(b.upper, up))
}

private fun multiply(left: ExpressionValue, right: ExpressionValue): ExpressionValue {
    if (left is Exact && right is Exact) return Exact(left.signedSquare * right.signedSquare)
    val a = left.bounds()
    val b = right.bounds()
    val pairs = listOf(a.lower to b.lower, a.lower to b.upper, a.upper to b.lower, a.upper to b.upper)
    return Bounds(
        pairs.minOf { (x, y) -> x.multiply(y, down) },
        pairs.maxOf { (x, y) -> x.multiply(y, up) },
    )
}

private fun reciprocal(value: ExpressionValue): ExpressionValue {
    if (value is Exact) {
        if (value.signedSquare.isZero) fail(DriveLiteFailure.DIVISION_BY_ZERO)
        return Exact(one.signedSquare / value.signedSquare)
    }
    val bounds = value.bounds()
    if (bounds.containsZero) unsupported()
    return Bounds(BigDecimal.ONE.divide(bounds.upper, down), BigDecimal.ONE.divide(bounds.lower, up))
}

private fun squareRoot(value: ExpressionValue): ExpressionValue {
    if (value is Exact) {
        if (value.signedSquare.sign < 0) unsupported()
        value.rational()?.let { return Exact(it) }
    }
    val bounds = value.bounds()
    if (bounds.lower.signum() < 0) unsupported()
    return Bounds(bounds.lower.sqrt(down), bounds.upper.sqrt(up))
}

private fun power(value: ExpressionValue, exponent: Int): ExpressionValue {
    if (exponent == 0) {
        if (value.bounds().containsZero) unsupported()
        return one
    }
    val base = if (exponent < 0) reciprocal(value) else value
    val magnitude = abs(exponent)
    if (base is Exact) {
        val square = base.signedSquare
        if ((maxOf(square.numerator.bitLength(), square.denominator.bitLength()) - 1) * magnitude >= MAX_BITS) {
            unsupported()
        }
        return Exact(Rational.of(square.numerator.pow(magnitude), square.denominator.pow(magnitude)))
    }

    // Bound each multiplication independently, including for negative bases.
    var result: ExpressionValue = one
    var factor = base
    var remaining = magnitude
    while (remaining > 0) {
        if (remaining % 2 == 1) result = multiply(result, factor)
        remaining /= 2
        if (remaining > 0) factor = multiply(factor, factor)
    }
    return result
}

private sealed interface ExpressionValue {
    operator fun unaryMinus(): ExpressionValue
    fun bounds(): Bounds
}

// A signed square represents both rationals and single radicals exactly.
// For example, 3/2 is stored as 9/4, and -√5 is stored as -5.
private data class Exact(val signedSquare: Rational) : ExpressionValue {
    init {
        if (maxOf(signedSquare.numerator.bitLength(), signedSquare.denominator.bitLength()) > MAX_BITS) unsupported()
    }

    fun rational(): Rational? = signedSquare.abs().squareRoot()?.let { if (signedSquare.sign < 0) -it else it }

    override fun unaryMinus(): Exact = Exact(-signedSquare)

    override fun bounds(): Bounds {
        val magnitude = signedSquare.abs()
        val positive = Bounds(magnitude.decimal(down).sqrt(down), magnitude.decimal(up).sqrt(up))
        return if (signedSquare.sign < 0) -positive else positive
    }

    companion object {
        fun fromRational(value: Rational): Exact = Exact(value * value.abs())
    }
}

// Rounding outwards preserves an enclosure even through cancellation and nested roots.
private data class Bounds(val lower: BigDecimal, val upper: BigDecimal) : ExpressionValue {
    init {
        if (listOf(lower, upper).any { abs(it.precision() - it.scale()) > MAX_DECIMAL_EXPONENT }) unsupported()
    }

    val containsZero: Boolean
        get() = lower.signum() <= 0 && upper.signum() >= 0

    override fun unaryMinus(): Bounds = Bounds(upper.negate(), lower.negate())
    override fun bounds(): Bounds = this
}

private class ExpressionFailure(val reason: DriveLiteFailure) : RuntimeException(null, null, false, false)

private fun fail(reason: DriveLiteFailure): Nothing = throw ExpressionFailure(reason)
private fun unsupported(): Nothing = fail(DriveLiteFailure.UNSUPPORTED_EXPRESSION)

private const val MAX_BITS = 4_096
private const val MAX_DECIMAL_EXPONENT = 1_500
private val maxPower = BigInteger.valueOf(1_024)
private val one = Exact(Rational.of(BigInteger.ONE, BigInteger.ONE))
private val down = MathContext(64, RoundingMode.FLOOR)
private val up = MathContext(64, RoundingMode.CEILING)
private val displayPrecision = MathContext(12, RoundingMode.HALF_UP)
