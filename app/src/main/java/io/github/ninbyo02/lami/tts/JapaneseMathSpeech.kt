package io.github.ninbyo02.lami.tts

import io.github.ninbyo02.lami.math.latexRows
import io.github.ninbyo02.lami.math.scanLatexMath

private val japaneseProse = Regex("""[\p{sc=Han}\p{sc=Hiragana}\p{sc=Katakana}]""")
private val latinProse = Regex("""[A-Za-z]{2,}""")
private const val FORMULA_FALLBACK = "数式は画面をご確認ください"

/** Converts complete formulas before the speech cursor can split their TeX syntax. */
internal fun readLatexForJapaneseSpeech(text: String, final: Boolean = true): String {
    val scan = scanLatexMath(text, holdIncomplete = !final)
    val end = scan.pendingStart ?: text.length
    if (scan.formulas.isEmpty()) return text.substring(0, end)
    return buildString {
        var cursor = 0
        var hasJapanese = false
        var hasLatinProse = false
        for (formula in scan.formulas) {
            val prose = text.substring(cursor, formula.start)
            append(prose)
            hasJapanese = hasJapanese || japaneseProse.containsMatchIn(prose)
            hasLatinProse = hasLatinProse || latinProse.containsMatchIn(prose)
            if (hasJapanese || !hasLatinProse) {
                val spoken = latexRows(formula.tex).joinToString("。\n", transform = ::speakMathRow)
                    .ifBlank { FORMULA_FALLBACK }
                append(spoken)
                if (formula.display) append('。')
            } else {
                append(text, formula.start, formula.end)
            }
            cursor = formula.end
        }
        append(text, cursor, end)
    }
}

private fun speakMathRow(tex: String): String = try {
    val source = tex.replace(sizingCommands, "").replace(spaces, " ").replace(romanDifferential, "d")
    JapaneseMathReader(source, depth = 0).read()
} catch (_: UnreadableFormula) {
    FORMULA_FALLBACK
}

private val sizingCommands = Regex(
    """\\(?:left|right|bigl|bigr|Bigl|Bigr|big|Big|bigg|Bigg|displaystyle|textstyle|scriptstyle|large|Large|LARGE|huge|Huge)\b""",
)
private val spaces = Regex("""\\(?:[,;:! ]|(?:quad|qquad)\b)""")
private val romanDifferential = Regex("""\\(?:mathrm|textrm)\{d\}""")
private val number = Regex("""[0-9]+(?:\.[0-9]+)?|\.[0-9]+""")
private val differential = Regex("""d\s*([A-Za-z])(?=\s*(?:[=≈≃<>+−-]|\\approx\b|\\simeq\b|$))""")
private val derivativeDenominator = Regex("""d\s*([A-Za-z])""")
private val derivativeNumerator = Regex("""d[A-Za-z]?""")
private val plainRange = Regex("""\s*([+-]?[0-9]+)\s*,\s*([+-]?[0-9]+)\s*""")
private val commands = mapOf(
    "times" to "かける", "cdot" to "かける", "div" to "わる",
    "pm" to "プラスマイナス", "mp" to "マイナスプラス",
    "approx" to "およそ", "simeq" to "ほぼ等しい", "ne" to "等しくない", "neq" to "等しくない",
    "le" to "以下", "leq" to "以下", "ge" to "以上", "geq" to "以上",
    "to" to "に近づく", "rightarrow" to "から",
)
private val namedValues = mapOf(
    "pi" to "パイ", "theta" to "シータ", "alpha" to "アルファ",
    "beta" to "ベータ", "gamma" to "ガンマ", "infty" to "無限大",
)
private val functions = mapOf(
    "sin" to "サイン", "cos" to "コサイン", "tan" to "タンジェント",
    "log" to "ログ", "ln" to "自然対数", "exp" to "指数関数",
)
private val operators = mapOf(
    '+' to "たす", '-' to "ひく", '−' to "ひく", '=' to "イコール",
    '×' to "かける", '⋅' to "かける", '·' to "かける", '*' to "かける",
    '/' to "わる", '÷' to "わる", '≈' to "およそ", '≃' to "ほぼ等しい",
    '<' to "より小さい", '>' to "より大きい", '≤' to "以下", '≥' to "以上", ',' to "、",
)

private object UnreadableFormula : RuntimeException(null, null, false, false)

private class JapaneseMathReader(private val source: String, private val depth: Int) {
    private enum class Atom { NONE, LETTER, VALUE, ARGUMENT }

    private val output = StringBuilder()
    private var offset = 0
    private var previous = Atom.NONE

    fun read(): String {
        if (depth > 24) throw UnreadableFormula
        while (offset < source.length) {
            val character = source[offset]
            offset++
            when {
                character.isWhitespace() -> Unit
                character == '\\' -> command()
                character == '(' -> emit(parentheses(group('(', ')')), Atom.ARGUMENT)
                character == '[' -> bracket()
                character == '{' -> emit(nested(group('{', '}')), Atom.VALUE)
                character == '^' -> attach("の" + groupedReading(argument()) + "乗")
                character == '_' -> attach("の下付き" + groupedReading(argument()))
                character == '\'' || character == '′' -> attach("ダッシュ")
                character == '√' -> squareRoot(allowBareNumber = true)
                character == '∫' -> integral()
                character == '-' || character == '−' -> {
                    emit(if (previous == Atom.NONE) "マイナス" else "ひく")
                }
                character in operators -> emit(operators.getValue(character))
                character in '0'..'9' || character == '.' -> {
                    val match = number.matchAt(source, offset - 1) ?: throw UnreadableFormula
                    offset = match.range.last + 1
                    emit(match.value, Atom.VALUE)
                }
                else -> {
                    val letter = JapaneseCodeSpeechText.latinLetterReading(character)
                        ?: throw UnreadableFormula
                    emit(letter, Atom.LETTER)
                }
            }
        }
        return output.toString()
    }

    private fun command() {
        val name = commandName()
        when (name) {
            "frac", "dfrac", "tfrac" -> fraction()
            "sqrt" -> squareRoot()
            "int" -> integral()
            "boxed", "overline", "mathrm", "mathit", "mathbf" -> emit(nested(argument()), Atom.VALUE)
            "text", "textrm", "operatorname" -> emit(argument())
            in commands -> emit(commands.getValue(name))
            in namedValues -> emit(namedValues.getValue(name), Atom.VALUE)
            in functions -> emit(functions.getValue(name))
            else -> throw UnreadableFormula
        }
    }

    private fun fraction() {
        val top = argument()
        val bottom = argument()
        val dx = derivativeDenominator.matchEntire(bottom.trim())
        if (dx != null && derivativeNumerator.matches(top.trim())) {
            val variable = nested(dx.groupValues[1])
            val function = top.trim().drop(1)
            skipSpace()
            val operand = when {
                function.isNotEmpty() -> nested(function)
                source.getOrNull(offset) == '(' -> {
                    offset++
                    nested(group('(', ')'))
                }
                else -> ""
            }
            emit((if (operand.isEmpty()) "" else "$operand を") + "$variable で微分", Atom.VALUE)
        } else {
            emit(groupedReading(bottom) + "分の" + groupedReading(top), Atom.VALUE)
        }
    }

    private fun integral() {
        val (lower, upper) = bounds()
        val dx = differential.find(source, offset)
        val integrand = dx?.let { source.substring(offset, it.range.first).trim() }.orEmpty()
        if (dx == null || integrand.isEmpty()) {
            emit(boundsReading(lower, upper) + "積分")
            return
        }
        val variable = nested(dx.groupValues[1])
        offset = dx.range.last + 1
        emit(boundsReading(lower, upper) + nested(integrand) + " を$variable について積分", Atom.VALUE)
    }

    private fun bracket() {
        val content = group('[', ']')
        plainRange.matchEntire(content)?.let {
            emit("${it.groupValues[1]}から${it.groupValues[2]}まで", Atom.VALUE)
            return
        }
        val (lower, upper) = bounds()
        if (lower != null || upper != null) {
            emit(nested(content) + " を、" + boundsReading(lower, upper) + "評価", Atom.VALUE)
        } else {
            emit("角かっこ " + nested(content) + " かっことじ", Atom.ARGUMENT)
        }
    }

    private fun squareRoot(allowBareNumber: Boolean = false) {
        skipSpace()
        val degree = if (source.getOrNull(offset) == '[') {
            offset++
            nested(group('[', ']'))
        } else {
            null
        }
        skipSpace()
        val bareNumber = if (allowBareNumber) number.matchAt(source, offset) else null
        val value = if (bareNumber != null) {
            offset = bareNumber.range.last + 1
            bareNumber.value
        } else if (allowBareNumber && source.getOrNull(offset) == '(') {
            offset++
            parentheses(group('(', ')'))
        } else {
            groupedReading(argument())
        }
        emit(if (degree == null) "ルート$value" else "${degree}乗根$value", Atom.VALUE)
    }

    private fun bounds(): Pair<String?, String?> {
        var lower: String? = null
        var upper: String? = null
        repeat(2) {
            skipSpace()
            when (source.getOrNull(offset)) {
                '_' -> {
                    offset++
                    lower = nested(argument())
                }
                '^' -> {
                    offset++
                    upper = nested(argument())
                }
                else -> return lower to upper
            }
        }
        return lower to upper
    }

    private fun boundsReading(lower: String?, upper: String?): String = when {
        lower != null && upper != null -> "${lower}から${upper}まで、"
        lower != null -> "下端は$lower、"
        upper != null -> "上端は$upper、"
        else -> ""
    }

    private fun argument(): String {
        skipSpace()
        val first = source.getOrNull(offset) ?: throw UnreadableFormula
        offset++
        return when (first) {
            '{' -> group('{', '}')
            '\\' -> "\\" + commandName()
            else -> first.toString()
        }
    }

    private fun group(open: Char, close: Char): String {
        val start = offset
        var nesting = 1
        while (offset < source.length) {
            val char = source[offset++]
            if (char == open) nesting++
            if (char == close && --nesting == 0) return source.substring(start, offset - 1)
        }
        throw UnreadableFormula
    }

    private fun commandName(): String {
        val start = offset
        while (source.getOrNull(offset)?.let { it in 'a'..'z' || it in 'A'..'Z' } == true) offset++
        if (start == offset) throw UnreadableFormula
        return source.substring(start, offset)
    }

    private fun skipSpace() {
        while (source.getOrNull(offset)?.isWhitespace() == true) offset++
    }

    private fun groupedReading(text: String): String {
        val value = nested(text)
        return if (text.trim().any { it in "+-=×÷/" }) "かっこ $value かっことじ" else value
    }

    private fun parentheses(text: String): String = "かっこ " + nested(text) + " かっことじ"
    private fun nested(text: String): String = JapaneseMathReader(text, depth + 1).read()

    private fun emit(value: String, kind: Atom = Atom.NONE) {
        if (output.isNotEmpty()) output.append(' ')
        if (kind != Atom.NONE && previous != Atom.NONE && !(kind == Atom.ARGUMENT && previous == Atom.LETTER)) {
            output.append("かける ")
        }
        output.append(value)
        previous = kind
    }

    private fun attach(value: String) {
        if (previous == Atom.NONE) throw UnreadableFormula
        output.append(value)
    }
}
