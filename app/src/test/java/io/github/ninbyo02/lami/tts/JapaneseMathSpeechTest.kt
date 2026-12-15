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
    fun readsElectricalQuantitiesAndKeepsFormulaVariablesDistinct() {
        assertEquals(
            "アイ イコール 12ボルト わる 6オーム イコール 2アンペア。",
            readLatexForJapaneseSpeech("""\[I=\frac{12V}{6\Omega}=2A\]"""),
        )
        assertEquals(
            "アール イコール 3ボルト わる 0.5アンペア イコール 6オーム",
            readLatexForJapaneseSpeech("""\(R=\frac{3\,\mathrm{V}}{.5\,\text{A}}=6\,\mathrm{\Omega}\)"""),
        )
        assertEquals("ブイ イコール アイ かける アール", readLatexForJapaneseSpeech("""\(V=IR\)"""))
        assertEquals("12ボルト わる 6キロオーム イコール 2ミリアンペア",
            readLatexForJapaneseSpeech("""\(\frac{12\mathrm{V}}{6\,k\Omega}=2\mathrm{mA}\)"""))
    }

    @Test
    fun readsUnicodeScriptsAndGreekVariablesInEquations() {
        assertEquals(
            "デルタ ブイの下付き1 イコール エックスの2乗 プラスマイナス シータ",
            readLatexForJapaneseSpeech("""\(\Delta V₁=x²±θ\)"""),
        )
        assertEquals("ブイの下付きオー ユー ティー", readLatexForJapaneseSpeech("""\(V_{out}\)"""))
    }

    @Test
    fun readsRhoAndScriptEllInTexAndUnicode() {
        val expected = "アール イコール ロー かける エー分のエル"
        for (tex in listOf(
            """R=\rho\frac{\ell}{A}""",
            """R=ρ\frac{ℓ}{A}""",
            """R=\varrho\frac{\ell}{A}""",
            """R=ϱ\frac{ℓ}{A}""",
        )) {
            assertEquals(tex, expected, readLatexForJapaneseSpeech("\\($tex\\)"))
        }
    }

    @Test
    fun readsGreekVariantsAndProportionalityInTexAndUnicode() {
        val expected = "ガンマはエプシロンの下付き0 たす ファイ たす ニューに比例する"
        assertEquals(expected, readLatexForJapaneseSpeech("""\(\Gamma\propto\varepsilon_0+\varphi+\nu\)"""))
        assertEquals(expected, readLatexForJapaneseSpeech("""\(Γ∝ε₀+φ+ν\)"""))
    }

    @Test
    fun readsPlainProportionalityAndReasoningInJapaneseWordOrder() {
        val text = "∵ 抵抗率が一定です。\n∴ R ∝ ℓ"
        val expected = "なぜならば、抵抗率が一定です。\nしたがって、アールはエルに比例する"
        assertEquals(expected, readLatexForJapaneseSpeech(text))
        assertEquals(expected, SpeechTextBuilder.build(text))
        assertEquals("アールはエルに比例する", SpeechTextBuilder.build("`R ∝ ℓ`"))
        assertEquals("アールはエルに比例する", SpeechTextBuilder.build("R ∝ ℓ"))
        assertEquals("アールはエルに比例する.", SpeechTextBuilder.build("R ∝ ℓ."))
        assertEquals("エフはアールの2乗に比例する", SpeechTextBuilder.build("F∝r²"))
    }

    @Test
    fun readsReasoningMarkersAndKeepsProportionalityWithinItsClause() {
        val expected = "なぜならば、アール イコール エル。したがって、アールはエルに比例する"
        assertEquals(expected, readLatexForJapaneseSpeech("""\(\because R=\ell\;\therefore R\propto\ell\)"""))
        assertEquals(expected, readLatexForJapaneseSpeech("""\(∵ R=ℓ ∴ R∝ℓ\)"""))
        assertEquals(expected, readLatexForJapaneseSpeech("""\(∵、R=ℓ ∴、R∝ℓ\)"""))
        assertEquals("なぜならば", readLatexForJapaneseSpeech("""\(\because\)"""))
        assertEquals("したがって", readLatexForJapaneseSpeech("∴"))
        assertEquals("なぜならば、一定です。", readLatexForJapaneseSpeech("∵： 一定です。"))
        assertEquals(
            "アールはエルに比例する。したがって、エルはアールに比例する",
            readLatexForJapaneseSpeech("""\(R\propto\ell\therefore\ell\propto R\)"""),
        )
    }

    @Test
    fun preservesTheScopeOfCompoundOperands() {
        for (expression in listOf("A + R ∝ ℓ", "R ∝ ℓ / A")) {
            assertEquals(expression, readLatexForJapaneseSpeech(expression))
        }
        assertEquals("アールはエル わる エーに比例する", readLatexForJapaneseSpeech("""\(R\propto\ell/A\)"""))
    }

    @Test
    fun readsGreekFunctionArgumentsLikeLatinFunctionArguments() {
        val expected = "ロー かっこ ティー かっことじ イコール ローの下付き0"
        assertEquals(expected, readLatexForJapaneseSpeech("""\(\rho(t)=\rho_0\)"""))
        assertEquals(expected, readLatexForJapaneseSpeech("""\(ρ(t)=ρ₀\)"""))
    }

    @Test
    fun keepsCompoundDenominatorsTogetherAndHandlesUnknownCommands() {
        assertEquals(
            "かっこ ロー かける エル かっことじ分の1",
            readLatexForJapaneseSpeech("""\(\frac{1}{\rho\ell}\)"""),
        )
        assertEquals("数式は画面をご確認ください", readLatexForJapaneseSpeech("""\(\unsupported{\rho}\)"""))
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
