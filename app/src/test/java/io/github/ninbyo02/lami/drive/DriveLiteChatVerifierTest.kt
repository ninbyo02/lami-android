package io.github.ninbyo02.lami.drive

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
        assertTrue(verify("100 cm", "Convert 100 cm to m").isEmpty())
    }

    @Test
    fun doesNotReadNumbersFromUnsupportedExpressionsOrQuotedText() {
        val unsupported = listOf(
            "2026-12-13です。",
            "1 + 2 + 3 = 6",
            "2**3 = 8",
            "2² = 4",
            "1/2/3 = 0.5",
            "1 ÷ 3 ≈ 0.333",
            "1 ÷ 3 = 0.333...",
            "1,20 + 2 = 122",
            "4 × 5 は約20です。",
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
    fun keepsOneCheckPerClaimAndUsesExplicitEquationsBeforeConciseAnswers() {
        val checks = verify(
            "12 × 8 = 95\n12 × 8 = 95",
            "別の式 1 + 1 は？",
        )
        assertEquals(1, checks.size)
        assertEquals(DriveLiteResult.Corrected("96"), checks.single().result)
    }

    private fun verify(reply: String, question: String? = null) = DriveLiteChatVerifier.verify(listOf(reply), question)
}
