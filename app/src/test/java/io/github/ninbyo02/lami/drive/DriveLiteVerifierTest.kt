package io.github.ninbyo02.lami.drive

import org.junit.Assert.assertEquals
import org.junit.Test

class DriveLiteVerifierTest {
    @Test
    fun arithmeticVerifiesEquivalentDecimalAndFractionClaims() {
        assertEquals(
            DriveLiteResult.Verified("0.3"),
            arithmetic("0.1", DriveLiteOperator.ADD, "0.2", "3/10"),
        )
        assertEquals(
            DriveLiteResult.Verified("-0.5"),
            arithmetic(".5", DriveLiteOperator.SUBTRACT, "1.", "-0.500"),
        )
        assertEquals(
            DriveLiteResult.Verified("-0.5"),
            arithmetic("2/3", DriveLiteOperator.MULTIPLY, "3/-4", "-1/2"),
        )
        assertEquals(
            DriveLiteResult.Verified("0"),
            arithmetic("-0.000", DriveLiteOperator.ADD, "0/-7", "+0"),
        )
    }

    @Test
    fun divisionKeepsNonterminatingResultsAsExactReducedFractions() {
        assertEquals(
            DriveLiteResult.Verified("1/3"),
            arithmetic("1", DriveLiteOperator.DIVIDE, "3", "2/6"),
        )
        assertEquals(
            DriveLiteResult.Corrected("-1/3"),
            arithmetic("1", DriveLiteOperator.DIVIDE, "-3", "-0.333333333333333333333333333333"),
        )
        assertEquals(
            DriveLiteResult.Verified("0.125"),
            arithmetic("1", DriveLiteOperator.DIVIDE, "8", "1/8"),
        )
    }

    @Test
    fun zeroDenominatorAndZeroDivisorHaveDistinctFailures() {
        assertEquals(
            DriveLiteResult.CouldNotVerify(DriveLiteFailure.INVALID_NUMBER),
            arithmetic("1/0", DriveLiteOperator.ADD, "1", "2"),
        )
        assertEquals(
            DriveLiteResult.CouldNotVerify(DriveLiteFailure.DIVISION_BY_ZERO),
            arithmetic("1", DriveLiteOperator.DIVIDE, "-0/9", "0"),
        )
    }

    @Test
    fun arithmeticIsExactBeyondPrimitiveIntegerAndFloatingPointRanges() {
        assertEquals(
            DriveLiteResult.Corrected("9007199254740993"),
            arithmetic("9007199254740992", DriveLiteOperator.ADD, "1", "9007199254740992"),
        )
        val largestLiteral = "9".repeat(128)
        val square = "9".repeat(127) + "8" + "0".repeat(127) + "1"
        assertEquals(
            DriveLiteResult.Corrected(square),
            arithmetic(largestLiteral, DriveLiteOperator.MULTIPLY, largestLiteral, "0"),
        )
    }

    @Test
    fun conversionsUseExactFactorsForEachSupportedDimension() {
        val cases = listOf(
            DriveLiteRequest.Conversion("1.25", DriveLiteUnit.KILOMETER, DriveLiteUnit.METER, "1250") to
                DriveLiteResult.Verified("1250"),
            DriveLiteRequest.Conversion("1", DriveLiteUnit.CENTIMETER, DriveLiteUnit.MILLIMETER, "100") to
                DriveLiteResult.Corrected("10"),
            DriveLiteRequest.Conversion("250", DriveLiteUnit.MILLIGRAM, DriveLiteUnit.GRAM, "1/4") to
                DriveLiteResult.Verified("0.25"),
            DriveLiteRequest.Conversion("3/2", DriveLiteUnit.KILOGRAM, DriveLiteUnit.GRAM, "1500") to
                DriveLiteResult.Verified("1500"),
            DriveLiteRequest.Conversion("1", DriveLiteUnit.SECOND, DriveLiteUnit.MILLISECOND, "1000") to
                DriveLiteResult.Verified("1000"),
            DriveLiteRequest.Conversion("90", DriveLiteUnit.MINUTE, DriveLiteUnit.HOUR, "1.5") to
                DriveLiteResult.Verified("1.5"),
            DriveLiteRequest.Conversion("1", DriveLiteUnit.SECOND, DriveLiteUnit.MINUTE, "0.0167") to
                DriveLiteResult.Corrected("1/60"),
        )
        for ((request, result) in cases) {
            assertEquals(request.toString(), result, DriveLiteVerifier.verify(request))
        }
    }

    @Test
    fun conversionRejectsIncompatibleUnits() {
        assertEquals(
            DriveLiteResult.CouldNotVerify(DriveLiteFailure.INCOMPATIBLE_UNITS),
            DriveLiteVerifier.verify(
                DriveLiteRequest.Conversion("1", DriveLiteUnit.METER, DriveLiteUnit.GRAM, "1"),
            ),
        )
    }

    @Test
    fun thresholdHandlesEveryOperatorAtExactEquality() {
        val expected = mapOf(
            DriveLiteComparison.LESS_THAN to false,
            DriveLiteComparison.LESS_OR_EQUAL to true,
            DriveLiteComparison.EQUAL to true,
            DriveLiteComparison.GREATER_OR_EQUAL to true,
            DriveLiteComparison.GREATER_THAN to false,
        )
        for ((comparison, truth) in expected) {
            assertEquals(
                DriveLiteResult.Verified(truth.toString()),
                DriveLiteVerifier.verify(DriveLiteRequest.Threshold("0.125", comparison, "1/8", truth)),
            )
            assertEquals(
                DriveLiteResult.Corrected(truth.toString()),
                DriveLiteVerifier.verify(DriveLiteRequest.Threshold("0.125", comparison, "1/8", !truth)),
            )
        }
    }

    @Test
    fun thresholdComparesSignedRationalsWithoutRounding() {
        assertEquals(
            DriveLiteResult.Corrected("true"),
            DriveLiteVerifier.verify(
                DriveLiteRequest.Threshold("-1/3", DriveLiteComparison.LESS_THAN, "-0.333333333333333333", false),
            ),
        )
        assertEquals(
            DriveLiteResult.Verified("true"),
            DriveLiteVerifier.verify(
                DriveLiteRequest.Threshold("9007199254740993", DriveLiteComparison.GREATER_THAN, "9007199254740992", true),
            ),
        )
    }

    @Test
    fun numberInputRejectsMalformedOrOversizedFields() {
        val invalid = listOf("", " ", ".", "NaN", "Infinity", "1e99999", "1,000", "1 + 2", "１",
            "1 / 2", "1/2/3", "0/0", "9".repeat(129), " ".repeat(128) + "1")
        val result = DriveLiteResult.CouldNotVerify(DriveLiteFailure.INVALID_NUMBER)
        for (text in invalid) {
            assertEquals(text, result, arithmetic(text, DriveLiteOperator.ADD, "1", "0"))
            assertEquals(text, result, arithmetic("0", DriveLiteOperator.ADD, text, "0"))
            assertEquals(text, result, arithmetic("0", DriveLiteOperator.ADD, "0", text))
        }
        assertEquals(
            DriveLiteResult.Verified("0.5"),
            arithmetic(" 1/2 ", DriveLiteOperator.ADD, " 0 ", " .5 "),
        )
    }

    @Test
    fun conversionAndThresholdRejectInvalidNumbers() {
        val result = DriveLiteResult.CouldNotVerify(DriveLiteFailure.INVALID_NUMBER)
        assertEquals(
            result,
            DriveLiteVerifier.verify(
                DriveLiteRequest.Conversion("1", DriveLiteUnit.GRAM, DriveLiteUnit.MILLIGRAM, "1e3"),
            ),
        )
        assertEquals(
            result,
            DriveLiteVerifier.verify(
                DriveLiteRequest.Threshold("1", DriveLiteComparison.GREATER_THAN, "1/0", false),
            ),
        )
    }

    private fun arithmetic(left: String, operator: DriveLiteOperator, right: String, claimed: String) =
        DriveLiteVerifier.verify(DriveLiteRequest.Arithmetic(left, operator, right, claimed))
}
