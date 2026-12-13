package io.github.ninbyo02.lami.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JapaneseMathSpeechTest {
    @Test
    fun readsDerivativesAndDefiniteIntegralsInJapanese() {
        assertEquals(
            "エフダッシュ かっこ エックス かっことじ イコール 3 かける エックスの2乗 ひく 2",
            readLatexForJapaneseSpeech("""\(f'(x)=3x^2-2\)"""),
        )
        val spoken = readLatexForJapaneseSpeech("""\(\frac{d}{dx}(x^3)=3x^2,\quad \int_{0}^{2} x^2\,dx=\frac{8}{3}\)""")
        assertTrue(spoken, spoken.contains("エックスの3乗 をエックス で微分"))
        assertTrue(spoken, spoken.contains("0から2まで、エックスの2乗 をエックス について積分"))
        assertTrue(spoken, spoken.endsWith("イコール 3分の8"))
    }

    @Test
    fun preservesFractionOrderAndReadsBoundsAndRoots() {
        val spoken = readLatexForJapaneseSpeech("""\[F(x)=\frac{1}{4}x^4,\quad [F(x)]_0^2,\quad \sqrt{81}=9\]""")
        assertTrue(spoken, spoken.contains("4分の1 かける エックスの4乗"))
        assertTrue(spoken, spoken.contains("0から2まで、評価"))
        assertTrue(spoken, spoken.contains("ルート81 イコール 9"))
    }

    @Test
    fun keepsEnglishProseAndCurrencyAndWaitsForOpenDisplayMath() {
        val english = "The answer is \\(x^2\\)."
        assertEquals(english, readLatexForJapaneseSpeech(english))
        val price = "価格は \$12 です。"
        assertEquals(price, readLatexForJapaneseSpeech(price))
        assertEquals("計算します。\n", readLatexForJapaneseSpeech("計算します。\n$$\n\\frac{1}", final = false))
        assertFalse(readLatexForJapaneseSpeech("""\(\sqrt{81}=9\)""").contains("\\sqrt"))
    }
}
