package io.github.ninbyo02.lami.drive

import io.github.ninbyo02.lami.math.findLatexMath
import io.github.ninbyo02.lami.ui.text.MarkdownCodeRepair
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DriveLiteChatVerifierTest {
    @Test
    fun verifiesExplicitClaimsInAReply() {
        val checks = verify(
            """
            計算すると、**０．１ ＋ ０．２ ＝ ０．３**です。
            - 90分は1.4時間です。
            - ７ ≥ ８ は成立です。
            """.trimIndent(),
        )

        assertEquals(
            listOf(DriveLiteResult.Verified("0.3"), DriveLiteResult.Corrected("1.5"), DriveLiteResult.Corrected("false")),
            checks.map { it.result },
        )
    }

    @Test
    fun checksArithmeticAnswersWrittenAsSentences() {
        val answers = listOf(
            "4 x 5 は 20 です。" to DriveLiteResult.Verified("20"),
            "4×5は20です。" to DriveLiteResult.Verified("20"),
            "4 × 5 の答えは **19** です。" to DriveLiteResult.Corrected("20"),
            "4 × 5 を計算すると、20になります。" to DriveLiteResult.Verified("20"),
            "4 x 5 is 20." to DriveLiteResult.Verified("20"),
            "4 x 5 equals 19." to DriveLiteResult.Corrected("20"),
        )
        for ((reply, expected) in answers) {
            assertEquals(reply, listOf(expected), verify(reply).map { it.result })
        }
    }

    @Test
    fun handlesSignedValuesGroupedDigitsAndFractionsExactly() {
        val answers = listOf(
            "1,234 × 2 = 2,468." to "2468",
            "-1.5 - -2 = .5" to "0.5",
            """\(1/2 \div 3/4 = \frac{2}{3}\)""" to "2/3",
            "12/4=3" to "3",
            "1/2 / 3/4 = 2/3" to "2/3",
        )
        for ((answer, expected) in answers) {
            assertEquals(answer, DriveLiteResult.Verified(expected), verify(answer).single().result)
        }
        assertEquals(
            DriveLiteResult.CouldNotVerify(DriveLiteFailure.DIVISION_BY_ZERO),
            verify("12 ÷ 0 = 0").single().result,
        )
    }

    @Test
    fun evaluatesCompoundExpressionsInOrderAndKeepsExactNumbers() {
        val claims = mapOf(
            "(12 + 8) × 3 = 60" to DriveLiteResult.Verified("60"),
            "2 + 3 × 4 は 20 です。" to DriveLiteResult.Corrected("14"),
            "(0.1 + 0.2)^2 = 0.09" to DriveLiteResult.Verified("0.09"),
            "2^3^2 = 512" to DriveLiteResult.Verified("512"),
            "2**3 = 8" to DriveLiteResult.Verified("8"),
            "2⁻³ = 1/8" to DriveLiteResult.Verified("0.125"),
            "-2^2 = 4" to DriveLiteResult.Corrected("-4"),
            "(-2)^2 = 4" to DriveLiteResult.Verified("4"),
            "２の１０乗は1024です。" to DriveLiteResult.Verified("1024"),
            "2^(1 + 2) = 8" to DriveLiteResult.Verified("8"),
            """\(\frac{3}{2}^{2} = 2.25\)""" to DriveLiteResult.Verified("2.25"),
            "(1/2 + 1/3) × 6 = 5" to DriveLiteResult.Verified("5"),
        )
        for ((reply, expected) in claims) assertEquals(reply, expected, verify(reply).singleOrNull()?.result)
    }

    @Test
    fun checksExactSquareRootsAndEquivalentRadicals() {
        val claims = mapOf(
            "(√81 + 2^3) × 2 = 34" to "34",
            "sqrt(0.04) = 0.2" to "0.2",
            "ルート81 は 9 です。" to "9",
            "√(4/9) = 2/3" to "2/3",
            "√2 × √8 = 4" to "4",
            "√2^2 = 2" to "2",
            "√8 = 2√2" to "2√2",
            "√32 - √18 = √2" to "√2",
            """\sqrt{\frac{1}{4} + \frac{3}{4}} = 1""" to "1",
        )
        for ((reply, expected) in claims) assertEquals(reply, DriveLiteResult.Verified(expected), verify(reply).singleOrNull()?.result)
    }

    @Test
    fun checksRoundedAndTruncatedClaimsAtTheDisplayedPrecision() {
        val claims = mapOf(
            "√2 ≈ 1.4142" to DriveLiteResult.Verified("1.4142", approximate = true),
            "√2 は約1.4140です。" to DriveLiteResult.Corrected("1.4142", approximate = true),
            "√2 = 1.41421" to DriveLiteResult.Corrected("1.41421356237", approximate = true),
            "√3 = 1.7320..." to DriveLiteResult.Verified("1.7320", approximate = true),
            "√2 + √3 ≒ 3.1463" to DriveLiteResult.Verified("3.1463", approximate = true),
            "√(2 + √3) ≈ 1.9319" to DriveLiteResult.Verified("1.9319", approximate = true),
            "2^-3 ≈ 0.13" to DriveLiteResult.Verified("0.13", approximate = true),
            "1 ÷ 3 ≈ 0.333" to DriveLiteResult.Verified("0.333", approximate = true),
        )
        for ((reply, expected) in claims) assertEquals(reply, expected, verify(reply).singleOrNull()?.result)
    }

    @Test
    fun usesTheQuestionWhenTheAnswerOnlyContainsTheResult() {
        assertEquals(
            DriveLiteResult.Verified("34"),
            verify("34です。", "(√81 + 2^3) × 2 はいくつですか？").single().result,
        )
        assertEquals(
            DriveLiteResult.Verified("1.4142", approximate = true),
            verify("1.4142です。", "√2 は？").single().result,
        )
        assertEquals(
            DriveLiteResult.Verified("2√2"),
            verify("2√2", "√8 は？").single().result,
        )
    }

    @Test
    fun checksEachRowOfAnAlignedCalculationAgainstItsOriginalExpression() {
        val checks = verify(
            """
            途中式です。
            \[
            \begin{aligned}
              (\sqrt{81}+2^{3})\times2 &= 9\times 2 \\
                 & = 34
            \end{aligned}
            \]
            """.trimIndent(),
        )
        assertEquals(listOf(DriveLiteResult.Corrected("34"), DriveLiteResult.Verified("34")), checks.map { it.result })
    }

    @Test
    fun acceptsStandaloneAlignmentAndChainedEqualities() {
        val checks = verify(
            """
            \begin{align*}
            (8+4)\div2 &= 12\div2 = 6 \\[4pt]
            \dfrac{2}{3} + \dfrac{1}{3} &= 1 \tag{2}
            \end{align*}
            """.trimIndent(),
        )
        assertEquals(
            listOf(DriveLiteResult.Verified("6"), DriveLiteResult.Verified("6"), DriveLiteResult.Verified("1")),
            checks.map { it.result },
        )
    }

    @Test
    fun checksLineWrappedFormulasAndSeparatelyDelimitedOperands() {
        assertEquals(
            DriveLiteResult.Verified("17"),
            verify("\\[\n\\sqrt{81} +\n2^{3} =\n17\n\\]").single().result,
        )
        assertEquals(
            DriveLiteResult.Verified("9"),
            verify("""\(\sqrt{81}\) は \(9\) です。""").single().result,
        )
        assertTrue(verify("> \\[\n\\sqrt{81}=8\n\\]").isEmpty())
    }

    @Test
    fun checksOhmsLawInDisplayMathAndInProse() {
        val reply = """
            \[I = \frac{12V}{6\Omega} = 2A\]
            抵抗は \(R = \frac{3\,\mathrm{V}}{0.5\,\text{A}} = 6\,\mathrm{\Omega}\) です。
        """.trimIndent()
        assertEquals(
            listOf(DriveLiteResult.Verified("2 A"), DriveLiteResult.Verified("6 Ω")),
            verify(reply).map { it.result },
        )
    }

    @Test
    fun distinguishesWrongMagnitudesAndIncompatibleElectricalUnits() {
        val claims = mapOf(
            """\[I=\frac{12V}{6\Omega}=3A\]""" to DriveLiteResult.Corrected("2 A"),
            """\[I=\frac{12V}{6\Omega}=2V\]""" to DriveLiteResult.Corrected("2 A"),
            """\[I=\frac{12V}{6\Omega}=2\]""" to DriveLiteResult.Corrected("2 A"),
            "12 V ÷ 6 kΩ = 2 mA" to DriveLiteResult.Verified("2 mA"),
            "12 V ÷ 6 kΩ = 2 A" to DriveLiteResult.Corrected("0.002 A"),
            "0.5 A = 500 mA" to DriveLiteResult.Verified("500 mA"),
            "2 A × 12 V = 24 W" to DriveLiteResult.Verified("24 W"),
            "2 A + 3 V = 5 A" to DriveLiteResult.CouldNotVerify(DriveLiteFailure.INCOMPATIBLE_UNITS),
            """\[I=\frac{12}{6}=2A\]""" to DriveLiteResult.CouldNotVerify(DriveLiteFailure.UNSUPPORTED_EXPRESSION),
        )
        for ((reply, expected) in claims) assertEquals(reply, expected, verify(reply).singleOrNull()?.result)
        assertTrue(verify("""\[I=\frac{V}{R}\]""").isEmpty())
    }

    @Test
    fun streamedChecksTrackOnlyClosedVisibleFormulas() {
        val verifier = DriveLiteChatVerifier.Streaming()
        fun check(text: String) = verifier.verify(text, findLatexMath(text)).map { it.result }
        val open = """\[I=\frac{12V}{6\Omega}=2A"""
        val closed = open + """\]"""
        val expected = listOf(DriveLiteResult.Verified("2 A"))

        assertTrue(check(open).isEmpty())
        assertTrue(check(open + "\\").isEmpty())
        assertEquals(expected, check(closed))
        assertEquals(expected, check(closed + "\n\n" + """\[R=\frac{3V}{0.5A}=6A"""))
        assertEquals(listOf(DriveLiteResult.Corrected("2 A")), check(closed.replace("2A", "2V")))
        assertTrue(check("> $closed").isEmpty())
        assertTrue(check("12 × 8 = 95").isEmpty())
    }

    @Test
    fun streamedDollarChecksWaitForLookaheadAndSkipRecoveredOpenBlocks() {
        val verifier = DriveLiteChatVerifier.Streaming()
        fun check(text: String) = verifier.verify(text, findLatexMath(text))
        val block = "$$\n\\frac{6}{2}=3\n$$"
        val inline = "\$2+3=5\$"

        assertTrue(check(block).isEmpty())
        assertEquals(DriveLiteResult.Verified("3"), check(block + "\n").single().result)
        assertTrue(check(inline).isEmpty())
        assertTrue(check(inline + "30").isEmpty())
        assertEquals(DriveLiteResult.Verified("5"), check(inline + "。").single().result)

        val recovered = "$$\n\\frac{6}{2}=3\n\n$$\\frac{9}{3}=3$$\n"
        assertEquals("""\frac{9}{3}=3""", check(recovered).single().tex)
    }

    @Test
    fun checksAnExactContinuationAgainstTheRoundedValueAfterAnApproximation() {
        val checks = verify(
            """
            \begin{aligned}
            \sqrt{2}&\approx 1.4142\\
            &=\frac{7071}{5000}
            \end{aligned}
            """.trimIndent(),
        )
        assertEquals(
            listOf(DriveLiteResult.Verified("1.4142", approximate = true), DriveLiteResult.Verified("1.4142")),
            checks.map { it.result },
        )
    }

    @Test
    fun checksNumericSubstitutionStepsAfterSymbolicIntegralRows() {
        val checks = verify(
            """
            $$\begin{aligned}
            \int_{0}^{2} (x^3-2x+1)\,dx &= \left[\frac{1}{4}x^4-x^2+x\right]_{0}^{2} \\
            &= \frac{1}{4}(2)^4-(2)^2+2 \\
            &= 4-3+2 \\
            &= 2
            \end{aligned}$$
            """.trimIndent(),
        )
        assertEquals(listOf(DriveLiteResult.Corrected("2"), DriveLiteResult.Verified("2")), checks.map { it.result })
    }

    @Test
    fun declinesUndefinedOrOversizedCalculations() {
        val failures = mapOf(
            "√(-4) = -2" to DriveLiteFailure.UNSUPPORTED_EXPRESSION,
            "2^9999999999 = 1" to DriveLiteFailure.UNSUPPORTED_EXPRESSION,
            "0^0 = 1" to DriveLiteFailure.UNSUPPORTED_EXPRESSION,
            "0^-1 = 1" to DriveLiteFailure.DIVISION_BY_ZERO,
            "3 / (2 - 2) = 1" to DriveLiteFailure.DIVISION_BY_ZERO,
            "2^0.5 = 1.4" to DriveLiteFailure.UNSUPPORTED_EXPRESSION,
        )
        for ((reply, reason) in failures) {
            assertEquals(reply, DriveLiteResult.CouldNotVerify(reason), verify(reply).singleOrNull()?.result)
        }
        val nested = "(".repeat(60) + "2^3" + ")".repeat(60)
        assertTrue(verify("$nested = 8").isEmpty())
    }

    @Test
    fun combinesAConciseAnswerWithTheImmediatelyPrecedingQuestion() {
        assertEquals(
            DriveLiteChatCheck(
                DriveLiteRequest.Arithmetic("12", DriveLiteOperator.MULTIPLY, "8", "95"),
                DriveLiteResult.Corrected("96"),
            ),
            verify("**95**です。", "１２かける８はいくつですか？").single(),
        )
        assertEquals(
            DriveLiteResult.Verified("96"),
            verify("The answer is 96.", "What is 12 * 8?").single().result,
        )
        assertEquals(DriveLiteResult.Verified("96"), verify("96", "12 × 8 = ?").single().result)
        assertEquals(DriveLiteResult.Verified("96"), verify("96", """\(12 \times 8\) は？""").single().result)
    }

    @Test
    fun combinesAQuantityOrTruthValueWithTheQuestion() {
        assertEquals(
            DriveLiteResult.Corrected("1.5"),
            verify("答えは 1時間です。", "90分は何時間？").single().result,
        )
        assertEquals(
            DriveLiteResult.Verified("1"),
            verify("1 m", "Convert 100 cm to m").single().result,
        )
        assertEquals(
            DriveLiteResult.Corrected("false"),
            verify("はい、成立します。", "3 ≤ 2 は成立しますか？").single().result,
        )
        assertEquals(DriveLiteResult.Verified("false"), verify("3は2以下ではありません。").single().result)
        assertEquals(DriveLiteResult.Corrected("false"), verify("3は5以上です。").single().result)
        assertEquals(DriveLiteResult.Verified("true"), verify("はい。", "3は5未満ですか？").single().result)
        assertEquals(DriveLiteResult.Corrected("1"), verify("100 cm", "Convert 100 cm to m").single().result)
    }

    @Test
    fun doesNotReadNumbersFromUnsupportedExpressionsOrQuotedText() {
        val unsupported = listOf(
            "2026-12-13です。",
            "2 + (3 × 4 = 14",
            "2^ = 8",
            "2026-12-13 = 2001",
            "1/2/3 = 0.5",
            "1,20 + 2 = 122",
            "4 × 5 は20ですか？",
            "「12 × 8 = 95」と書いてありました。",
            "> 12 × 8 = 95",
            "    12 × 8 = 95",
            "12 × 8 = 95？",
        )
        for (text in unsupported) assertTrue(text, verify(text).isEmpty())
        assertTrue(verify("95です。", "どのバスに乗ればいいですか？").isEmpty())
        assertTrue(verify("答えは 95 または 96 です。", "12 × 8 は？").isEmpty())
    }

    @Test
    fun keepsOneCheckPerRepeatedClaim() {
        val checks = verify(
            "12 × 8 = 95\n12 × 8 = 95",
            "別の式 1 + 1 は？",
        )
        assertEquals(1, checks.size)
        assertEquals(DriveLiteResult.Corrected("96"), checks.single().result)
    }

    @Test
    fun checksTheClaimAgainstTheQuestionEvenWhenTheDisplayedEquationIsCorrect() {
        val review = review("6×5=30", "6×6はいくつですか？")
        assertEquals(DriveLiteResult.Corrected("36"), finalResult(review))
        assertEquals(DriveLiteResult.Verified("30"), review.steps.single().result)
        assertEquals(DriveLiteResult.Verified("36"), finalResult(review("6×5+6=36", "6×6はいくつですか？")))
    }

    @Test
    fun checksTheDeclaredAnswerEvenWhenTheStepsGiveTheRightValue() {
        val question = "6×6を計算してください。"
        for (reply in listOf(
            "6×6=36\n答えは37です。",
            "6×6=36。答えは37です。",
            "**最終答え：37**\n\n6×6=36",
            "6×6=36\n\n### 答え\n\n37",
            "6×6=36. The final answer is 37.",
        )) {
            val result = review(reply, question)
            assertEquals(reply, DriveLiteResult.Corrected("36"), finalResult(result))
            assertEquals(reply, DriveLiteResult.Verified("36"), result.steps.single().result)
        }
    }

    @Test
    fun completedRepliesCheckTheNinthAndLaterSteps() {
        val plain = (1..9).joinToString("\n") { n -> "$n + 1 = " + if (n == 9) "99" else (n + 1).toString() }
        val checked = review(plain, "9+1は？")
        assertEquals(9, checked.steps.size)
        assertEquals(DriveLiteResult.Corrected("10"), checked.steps.last().result)
        assertEquals(DriveLiteResult.Corrected("10"), finalResult(checked))

        val aligned = "\\[\\begin{aligned}\n" +
            (1..9).joinToString(" \\\\\n") { n -> "$n+1 &= " + if (n == 9) "99" else (n + 1).toString() } +
            "\n\\end{aligned}\\]"
        assertEquals(9, review(aligned).steps.size)
        assertEquals(DriveLiteResult.Corrected("10"), review(aligned).steps.last().result)
        assertEquals(DriveLiteResult.Corrected("10"), finalResult(review(aligned, "9+1は？")))

        val blocks = (1..33).joinToString("\n") { n -> "\\[$n+1=" + if (n == 33) "99\\]" else (n + 1).toString() + "\\]" }
        assertEquals(33, review(blocks).steps.size)
        assertEquals(DriveLiteResult.Corrected("34"), review(blocks).steps.last().result)
    }

    @Test
    fun usesTheRequestedUnitForTheFinalAnswer() {
        assertEquals(DriveLiteResult.Corrected("100"), finalResult(review("1 m = 1000 mm", "1 mは何cm？")))
        assertEquals(DriveLiteResult.Corrected("100"), finalResult(review("1 m → 1000 mm", "1 mは何cm？")))
        assertEquals(DriveLiteResult.Corrected("100"), finalResult(review("100 mmです。", "1 mは何cm？")))
        assertEquals(DriveLiteResult.Verified("100"), finalResult(review("100 cmです。", "1 mは何cm？")))
        assertEquals(DriveLiteResult.Corrected("3300 V"), finalResult(review("3.3 kVです。", "3.3 kVは何V？")))
        assertEquals(DriveLiteResult.Verified("3300 V"), finalResult(review("3300 Vです。", "3.3 kVは何V？")))
        assertEquals(DriveLiteFinalAnswerCheck.Unverified.UNIT, review("100です。", "1 mは何cm？").finalAnswer)
    }

    @Test
    fun checksLabeledCalculationTablesAndNaturalPhrasing() {
        val table = """
            | 計算 | 回答 |
            | --- | --- |
            | 6×6 | 35 |
        """.trimIndent()
        assertEquals(DriveLiteResult.Corrected("36"), review(table).steps.single().result)
        assertEquals(DriveLiteResult.Corrected("36"), finalResult(review(table, "6×6は？")))
        val sentence = "6×6の計算をすると、35になります。"
        assertEquals(DriveLiteResult.Corrected("36"), review(sentence).steps.single().result)
        assertEquals(DriveLiteResult.Corrected("36"), finalResult(review(sentence, "6×6は？")))
    }

    @Test
    fun decimalOperandsAndFractionAnswerHeadingsSurviveMarkdownRepair() {
        val decimal = review(MarkdownCodeRepair.repair("0.1 + 0.2 は **0.3** です。"), "0.1＋0.2はいくつですか？")
        assertEquals(DriveLiteResult.Verified("0.3"), finalResult(decimal))
        assertEquals(listOf(DriveLiteResult.Verified("0.3")), decimal.steps.map { it.result })

        val fraction = "**答え**\n\n$$\\frac{17}{24} + \\frac{5}{18} = \\frac{71}{72}$$\n\n（分数で答える場合）"
        assertEquals(
            DriveLiteResult.Verified("71/72"),
            finalResult(review(MarkdownCodeRepair.repair(fraction), "17/24＋5/18はいくつですか？")),
        )
    }

    @Test
    fun verifiesLabeledFinalTableValueAgainstTheCalculationBeforeAFormatInstruction() {
        val question = "8673×749を計算してください。途中式と最終答えを表にしてください。"
        val wrong = """
            8673 × 9 = 78057

            ### 最終結果

            | 項目 | 内容 |
            | :--- | :--- |
            | **途中式** | 8673 × 9 |
            | **最終答え** | **67,555,777** |

            以上です。
        """.trimIndent()
        assertEquals(DriveLiteResult.Corrected("6496077"), finalResult(review(wrong, question)))
        assertEquals(DriveLiteResult.Verified("78057"), review(wrong, question).steps.single().result)
        assertEquals(DriveLiteResult.Verified("6496077"), finalResult(review(wrong.replace("67,555,777", "6,496,077"), question)))
        assertEquals(
            DriveLiteFinalAnswerCheck.Unverified.QUESTION,
            review(wrong, "$question その結果に1を加えてください。").finalAnswer,
        )
    }

    @Test
    fun findsMixedDurationBeforeItsExplanationAndAppliesTheRequestedFormat() {
        val question = "90分は何時間ですか？"
        val reply = """
            90分は**1時間と30分**です。

            **計算方法:**

            * 1時間は60分です。
            * 90分を60分で割ると、1時間で30分が余ります ($90 \div 60 = 1$ あまり $30$)
        """.trimIndent()
        assertEquals(DriveLiteResult.Verified("1.5"), finalResult(review(reply, question)))
        assertTrue(review(reply, question).steps.none { it.result is DriveLiteResult.Corrected })
        assertEquals(DriveLiteResult.Corrected("1.5"), finalResult(review(reply.replace("1時間と30分", "1時間と15分"), question)))
        assertEquals(DriveLiteResult.Corrected("1.5"), finalResult(review(reply, "${question}小数で答えてください。")))
        assertEquals(DriveLiteResult.Corrected("1.5"), finalResult(review("1時間30分", "${question}時間だけで答えてください。")))
        assertEquals(DriveLiteResult.Corrected("1.5"), finalResult(review("3/2時間", "${question}小数で答えてください。")))
        assertEquals(DriveLiteResult.Verified("1.5"), finalResult(review("1.5時間", "${question}小数で答えてください。")))
        assertEquals(DriveLiteResult.Corrected("5400"), finalResult(review("1時間30分", "90分は何秒ですか？")))
    }

    @Test
    fun reportsUnverifiedAnswersAndStepsWithoutCertifyingAmbiguousClaims() {
        val ambiguous = review("6×6=36\n答えは36または37です。", "6×6は？")
        assertEquals(DriveLiteFinalAnswerCheck.Unverified.ANSWER, ambiguous.finalAnswer)
        assertEquals(DriveLiteResult.Verified("36"), ambiguous.steps.single().result)
        val codeOnly = DriveLiteChatVerifier.review(emptyList(), "6×6は？")
        assertEquals(DriveLiteFinalAnswerCheck.Unverified.ANSWER, codeOnly.finalAnswer)
        val trigonometry = review("""\[\sin(30^\circ)=0.6\]""", "sin(30°)を計算してください。")
        assertEquals(DriveLiteFinalAnswerCheck.Unverified.QUESTION, trigonometry.finalAnswer)
        assertTrue(trigonometry.hasUnparsedSteps)
        assertTrue(review("6×6=35\n" + "あ".repeat(32768), "6×6は？").replyTooLong)
    }

    private fun review(reply: String, question: String? = null) = DriveLiteChatVerifier.review(listOf(reply), question)

    private fun finalResult(review: DriveLiteChatReview) =
        (review.finalAnswer as? DriveLiteFinalAnswerCheck.Checked)?.check?.result

    private fun verify(reply: String, question: String? = null): List<DriveLiteChatCheck> {
        val review = review(reply, question)
        return listOfNotNull((review.finalAnswer as? DriveLiteFinalAnswerCheck.Checked)?.check) + review.steps
    }
}
