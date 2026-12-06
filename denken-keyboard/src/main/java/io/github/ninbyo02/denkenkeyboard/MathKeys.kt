package io.github.ninbyo02.denkenkeyboard

data class Insertion(val prefix: String, val suffix: String = "")
enum class KeyAction { INSERT, BACKSPACE, LEFT, RIGHT, SHIFT }
enum class KeyTone { NUMBER, SYMBOL, VARIABLE, ACTION }
enum class KeyboardPage(val title: String) { MATH("数式"), ELECTRIC("電気"), FUNCTIONS("関数"), LETTERS("英字") }

data class MathKey(
    val label: String,
    val symbols: Insertion = Insertion(label),
    val ascii: Insertion = symbols,
    val asciiLabel: String = label,
    val description: String = label,
    val tone: KeyTone = KeyTone.SYMBOL,
    val action: KeyAction = KeyAction.INSERT,
    val rowSpan: Int = 1,
) {
    fun insertion(notation: Notation) = if (notation == Notation.ASCII) ascii else symbols
    fun label(notation: Notation) = if (notation == Notation.ASCII) asciiLabel else label
}

object MathKeys {
    private fun literal(label: String, ascii: String = label, tone: KeyTone = KeyTone.SYMBOL) =
        MathKey(label, ascii = Insertion(ascii), asciiLabel = ascii, tone = tone)

    private fun variable(label: String, ascii: String = label) = literal(label, ascii, KeyTone.VARIABLE)
    private fun number(label: String) = literal(label, tone = KeyTone.NUMBER)
    private fun template(
        label: String, prefix: String, suffix: String, asciiPrefix: String = prefix,
        asciiSuffix: String = suffix, asciiLabel: String = label, description: String = label,
    ) = MathKey(label, Insertion(prefix, suffix), Insertion(asciiPrefix, asciiSuffix), asciiLabel, description)

    val backspace = MathKey("⌫", description = "一文字削除、長押しで連続削除", tone = KeyTone.ACTION, action = KeyAction.BACKSPACE)
    val root = template("√", "√(", ")", "sqrt(", asciiLabel = "sqrt", description = "平方根、選択した式を囲む")
    val square = MathKey("x²", Insertion("²"), Insertion("^2"), "^2", "二乗")
    val power = template("xⁿ", "^(", ")", description = "べき乗、指数を括弧の中に入力")
    val parentheses = template("( )", "(", ")", description = "括弧、選択した式を囲む")
    val scientific = template("×10ⁿ", "×10^(", ")", "*10^(", asciiLabel = "*10^", description = "十のべき乗、指数を入力")
    val left = MathKey("←", description = "カーソルを左へ", tone = KeyTone.ACTION, action = KeyAction.LEFT)
    val right = MathKey("→", description = "カーソルを右へ", tone = KeyTone.ACTION, action = KeyAction.RIGHT)
    val comma = MathKey(",", description = "カンマを入力", tone = KeyTone.NUMBER)

    val mathShortcuts = listOf(power, variable("j"), variable("θ", "theta"), scientific, left, right)

    fun rows(page: KeyboardPage, uppercase: Boolean = false): List<List<MathKey>> = when (page) {
        KeyboardPage.MATH -> listOf(
            // Canon HS-1200TC number/operator positions. The memory/clear area
            // supplies expression keys; + occupies the last two rows.
            listOf(variable("x"), variable("y"), root, backspace, literal("÷", "/")),
            listOf(square, number("7"), number("8"), number("9"), literal("×", "*")),
            listOf(parentheses, number("4"), number("5"), number("6"), literal("−", "-")),
            listOf(literal(")"), number("1"), number("2"), number("3"), literal("+").copy(rowSpan = 2)),
            listOf(number("0"), number("00"), number("."), literal("=")),
        )
        KeyboardPage.ELECTRIC -> listOf(
            listOf(variable("V"), variable("I"), variable("R"), variable("X"), variable("Z"), backspace),
            listOf(variable("P"), variable("Q"), variable("S"), variable("L"), variable("C"), variable("f")),
            listOf(literal("Ω", "ohm"), literal("kΩ", "kohm"), literal("MΩ", "Mohm"), literal("A"), literal("mA"), literal("μA", "uA")),
            listOf(literal("mV"), literal("kV"), literal("W"), literal("kW"), literal("Hz"), literal("kWh")),
            listOf(literal("F"), literal("μF", "uF"), literal("H"), literal("mH"), literal("VA"), literal("var")),
        )
        KeyboardPage.FUNCTIONS -> listOf(
            listOf(function("sin"), function("cos"), function("tan"), function("log"), function("ln"), backspace),
            listOf(function("sin⁻¹", "asin"), function("cos⁻¹", "acos"), function("tan⁻¹", "atan"), variable("e"), variable("π", "pi"), literal("∞", "inf")),
            listOf(root, template("∛", "∛(", ")", "cbrt(", asciiLabel = "cbrt"), template("|x|", "|", "|", "abs(", ")", "abs"), template("1/x", "1/(", ")"), power, literal("°", "deg")),
            listOf(variable("α", "alpha"), variable("β", "beta"), variable("γ", "gamma"), variable("θ", "theta"), variable("φ", "phi"), variable("ω", "omega")),
            listOf(literal("≤", "<="), literal("≥", ">="), literal("≠", "!="), literal("≈", "~="), literal("±", "+/-"), literal("∠", "angle")),
        )
        KeyboardPage.LETTERS -> {
            val keys = ('a'..'z').map { variable(if (uppercase) it.uppercase() else it.toString()) } + listOf(
                MathKey(if (uppercase) "⇩" else "⇧", description = "大文字・小文字切り替え", tone = KeyTone.ACTION, action = KeyAction.SHIFT),
                literal("_"), backspace, literal("="),
            )
            keys.chunked(6)
        }
    }

    private fun function(label: String, ascii: String = label) =
        template(label, "$label(", ")", "$ascii(", asciiLabel = ascii)
}
