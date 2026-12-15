package io.github.ninbyo02.lami.tts

import io.github.ninbyo02.lami.math.ElectricalUnit
import io.github.ninbyo02.lami.math.latexRows
import io.github.ninbyo02.lami.math.scanLatexMath

private val japaneseProse = Regex("""[\p{sc=Han}\p{sc=Hiragana}\p{sc=Katakana}]""")
private val latinProse = Regex("""[A-Za-z]{2,}""")
private const val FORMULA_FALLBACK = "数式は画面をご確認ください"

/** Converts complete formulas before the speech cursor can split their operands. */
internal fun readLatexForJapaneseSpeech(text: String, final: Boolean = true): String {
    val scan = scanLatexMath(text, holdIncomplete = !final)
    val end = scan.pendingStart ?: text.length
    val followedByMath = scan.pendingStart != null
    if (scan.formulas.isEmpty()) return readPlainMath(text.substring(0, end), final, followedByMath)
    return buildString {
        var cursor = 0
        var hasJapanese = false
        var hasLatinProse = false
        for (formula in scan.formulas) {
            val prose = text.substring(cursor, formula.start)
            append(readPlainMath(prose, final = true, followedByMath = true))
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
        append(readPlainMath(text.substring(cursor, end), final, followedByMath))
    }
}

private const val BECAUSE = "なぜならば"
private const val THEREFORE = "したがって"
private const val SUPERSCRIPTS = "⁰¹²³⁴⁵⁶⁷⁸⁹⁺⁻"
private const val SUBSCRIPTS = "₀₁₂₃₄₅₆₇₈₉₊₋"
private const val MATH_COMMAS = ",，、"
private const val REASON_PUNCTUATION = "$MATH_COMMAS:："
private const val PLAIN_VARIABLE = "[A-Za-z\\p{sc=Greek}ℓ][$SUPERSCRIPTS$SUBSCRIPTS]*"
private const val VARIABLE_CONTINUATION = "[A-Za-z\\p{sc=Greek}ℓ0-9_^$SUPERSCRIPTS$SUBSCRIPTS]"
private const val BINARY_OPERATOR = "[∝+−×÷*/⋅·=<>-]"
private val plainProportion = Regex(
    """(?<!$VARIABLE_CONTINUATION|\.)$PLAIN_VARIABLE\h*∝\h*$PLAIN_VARIABLE(?!$VARIABLE_CONTINUATION|\h*$BINARY_OPERATOR)""",
)
private val previousOperand = Regex("""[A-Za-z\p{sc=Greek}ℓ0-9)\]]\h*$BINARY_OPERATOR\h*\z""")
private val pendingPlainMath = Regex(
    """(?:[∵∴](?:\h*[$REASON_PUNCTUATION])?|(?<!$VARIABLE_CONTINUATION|\.)$PLAIN_VARIABLE(?:\h*∝\h*(?:$PLAIN_VARIABLE)?)?)\h*\z""",
)
private val plainReason = Regex("""[∵∴]\h*(?:[$REASON_PUNCTUATION]\h*)?""")
private val inlineMathMarker = Regex("""[∝∵∴]|\\(?:propto|because|therefore)\b""")

/** A trailing variable can become the left side of a proportionality as tokens arrive. */
internal fun completePlainMathPrefix(text: String): String {
    val pending = pendingPlainMath.find(text) ?: return text
    return text.substring(0, pending.range.first)
}

private fun readPlainMath(text: String, final: Boolean, followedByMath: Boolean): String {
    val ready = if (final || followedByMath) text else completePlainMathPrefix(text)
    if (ready.none { it in "∝∵∴" }) return ready
    val standalone = ready.trim().singleOrNull()
    if (!followedByMath && ready.length == text.length && standalone != null && standalone in "∵∴") {
        return ready.replace(standalone.toString(), reasonReading(standalone))
    }
    return SpeechUnits.mapProse(ready) { prose ->
        val math = plainProportion.replace(prose) { match ->
            // A plain span only covers single variables. Leave a compound operand intact.
            if (previousOperand.containsMatchIn(prose.substring(0, match.range.first))) match.value
            else readMathRow(match.value) ?: match.value
        }
        plainReason.replace(math) { match ->
            val reading = reasonReading(match.value.first())
            val next = math.getOrNull(match.range.last + 1)
            if (next != null && next in "。！？.!?") reading
            else "$reading、"
        }
    }
}

private fun reasonReading(symbol: Char): String = if (symbol == '∵') BECAUSE else THEREFORE

internal fun readInlineMathForJapaneseSpeech(code: String): String? =
    if (inlineMathMarker.containsMatchIn(code)) readMathRow(code) else null

private fun speakMathRow(tex: String): String = readMathRow(tex) ?: FORMULA_FALLBACK

private fun readMathRow(tex: String): String? = try {
    val source = ElectricalUnit.normalizeTex(
        tex.replace(sizingCommands, "").replace(spaces, " ").replace(romanDifferential, "d"),
    )
    JapaneseMathReader(source, depth = 0).read()
} catch (_: UnreadableFormula) {
    null
}

private val sizingCommands = Regex(
    """\\(?:left|right|bigl|bigr|Bigl|Bigr|big|Big|bigg|Bigg|displaystyle|textstyle|scriptstyle|large|Large|LARGE|huge|Huge)\b""",
)
private val spaces = Regex("""\\(?:[,;:! ]|(?:quad|qquad)\b)""")
private val romanDifferential = Regex("""\\(?:mathrm|textrm)\{d\}""")
private val number = Regex("""(?:[0-9]{1,3}(?:(?:\{,\}|,)[0-9]{3})+|[0-9]+)(?:\.[0-9]+)?|\.[0-9]+""")
private val differential = Regex("""d\s*([A-Za-z])(?=\s*(?:[=≈≃<>+−-]|\\approx\b|\\simeq\b|$))""")
private val derivativeDenominator = Regex("""d\s*([A-Za-z])""")
private val derivativeNumerator = Regex("""d[A-Za-z]?""")
private val plainRange = Regex("""\s*([+-]?[0-9]+)\s*,\s*([+-]?[0-9]+)\s*""")
private val commands = mapOf(
    "times" to "かける", "cdot" to "かける", "div" to "わる",
    "pm" to "プラスマイナス", "mp" to "マイナスプラス",
    "approx" to "およそ", "simeq" to "ほぼ等しい", "ne" to "等しくない", "neq" to "等しくない",
    "le" to "以下", "leq" to "以下", "ge" to "以上", "geq" to "以上",
    "lt" to "より小さい", "gt" to "より大きい",
    "to" to "に近づく", "rightarrow" to "から",
)

private data class GreekLetter(val texName: String, val glyphs: String, val reading: String)

private val greekLetters = listOf(
    GreekLetter("alpha", "αΑ", "アルファ"),
    GreekLetter("beta", "βΒϐ", "ベータ"),
    GreekLetter("gamma", "γΓ", "ガンマ"),
    GreekLetter("delta", "δΔ", "デルタ"),
    GreekLetter("epsilon", "εΕϵ", "エプシロン"),
    GreekLetter("zeta", "ζΖ", "ゼータ"),
    GreekLetter("eta", "ηΗ", "イータ"),
    GreekLetter("theta", "θΘϑϴ", "シータ"),
    GreekLetter("iota", "ιΙ", "イオタ"),
    GreekLetter("kappa", "κΚϰ", "カッパ"),
    GreekLetter("lambda", "λΛ", "ラムダ"),
    GreekLetter("mu", "μΜµ", "ミュー"),
    GreekLetter("nu", "νΝ", "ニュー"),
    GreekLetter("xi", "ξΞ", "クサイ"),
    GreekLetter("omicron", "οΟ", "オミクロン"),
    GreekLetter("pi", "πΠϖ", "パイ"),
    GreekLetter("rho", "ρΡϱ", "ロー"),
    GreekLetter("sigma", "σΣς", "シグマ"),
    GreekLetter("tau", "τΤ", "タウ"),
    GreekLetter("upsilon", "υΥϒ", "ウプシロン"),
    GreekLetter("phi", "φΦϕ", "ファイ"),
    GreekLetter("chi", "χΧ", "カイ"),
    GreekLetter("psi", "ψΨ", "プサイ"),
    GreekLetter("omega", "ωΩ", "オメガ"),
)
private val namedValues = buildMap {
    for (letter in greekLetters) {
        put(letter.texName, letter.reading)
        put(letter.texName.replaceFirstChar(Char::uppercaseChar), letter.reading)
    }
    val variantNames = listOf(
        "epsilon", "theta", "kappa", "pi", "rho", "sigma", "phi",
        "Gamma", "Delta", "Theta", "Lambda", "Xi", "Pi", "Sigma", "Upsilon", "Phi", "Psi", "Omega",
    )
    for (name in variantNames) put("var$name", getValue(name))
    put("thetasym", getValue("theta"))
    put("ell", "エル")
    put("infty", "無限大")
}
private val unicodeValues = buildMap {
    for (letter in greekLetters) {
        for (glyph in letter.glyphs) put(glyph, letter.reading)
    }
    put('ℓ', "エル")
    put('∞', "無限大")
}
private val functions = mapOf(
    "sin" to "サイン", "cos" to "コサイン", "tan" to "タンジェント",
    "log" to "ログ", "ln" to "自然対数", "exp" to "指数関数",
)
private val operators = mapOf(
    '+' to "たす", '-' to "ひく", '−' to "ひく", '=' to "イコール",
    '×' to "かける", '⋅' to "かける", '·' to "かける", '*' to "かける",
    '/' to "わる", '÷' to "わる", '≈' to "およそ", '≃' to "ほぼ等しい",
    '<' to "より小さい", '>' to "より大きい", '≤' to "以下", '≥' to "以上",
    '≠' to "等しくない", '±' to "プラスマイナス", '∓' to "マイナスプラス",
)
private val textSubscript = Regex("[A-Za-z]{2,}")

private object UnreadableFormula : RuntimeException(null, null, false, false)

private class JapaneseMathReader(private val source: String, private val depth: Int) {
    private enum class Atom { NONE, PREFIX, LETTER, VALUE, ARGUMENT }

    private val output = StringBuilder()
    private var offset = 0
    private var previous = Atom.NONE
    private var hasUngroupedOperation = false
    private var clauseStart = 0
    private var proportionAt: Int? = null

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
                character == '_' -> subscript(argument())
                character in SUPERSCRIPTS -> attach("の" + unicodeScript(SUPERSCRIPTS) + "乗")
                character in SUBSCRIPTS -> attach("の下付き" + unicodeScript(SUBSCRIPTS))
                character == '\'' || character == '′' -> attach("ダッシュ")
                character == '√' -> squareRoot(allowBareNumber = true)
                character == '∫' -> integral()
                character == '∝' -> proportionality()
                character == '∵' || character == '∴' -> reason(reasonReading(character))
                character in MATH_COMMAS -> {
                    finishProportionality()
                    if (output.lastOrNull() != '、') emitOperator("、")
                    clauseStart = output.length
                }
                character == 'Δ' -> emit(unicodeValues.getValue(character), Atom.PREFIX)
                character == '-' || character == '−' -> {
                    emitOperator(if (previous == Atom.NONE) "マイナス" else "ひく")
                }
                character in operators -> emitOperator(operators.getValue(character))
                character in unicodeValues -> emit(
                    unicodeValues.getValue(character),
                    if (character == 'π' || character == '∞') Atom.VALUE else Atom.LETTER,
                )
                character in '0'..'9' || character == '.' -> {
                    val match = number.matchAt(source, offset - 1) ?: throw UnreadableFormula
                    offset = match.range.last + 1
                    val value = readNumber(match.value)
                    val unit = ElectricalUnit.matchAt(source, offset)
                    if (unit == null) {
                        emit(value, Atom.VALUE)
                    } else {
                        offset = unit.second
                        emit(value + unit.first.japanese, Atom.VALUE)
                    }
                }
                else -> {
                    val letter = JapaneseCodeSpeechText.latinLetterReading(character)
                        ?: throw UnreadableFormula
                    emit(letter, Atom.LETTER)
                }
            }
        }
        finishProportionality()
        return output.toString()
    }

    private fun command() {
        val name = commandName()
        when (name) {
            "frac", "dfrac", "tfrac" -> fraction()
            "sqrt" -> squareRoot()
            "int" -> integral()
            "propto" -> proportionality()
            "because" -> reason(BECAUSE)
            "therefore" -> reason(THEREFORE)
            "Delta", "varDelta" -> emit(namedValues.getValue(name), Atom.PREFIX)
            "boxed", "overline", "mathrm", "mathit", "mathbf" -> emit(nested(argument()), Atom.VALUE)
            "text", "textrm", "operatorname" -> emit(argument())
            in commands -> emitOperator(commands.getValue(name))
            in namedValues -> emit(
                namedValues.getValue(name),
                if (name == "pi" || name == "infty") Atom.VALUE else Atom.LETTER,
            )
            in functions -> emit(functions.getValue(name))
            else -> throw UnreadableFormula
        }
    }

    private fun proportionality() {
        if (proportionAt != null) throw UnreadableFormula
        if (output.length == clauseStart) {
            skipSpace()
            if (offset < source.length) throw UnreadableFormula
            emit("比例記号")
            return
        }
        proportionAt = output.length
        previous = Atom.NONE
        hasUngroupedOperation = true
    }

    private fun finishProportionality() {
        val sign = proportionAt ?: return
        if (output.length == sign) throw UnreadableFormula
        output.insert(sign, 'は').append("に比例する")
        proportionAt = null
    }

    private fun reason(reading: String) {
        finishProportionality()
        if (output.isNotEmpty() && output.last() !in "。、") output.append('。')
        output.append(reading)
        skipSpace()
        if (offset < source.length) output.append('、')
        previous = Atom.NONE
        clauseStart = output.length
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
        } else if (containsElectricalQuantity(top) || containsElectricalQuantity(bottom)) {
            emit(groupedReading(top) + " わる " + groupedReading(bottom), Atom.VALUE)
        } else {
            emit(groupedReading(bottom) + "分の" + groupedReading(top), Atom.VALUE)
        }
    }

    private fun containsElectricalQuantity(text: String): Boolean =
        number.findAll(text).any { ElectricalUnit.matchAt(text, it.range.last + 1) != null }

    private fun readNumber(literal: String): String =
        literal.replace("{,}", "").replace(",", "").let { if (it.startsWith('.')) "0$it" else it }

    private fun unicodeScript(alphabet: String): String {
        offset--
        val script = buildString {
            while (offset < source.length && source[offset] in alphabet) {
                append("0123456789+-"[alphabet.indexOf(source[offset++])])
            }
        }
        return nested(script)
    }

    private fun subscript(text: String) {
        val label = text.trim()
        val reading = if (textSubscript.matches(label)) {
            label.mapNotNull(JapaneseCodeSpeechText::latinLetterReading).joinToString(" ")
        } else {
            groupedReading(text)
        }
        attach("の下付き$reading")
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
            readNumber(bareNumber.value)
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
        val reader = JapaneseMathReader(text, depth + 1)
        val value = reader.read()
        return if (reader.hasUngroupedOperation || text.any { it in "+-=×÷/" }) {
            "かっこ $value かっことじ"
        } else {
            value
        }
    }

    private fun parentheses(text: String): String = "かっこ " + nested(text) + " かっことじ"
    private fun nested(text: String): String = JapaneseMathReader(text, depth + 1).read()

    private fun emitOperator(reading: String) {
        hasUngroupedOperation = true
        emit(reading)
    }

    private fun emit(value: String, kind: Atom = Atom.NONE) {
        if (output.isNotEmpty() && proportionAt != output.length && output.last() != '、') output.append(' ')
        if (kind != Atom.NONE && previous != Atom.NONE && previous != Atom.PREFIX &&
            !(kind == Atom.ARGUMENT && previous == Atom.LETTER)
        ) {
            hasUngroupedOperation = true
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
