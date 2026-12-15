package io.github.ninbyo02.lami.ui.text

import io.github.ninbyo02.lami.math.findLatexMath
import io.github.ninbyo02.lami.math.shouldPrepareLatexMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LatexMarkdownTest {
    @Test
    fun preparesTheRendererForStreamedMathAndSkipsCurrencyAndCode() {
        assertTrue(shouldPrepareLatexMath("計算します。\n\n$$\n"))
        assertTrue(shouldPrepareLatexMath("計算は \\("))
        assertTrue(shouldPrepareLatexMath("答えは \$2^3\$ です。"))
        assertFalse(shouldPrepareLatexMath("The price is \$10"))
        assertFalse(shouldPrepareLatexMath("Code: `\\(x^2\\)`"))
    }

    @Test
    fun findsInlineAndMultilineFormulasAndLeavesCurrencyAndCodeAsText() {
        val text = "Price: \$5 or \$10. Code: \u0060\$x\$ \u0060. " +
            "Result is \\(2^3\\).\n\\[\n\\begin{aligned}2^3&=8\\\\&=4+4\\end{aligned}\n\\]"
        val math = findLatexMath(text)
        assertEquals(listOf(false, true), math.map { it.display })
        assertEquals("2^3", math.first().tex)
        assertTrue(math.last().tex.startsWith("\\begin{aligned}"))
        assertEquals("\\(2^3\\)", text.substring(math.first().start, math.first().end))
    }

    @Test
    fun escapesSourceWhileMakingTheFormulaAvailableToTheRenderer() {
        val text = "**Result** \\(2<3\\) <img src='https://example.org/x'> [link](javascript:alert%281%29)"
        val html = renderLatexMarkdown(text, findLatexMath(text))
        assertTrue(html.contains("<strong>Result</strong>"))
        assertTrue(html.contains("data-tex=\"2&lt;3\""))
        assertTrue(html.contains("&lt;img"))
        assertFalse(html.contains("href=\"javascript:"))
    }

    @Test
    fun recoversAnUnclosedDisplayBeforeTheNextDisplayAndMarkdownHeading() {
        val text = """
            $$
            f'(x)=\frac{d}{dx}(x^3-2x+1)

            $$\large f'(x)=3x^2-2$$

            ### 定積分

            $$\int f(x)\,dx=\frac{1}{4}x^4-x^2+x+C$$
        """.trimIndent()
        val formulas = findLatexMath(text)
        assertEquals(
            listOf("""f'(x)=\frac{d}{dx}(x^3-2x+1)""", """\large f'(x)=3x^2-2""", """\int f(x)\,dx=\frac{1}{4}x^4-x^2+x+C"""),
            formulas.map { it.tex },
        )
        val html = renderLatexMarkdown(text, formulas)
        assertTrue(html.contains("<h3>定積分</h3>"))
        assertEquals(3, Regex("data-tex=").findAll(html).count())
    }

    @Test
    fun rendersBoldJapaneseWordsNextToClosingPunctuation() {
        val text = "数学における**変化の割合（微分）**と**蓄積・面積（積分）**を扱います。"
        val html = renderLatexMarkdown(normalizeJapaneseMarkdownEmphasis(text), emptyList())
        assertTrue(html.contains("<strong>変化の割合（微分）</strong>"))
        assertTrue(html.contains("<strong>蓄積・面積（積分）</strong>"))
    }
}
