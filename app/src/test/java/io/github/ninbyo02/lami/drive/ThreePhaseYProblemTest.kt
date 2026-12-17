package io.github.ninbyo02.lami.drive

import java.math.BigDecimal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThreePhaseYProblemTest {
    @Test
    fun readsScreenshotConditionsAndVerifiesEveryAnswer() {
        val problem = """
            三相交流の基本計算と応用（Y結線・Δ結線・消費電力）
            例題1：Y結線（スター結線）の電流と消費電力
            線間電圧 V_L = ２００ [V] の対称三相交流電源に、1相あたりの抵抗 R = ６ [Ω]、
            誘導性リアクタンス X_L = ８ [Ω] の負荷をY結線で接続しました。
        """.trimIndent()
        val fields = requireNotNull(readThreePhaseYFields(problem))
        assertEquals(ThreePhaseYFields("200", "6", "8"), fields)
        val solution = solveThreePhaseY(requireNotNull(fields.conditions()))
        assertEquals(ThreePhaseYAnswer(BigDecimal("115.47"), BigDecimal("11.55"), BigDecimal("2400.00")), solution.answer)
        assertEquals(ThreePhaseYVerification.VERIFIED, solution.verification)
        for (wrong in listOf(
            solution.answer.copy(phaseVoltage = BigDecimal("200.00")),
            solution.answer.copy(lineCurrent = BigDecimal("20.00")),
            solution.answer.copy(activePower = BigDecimal("7200.00")),
        )) {
            assertEquals(ThreePhaseYVerification.MISMATCH, verifyThreePhaseY(solution.conditions, wrong))
        }
    }

    @Test
    fun acceptsDecimalUnitsAndLeavesConflictingValuesForReview() {
        val text = "平衡三相Y結線。線間電圧は0.2kV、抵抗(R): 6000 mΩ、リアクタンス X_L = 8Ω。"
        assertEquals(ThreePhaseYFields("200", "6", "8"), readThreePhaseYFields(text))
        assertEquals(ThreePhaseYFields("", "6", "8"), readThreePhaseYFields("$text 線間電圧は別記の400 V。 V_L=400V。"))
        assertEquals(ThreePhaseYFields("", "6", "8"), readThreePhaseYFields("平衡Y結線。相電圧は200 V、R=6Ω、X=8Ω。"))
        assertNull(readThreePhaseYFields(text.replace("平衡", "不平衡")))
        assertNull(readThreePhaseYFields(text.replace("Y結線", "Δ結線")))
        assertNull(readThreePhaseYFields("$text 抵抗とリアクタンスを並列に接続した。"))
        assertTrue(isThreePhaseYSolveRequest("この問題を解いて下さい", 1))
        assertTrue(isThreePhaseYSolveRequest("$text 求めてください", 0))
        assertFalse(isThreePhaseYSolveRequest("この問題を解いて下さい", 2))
        assertFalse(isThreePhaseYSolveRequest("画像を説明して", 1))
    }

    @Test
    fun naturalQuestionUsesTheBalancedYSolverAndRejectsTheRecordedWrongValues() {
        val prompt = "平衡三相Y結線で、線間電圧は400 V、各相の抵抗は12 Ω、リアクタンスは9 Ωです。" +
            "相電圧、線電流、有効電力はそれぞれいくつですか？"
        assertTrue(isThreePhaseYSolveRequest(prompt, 0))
        assertFalse(isThreePhaseYSolveRequest(prompt.replace("平衡", "不平衡"), 0))
        assertFalse(isThreePhaseYSolveRequest(prompt.replace("Y結線", "Δ結線"), 0))
        assertFalse(isThreePhaseYSolveRequest("平衡三相Y結線の例はいくつありますか？", 0))
        val solution = solveThreePhaseY(requireNotNull(readThreePhaseYFields(prompt)?.conditions()))
        assertEquals(ThreePhaseYAnswer(BigDecimal("230.94"), BigDecimal("15.40"), BigDecimal("8533.33")), solution.answer)
        assertEquals(ThreePhaseYVerification.VERIFIED, solution.verification)
        val recorded = ThreePhaseYAnswer(BigDecimal("231.01"), BigDecimal("26.49"), BigDecimal("10000"))
        assertEquals(ThreePhaseYVerification.MISMATCH, verifyThreePhaseY(solution.conditions, recorded))
    }

    @Test
    fun checksExactHalfUpRoundingAndValidatesInputs() {
        val conditions = requireNotNull(ThreePhaseYFields("1", "200", "0").conditions())
        val solution = solveThreePhaseY(conditions)
        assertEquals(BigDecimal("0.01"), solution.answer.activePower)
        assertEquals(ThreePhaseYVerification.VERIFIED, solution.verification)
        assertEquals(
            ThreePhaseYVerification.MISMATCH,
            verifyThreePhaseY(conditions, solution.answer.copy(activePower = BigDecimal("0.00"))),
        )
        val reactive = solveThreePhaseY(requireNotNull(ThreePhaseYFields("200", "0", "-8").conditions()))
        assertEquals(BigDecimal("0.00"), reactive.answer.activePower)
        assertEquals(ThreePhaseYVerification.VERIFIED, reactive.verification)
        assertNull(ThreePhaseYFields("0", "6", "8").conditions())
        assertNull(ThreePhaseYFields("200", "-6", "8").conditions())
        assertNull(ThreePhaseYFields("200", "0", "0").conditions())
        assertNull(ThreePhaseYFields("20,00", "6", "8").conditions())
    }

    @Test
    fun signedCrtPreservesLargeAndCancellingDecimalProducts() {
        val a = listOf(BigDecimal("96245487000.0125"), BigDecimal("-96245487000"), BigDecimal("0.002"))
        val b = listOf(BigDecimal("40000000"), BigDecimal("40000000"), BigDecimal("-123.789"))
        for (sign in listOf(BigDecimal.ONE, -BigDecimal.ONE)) {
            val signed = a.map { it * sign }
            val expected = signed.zip(b).fold(BigDecimal.ZERO) { sum, (left, right) -> sum + left * right }
            val actual = Ozaki2DotProduct.dot(signed, b)
            assertNotNull(actual)
            assertEquals(0, expected.compareTo(requireNotNull(actual)))
        }
        assertNull(Ozaki2DotProduct.dot(listOf(BigDecimal("1E120"), BigDecimal.ONE), List(2) { BigDecimal.ONE }))
    }
}
