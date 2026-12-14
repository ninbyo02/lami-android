package io.github.ninbyo02.lami.drive

import io.github.ninbyo02.lami.math.ElectricalUnit

internal val driveLiteOperators = mapOf(
    "+" to DriveLiteOperator.ADD,
    "足す" to DriveLiteOperator.ADD,
    "-" to DriveLiteOperator.SUBTRACT,
    "引く" to DriveLiteOperator.SUBTRACT,
    "×" to DriveLiteOperator.MULTIPLY,
    "*" to DriveLiteOperator.MULTIPLY,
    "·" to DriveLiteOperator.MULTIPLY,
    "x" to DriveLiteOperator.MULTIPLY,
    "X" to DriveLiteOperator.MULTIPLY,
    "かける" to DriveLiteOperator.MULTIPLY,
    "掛ける" to DriveLiteOperator.MULTIPLY,
    "÷" to DriveLiteOperator.DIVIDE,
    "/" to DriveLiteOperator.DIVIDE,
    "割る" to DriveLiteOperator.DIVIDE,
)

internal sealed interface DriveLiteFormula {
    data class Number(val value: Rational, val decimalPlaces: Int) : DriveLiteFormula
    data class Quantity(val number: Number, val unit: ElectricalUnit) : DriveLiteFormula
    data class Negate(val operand: DriveLiteFormula) : DriveLiteFormula
    data class SquareRoot(val operand: DriveLiteFormula) : DriveLiteFormula
    data class Power(val base: DriveLiteFormula, val exponent: DriveLiteFormula) : DriveLiteFormula
    data class Arithmetic(
        val left: DriveLiteFormula,
        val operator: DriveLiteOperator,
        val right: DriveLiteFormula,
    ) : DriveLiteFormula

    val literalPlaces: Int?
        get() = when (this) {
            is Number -> decimalPlaces
            is Quantity -> number.decimalPlaces
            is Negate -> operand.literalPlaces
            else -> null
        }

    val literalUnit: ElectricalUnit?
        get() = when (this) {
            is Quantity -> unit
            is Negate -> operand.literalUnit
            else -> null
        }

    companion object {
        const val MAX_LENGTH = 512

        fun parse(text: String): DriveLiteFormula? {
            if (text.length > MAX_LENGTH) return null
            return try {
                DriveLiteFormulaParser(text).parse()
            } catch (_: InvalidFormula) {
                null
            }
        }
    }
}

private object InvalidFormula : RuntimeException(null, null, false, false)

private class DriveLiteFormulaParser(private val text: String) {
    private var position = 0
    private var depth = 0

    fun parse(): DriveLiteFormula {
        val formula = sum()
        skipSpaces()
        if (position != text.length) throw InvalidFormula
        return formula
    }

    private fun sum(): DriveLiteFormula {
        var left = product()
        while (true) {
            val operator = takeOperator(additiveOperators) ?: return left
            left = DriveLiteFormula.Arithmetic(left, operator, product())
        }
    }

    private fun product(): DriveLiteFormula {
        var left = factors()
        while (true) {
            val operator = takeOperator(multiplicativeOperators) ?: return left
            left = DriveLiteFormula.Arithmetic(left, operator, factors())
        }
    }

    private fun factors(): DriveLiteFormula {
        var left = signed()
        while (startsWithRoot() || text.getOrNull(position) == '(') {
            // Juxtaposition such as 2√3 is one factor in a division.
            left = DriveLiteFormula.Arithmetic(left, DriveLiteOperator.MULTIPLY, signed())
        }
        return left
    }

    private fun signed(): DriveLiteFormula {
        if (++depth > MAX_DEPTH) throw InvalidFormula
        val result = when {
            take("+") -> signed()
            take("-") -> DriveLiteFormula.Negate(signed())
            else -> power()
        }
        depth--
        return result
    }

    private fun power(): DriveLiteFormula {
        val base = atom()
        // An exponent on a bare unit can apply to the unit alone.
        if (base is DriveLiteFormula.Quantity) return base
        if (take("^") || take("**")) return DriveLiteFormula.Power(base, signed())
        if (take("の")) {
            val exponent = signed()
            expect("乗")
            return DriveLiteFormula.Power(base, exponent)
        }
        val exponent = buildString {
            while (position < text.length) {
                val index = superscript.indexOf(text[position])
                if (index < 0) break
                append("0123456789+-"[index])
                position++
            }
        }
        return if (exponent.isEmpty()) base else DriveLiteFormula.Power(base, number(exponent))
    }

    private fun atom(): DriveLiteFormula {
        if (++depth > MAX_DEPTH) throw InvalidFormula
        val root = rootTokens.firstOrNull { take(it, ignoreCase = true) }
        val parsed = when {
            root != null -> DriveLiteFormula.SquareRoot(atom())
            take("\\frac") -> DriveLiteFormula.Arithmetic(group(), DriveLiteOperator.DIVIDE, group())
            text.getOrNull(position) in listOf('(', '{') -> group()
            else -> {
                val match = decimal.matchAt(text, position) ?: throw InvalidFormula
                position = match.range.last + 1
                val value = number(match.value.replace(",", ""))
                val unit = ElectricalUnit.matchAt(text, position)
                if (unit == null) {
                    value
                } else {
                    position = unit.second
                    DriveLiteFormula.Quantity(value, unit.first)
                }
            }
        }
        depth--
        return parsed
    }

    private fun group(): DriveLiteFormula {
        val closing = when {
            take("(") -> ")"
            take("{") -> "}"
            else -> throw InvalidFormula
        }
        val expression = sum()
        expect(closing)
        return expression
    }

    private fun number(literal: String): DriveLiteFormula.Number {
        val value = Rational.parse(literal) ?: throw InvalidFormula
        return DriveLiteFormula.Number(value, literal.substringAfter('.', "").length)
    }

    private fun startsWithRoot(): Boolean {
        skipSpaces()
        return rootTokens.any { text.startsWith(it, position, ignoreCase = true) }
    }

    private fun takeOperator(operators: Map<String, DriveLiteOperator>): DriveLiteOperator? =
        operators.entries.firstOrNull { (token, _) -> take(token) }?.value

    private fun expect(token: String) {
        if (!take(token)) throw InvalidFormula
    }

    private fun take(token: String, ignoreCase: Boolean = false): Boolean {
        skipSpaces()
        if (!text.startsWith(token, position, ignoreCase)) return false
        position += token.length
        return true
    }

    private fun skipSpaces() {
        while (text.getOrNull(position)?.isWhitespace() == true) position++
    }

    private companion object {
        const val MAX_DEPTH = 48
        const val superscript = "⁰¹²³⁴⁵⁶⁷⁸⁹⁺⁻"
        val decimal = Regex("""(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(?:\.[0-9]+)?|\.[0-9]+""")
        val rootTokens = listOf("√", "\\sqrt", "sqrt", "ルート")
        val additiveOperators = driveLiteOperators.filterValues { it == DriveLiteOperator.ADD || it == DriveLiteOperator.SUBTRACT }
        val multiplicativeOperators = driveLiteOperators - additiveOperators.keys
    }
}
