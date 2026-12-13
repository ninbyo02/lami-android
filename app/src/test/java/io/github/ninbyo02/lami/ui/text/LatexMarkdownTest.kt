package io.github.ninbyo02.lami.ui.text

import io.github.ninbyo02.lami.math.findLatexMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LatexMarkdownTest {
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
}
