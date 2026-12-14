package io.github.ninbyo02.lami.drive

import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext

sealed interface DriveLiteRequest {
    data class Arithmetic(
        val left: String,
        val operator: DriveLiteOperator,
        val right: String,
        val claimed: String,
    ) : DriveLiteRequest

    data class Conversion(
        val value: String,
        val from: DriveLiteUnit,
        val to: DriveLiteUnit,
        val claimed: String,
    ) : DriveLiteRequest

    data class Threshold(
        val value: String,
        val comparison: DriveLiteComparison,
        val limit: String,
        val claimed: Boolean,
    ) : DriveLiteRequest
}

enum class DriveLiteOperator(internal val symbol: String) {
    ADD("+"),
    SUBTRACT("−"),
    MULTIPLY("×"),
    DIVIDE("÷"),
}

enum class DriveLiteUnit(
    internal val symbol: String,
    internal val dimension: Dimension,
    internal val baseUnits: Long,
) {
    MILLIMETER("mm", Dimension.LENGTH, 1),
    CENTIMETER("cm", Dimension.LENGTH, 10),
    METER("m", Dimension.LENGTH, 1_000),
    KILOMETER("km", Dimension.LENGTH, 1_000_000),
    MILLIGRAM("mg", Dimension.MASS, 1),
    GRAM("g", Dimension.MASS, 1_000),
    KILOGRAM("kg", Dimension.MASS, 1_000_000),
    MILLISECOND("ms", Dimension.TIME, 1),
    SECOND("s", Dimension.TIME, 1_000),
    MINUTE("min", Dimension.TIME, 60_000),
    HOUR("h", Dimension.TIME, 3_600_000);

    internal enum class Dimension {
        LENGTH,
        MASS,
        TIME,
    }
}

enum class DriveLiteComparison(internal val symbol: String) {
    LESS_THAN("<"),
    LESS_OR_EQUAL("≤"),
    EQUAL("="),
    GREATER_OR_EQUAL("≥"),
    GREATER_THAN(">"),
}

enum class DriveLiteFailure {
    INVALID_NUMBER,
    DIVISION_BY_ZERO,
    INCOMPATIBLE_UNITS,
    UNSUPPORTED_EXPRESSION,
}

sealed interface DriveLiteResult {
    data class Verified(val expected: String, val approximate: Boolean = false) : DriveLiteResult
    data class Corrected(val expected: String, val approximate: Boolean = false) : DriveLiteResult
    data class CouldNotVerify(val reason: DriveLiteFailure) : DriveLiteResult
}

object DriveLiteVerifier {
    internal const val MAX_LITERAL_LENGTH = 128

    fun verify(request: DriveLiteRequest): DriveLiteResult = when (request) {
        is DriveLiteRequest.Arithmetic -> arithmetic(request)
        is DriveLiteRequest.Conversion -> conversion(request)
        is DriveLiteRequest.Threshold -> threshold(request)
        is DriveLiteExpressionRequest -> verifyDriveLiteExpression(request)
    }

    private fun arithmetic(request: DriveLiteRequest.Arithmetic): DriveLiteResult {
        val left = Rational.parse(request.left) ?: return invalidNumber()
        val right = Rational.parse(request.right) ?: return invalidNumber()
        val claimed = Rational.parse(request.claimed) ?: return invalidNumber()
        val expected = when (request.operator) {
            DriveLiteOperator.ADD -> left + right
            DriveLiteOperator.SUBTRACT -> left - right
            DriveLiteOperator.MULTIPLY -> left * right
            DriveLiteOperator.DIVIDE -> {
                if (right.isZero) {
                    return DriveLiteResult.CouldNotVerify(DriveLiteFailure.DIVISION_BY_ZERO)
                }
                left / right
            }
        }
        return result(expected == claimed, expected.display())
    }

    private fun conversion(request: DriveLiteRequest.Conversion): DriveLiteResult {
        if (request.from.dimension != request.to.dimension) {
            return DriveLiteResult.CouldNotVerify(DriveLiteFailure.INCOMPATIBLE_UNITS)
        }
        val value = Rational.parse(request.value) ?: return invalidNumber()
        val claimed = Rational.parse(request.claimed) ?: return invalidNumber()
        val ratio = Rational.of(
            BigInteger.valueOf(request.from.baseUnits),
            BigInteger.valueOf(request.to.baseUnits),
        )
        val expected = value * ratio
        return result(expected == claimed, expected.display())
    }

    private fun threshold(request: DriveLiteRequest.Threshold): DriveLiteResult {
        val value = Rational.parse(request.value) ?: return invalidNumber()
        val limit = Rational.parse(request.limit) ?: return invalidNumber()
        val order = value.compareTo(limit)
        val expected = when (request.comparison) {
            DriveLiteComparison.LESS_THAN -> order < 0
            DriveLiteComparison.LESS_OR_EQUAL -> order <= 0
            DriveLiteComparison.EQUAL -> order == 0
            DriveLiteComparison.GREATER_OR_EQUAL -> order >= 0
            DriveLiteComparison.GREATER_THAN -> order > 0
        }
        return result(expected == request.claimed, expected.toString())
    }

    private fun result(matches: Boolean, expected: String): DriveLiteResult =
        if (matches) DriveLiteResult.Verified(expected) else DriveLiteResult.Corrected(expected)

    private fun invalidNumber() = DriveLiteResult.CouldNotVerify(DriveLiteFailure.INVALID_NUMBER)
}

@ConsistentCopyVisibility
internal data class Rational private constructor(
    val numerator: BigInteger,
    val denominator: BigInteger,
) : Comparable<Rational> {
    val isZero: Boolean
        get() = sign == 0

    val sign: Int
        get() = numerator.signum()

    operator fun unaryMinus(): Rational = Rational(-numerator, denominator)

    fun abs(): Rational = if (sign < 0) -this else this

    operator fun plus(other: Rational): Rational = of(
        numerator * other.denominator + other.numerator * denominator,
        denominator * other.denominator,
    )

    operator fun minus(other: Rational): Rational = of(
        numerator * other.denominator - other.numerator * denominator,
        denominator * other.denominator,
    )

    operator fun times(other: Rational): Rational =
        of(numerator * other.numerator, denominator * other.denominator)

    operator fun div(other: Rational): Rational =
        of(numerator * other.denominator, denominator * other.numerator)

    override fun compareTo(other: Rational): Int =
        (numerator * other.denominator).compareTo(other.numerator * denominator)

    fun squareRoot(): Rational? {
        val (root, remainder) = numerator.sqrtAndRemainder()
        if (remainder.signum() != 0) return null
        val (divisor, divisorRemainder) = denominator.sqrtAndRemainder()
        return if (divisorRemainder.signum() == 0) Rational(root, divisor) else null
    }

    fun decimal(context: MathContext): BigDecimal = BigDecimal(numerator).divide(BigDecimal(denominator), context)

    fun display(): String = try {
        BigDecimal(numerator).divide(BigDecimal(denominator)).stripTrailingZeros().toPlainString()
    } catch (_: ArithmeticException) {
        "$numerator/$denominator"
    }

    companion object {
        // Check the original input length before trimming, matching or allocating integers.
        private val decimal = Regex("""[+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)""")
        private val fraction = Regex("""([+-]?[0-9]+)/([+-]?[0-9]+)""")

        fun parse(input: String): Rational? {
            if (input.length > DriveLiteVerifier.MAX_LITERAL_LENGTH) return null
            val text = input.trim()
            if (decimal.matches(text)) {
                val value = BigDecimal(text)
                return fromDecimal(value)
            }
            val match = fraction.matchEntire(text) ?: return null
            val (numerator, denominator) = match.destructured
            val divisor = BigInteger(denominator)
            return if (divisor.signum() == 0) null else of(BigInteger(numerator), divisor)
        }

        fun fromDecimal(value: BigDecimal): Rational =
            of(value.unscaledValue(), BigInteger.TEN.pow(value.scale()))

        fun of(numerator: BigInteger, denominator: BigInteger): Rational {
            val divisor = numerator.gcd(denominator)
            val signedDivisor = if (denominator.signum() < 0) -divisor else divisor
            return Rational(numerator / signedDivisor, denominator / signedDivisor)
        }
    }
}
