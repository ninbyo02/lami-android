package io.github.ninbyo02.lami.drive

import io.github.ninbyo02.lami.math.ElectricalUnit
import io.github.ninbyo02.lami.math.LatexMath
import io.github.ninbyo02.lami.math.findLatexMath
import io.github.ninbyo02.lami.math.findLatexMathForVerification
import io.github.ninbyo02.lami.math.isClosedInStream
import io.github.ninbyo02.lami.math.latexRows
import java.math.RoundingMode

internal data class DriveLiteChatCheck(
    val request: DriveLiteRequest,
    val result: DriveLiteResult,
    val tex: String? = null,
)

internal sealed interface DriveLiteFinalAnswerCheck {
    data class Checked(val check: DriveLiteChatCheck) : DriveLiteFinalAnswerCheck
    enum class Unverified : DriveLiteFinalAnswerCheck { QUESTION, ANSWER, UNIT }
}

internal data class DriveLiteChatReview(
    val finalAnswer: DriveLiteFinalAnswerCheck? = null,
    val steps: List<DriveLiteChatCheck> = emptyList(),
    val hasUnparsedSteps: Boolean = false,
    val replyTooLong: Boolean = false,
)

internal object DriveLiteChatVerifier {
    private data class Claim(val request: DriveLiteRequest?, val tex: String? = null)
    private data class ReplyRow(
        val text: String,
        val mathBlock: Boolean = false,
        val declaredAnswer: Boolean = false,
    )
    private data class TableColumns(val expression: Int, val answer: Int)
    private data class Quantity(val value: String, val unit: DriveLiteUnit)
    private enum class ConversionFormat { ANY, SINGLE_UNIT, DECIMAL }

    private fun interface Question {
        fun verify(answer: String, relation: String?): DriveLiteFinalAnswerCheck?
        fun directAnswer(statement: String): DriveLiteFinalAnswerCheck? = null
    }

    const val MAX_REPLY_LENGTH = 32_768
    private const val MAX_STREAMING_CHECKS = 8
    private const val INTEGER = """(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)"""
    private const val NUMBER = """(?:[+-]?$INTEGER/[+-]?[0-9]+|[+-]?(?:$INTEGER(?:\.[0-9]+)?|\.[0-9]+))"""
    private const val ANSWER_CONNECTOR = """=|(?:の(?:答え|結果))?は|(?:を計算すると|の計算をすると)\s*[、,]?|(?i:\b(?:is|equals)\b)"""
    private const val CONVERSION_CONNECTOR = """は\s*(?:何\s*)?|を\s*|(?i:in|to)\s+|=\s*\?\s*|→\s*|->\s*"""

    private val units = DriveLiteUnit.entries.associateBy { it.symbol } + mapOf(
        "ミリメートル" to DriveLiteUnit.MILLIMETER,
        "センチメートル" to DriveLiteUnit.CENTIMETER,
        "メートル" to DriveLiteUnit.METER,
        "キロメートル" to DriveLiteUnit.KILOMETER,
        "ミリグラム" to DriveLiteUnit.MILLIGRAM,
        "グラム" to DriveLiteUnit.GRAM,
        "キログラム" to DriveLiteUnit.KILOGRAM,
        "ミリ秒" to DriveLiteUnit.MILLISECOND,
        "秒" to DriveLiteUnit.SECOND,
        "分" to DriveLiteUnit.MINUTE,
        "時間" to DriveLiteUnit.HOUR,
    )
    private val electricalUnits = ElectricalUnit.entries
        .flatMap { listOf(it.symbol to it, it.japanese to it) }.toMap()
    private val comparisons = DriveLiteComparison.entries.associateBy { it.symbol } + mapOf(
        "<=" to DriveLiteComparison.LESS_OR_EQUAL,
        ">=" to DriveLiteComparison.GREATER_OR_EQUAL,
    )
    private val japaneseComparisons = mapOf(
        "未満" to DriveLiteComparison.LESS_THAN,
        "より小さい" to DriveLiteComparison.LESS_THAN,
        "以下" to DriveLiteComparison.LESS_OR_EQUAL,
        "と等しい" to DriveLiteComparison.EQUAL,
        "以上" to DriveLiteComparison.GREATER_OR_EQUAL,
        "より大きい" to DriveLiteComparison.GREATER_THAN,
    )
    private val booleans = mapOf(
        "true" to true, "yes" to true, "はい" to true, "成立" to true,
        "成立する" to true, "成立します" to true, "成り立つ" to true, "成り立ちます" to true,
        "false" to false, "no" to false, "いいえ" to false, "不成立" to false,
        "成立しない" to false, "成立しません" to false, "成り立たない" to false, "成り立ちません" to false,
    )

    private val unit = alternatives(units.keys)
    private val electricalUnit = alternatives(electricalUnits.keys)
    private val operator = alternatives(driveLiteOperators.keys)
    private val comparator = alternatives(comparisons.keys)
    private val japaneseComparator = alternatives(japaneseComparisons.keys)
    private val boolean = alternatives(booleans.keys)
    private val arithmetic = """($NUMBER)\s*($operator)\s*($NUMBER)"""
    private val comparison = """($NUMBER)\s*($comparator)\s*($NUMBER)"""
    private val japaneseComparison = """($NUMBER)\s*は\s*($NUMBER)\s*($japaneseComparator)"""
    private val arithmeticClaim = Regex("""$arithmetic\s*(?:$ANSWER_CONNECTOR)\s*($NUMBER)""")
    private val expressionClaim = Regex("""(.+?)\s*([≈≒≃]|$ANSWER_CONNECTOR)\s*(.+)""")
    private val conversionStatement = Regex("""($NUMBER)\s*($unit)\s*(?:=|→|->|は)\s*[、,]?\s*(.+)""")
    private val comparisonClaim = Regex(
        """$comparison(?:\s*(?:=|:|は)\s*((?i:$boolean)))?""",
    )
    private val japaneseComparisonClaim = Regex("""$japaneseComparison\s*(ではない|ではありません)?""")
    private val arithmeticQuestion = Regex(arithmetic)
    private val conversionQuestion = Regex("""($NUMBER)\s*($unit)\s*(?:$CONVERSION_CONNECTOR)($unit)""")
    private val electricalConversionQuestion =
        Regex("""($NUMBER)\s*($electricalUnit)\s*(?:$CONVERSION_CONNECTOR)($electricalUnit)""")
    private val comparisonQuestion = Regex(comparison)
    private val japaneseComparisonQuestion = Regex(japaneseComparison)
    private val numberAnswer = Regex(NUMBER)
    private val quantityAnswer = Regex("""($NUMBER)\s*($unit)""")
    private val timeUnit = alternatives(units.filterValues { it.dimension == DriveLiteUnit.Dimension.TIME }.keys)
    private val mixedDuration = Regex("""($NUMBER)\s*($timeUnit)\s*(?:と\s*|(?i:and)\s+)?($NUMBER)\s*($timeUnit)""")
    private val remainderSuffix = Regex("""\s*(?:あまり|余り|(?i:remainder\b))""")
    private val electricalQuantityAnswer = Regex("""($NUMBER)\s*($electricalUnit)""")
    private val listMarker = Regex("""^(?:[-*+]\s+|[0-9]+[.)]\s+)""")
    private val tableDivider = Regex(""":?-{3,}:?""")
    private val expressionHeaders = setOf("計算", "計算式", "式", "calculation", "expression", "formula")
    private val answerHeaders = setOf("答え", "解答", "回答", "結果", "計算結果", "answer", "result")
    private val emphasis = Regex("""(?<![0-9A-Za-z*])\*\*(?![\s*])(.+?)(?<!\s)\*\*(?![0-9A-Za-z*])""")
    private val inlineCode = Regex("""(?<!\x60)\x60([^\x60]+)\x60(?!\x60)""")
    private val latexFraction = Regex("""\\frac\{([+-]?[0-9]+)\}\{([+-]?[0-9]+)\}""")
    private val latexDisplayFraction = Regex("""\\frac\{([^{}]+)\}\{([^{}]+)\}""")
    private val latexBox = Regex("""\\boxed\{([^{}]+)\}""")
    private val latexUnit = Regex("""\\(?:text|mathrm)\{\s*($unit)\s*\}""")
    private val latexDelimiterSize = Regex("""\\(?:left|right)\s*(?=[(){}])""")
    private val latexSpacing = Regex("""\\(?:[,;:! ]|(?:quad|qquad)\b)""")
    private val latexStyle = Regex("""\\(?:displaystyle|textstyle|scriptstyle)\b""")
    private val latexFractionStyle = Regex("""\\[dt]frac\b""")
    private val whitespace = Regex("""\s+""")
    private val equationRelation = Regex("""(?<![<>!=])[=≈≒≃]""")
    private val isoDate = Regex("""\d{4}[-/]\d{1,2}[-/]\d{1,2}""")
    private val approximatePrefix = Regex("""^(?:[≈≒≃]|約|およそ|approximately\b|about\b)\s*""", RegexOption.IGNORE_CASE)
    private val ellipsis = Regex("""(?:…+|\.{3,})$""")
    private val sentencePeriod = Regex("""(?<!\.)\.$""")
    private val sentenceBreak = Regex("""。|(?<!\.)\.\s+(?=[A-Za-z])""")
    private val mathStart = Regex("""^(?:[+\-.\d(√]|\\|(?:sin|cos|tan|log|ln|sqrt)\s*\(|[a-z][²³^])""", RegexOption.IGNORE_CASE)
    private val declaredAnswerPrefix = Regex(
        """^(?:(?:最終(?:の)?(?:答え|解答|結果)|答え|解答|結果|計算結果|結論)(?:は|\s*:)|(?:the )?(?:final )?(?:answer|result)(?: is\b|\s*:))\s*""",
        RegexOption.IGNORE_CASE,
    )
    private val answerLeadIn = Regex(
        """^(?:(?:計算すると|したがって|従って|よって|はい|いいえ)[、,]|(?:therefore|thus),)\s*""",
        RegexOption.IGNORE_CASE,
    )
    private val markdownHeading = Regex("""^#{1,6}\s+""")
    private val answerHeadings = answerHeaders + setOf(
        "最終答え", "最終の答え", "最終解答", "最終結果", "結論", "final answer", "conclusion",
    )
    private val answerEnding = Regex("""\s*(?:です|でした|になります|となります)$""")
    private val questionPrefix = Regex("""^(?:what is|calculate|convert|is)\s+""", RegexOption.IGNORE_CASE)
    private val questionEnding = Regex(
        """\s*(?:(?:は\s*)?(?:成り立ちますか|成立しますか|成り立つ|成立する)|(?:を\s*)?(?:計算して|検算して|求めて)(?:ください)?|(?:の(?:答え|結果))?(?:を\s*)?教えて(?:ください)?|(?:に\s*)?換算して(?:ください)?|は\s*(?:いくつ(?:ですか)?|何(?:ですか)?)?|ですか)$""",
    )
    private val questionSentenceBreak = Regex("""。|(?<=\?)\s*(?=[^\s?])""")
    private val tableFormatInstruction = Regex(
        """(?:途中式と)?(?:最終(?:の)?答え|答え|計算結果|結果)を表(?:形式)?(?:にして|で(?:示して|答えて|まとめて))(?:ください)?""",
    )
    private val conversionFormatInstruction = Regex(
        """(小数(?:表記)?|時間(?:だけ|のみ))で(?:答えて|表して)(?:ください)?""",
    )
    private val calculationIntent = Regex("""検算|換算|計算(?:して|してください|結果)|\b(?:calculate|compute|convert)\b""", RegexOption.IGNORE_CASE)

    /** Accepts reply prose with fenced code already excluded. */
    fun review(prose: List<String>, precedingQuestion: String? = null): DriveLiteChatReview {
        val question = precedingQuestion?.takeIf { it.length <= DriveLiteFormula.MAX_LENGTH }?.let(::readQuestion)
        val requested = precedingQuestion != null && calculationIntent.containsMatchIn(precedingQuestion) &&
            readThreePhaseYFields(precedingQuestion) == null
        if (prose.sumOf { it.length.toLong() } > MAX_REPLY_LENGTH) {
            val hasMath = prose.any { text ->
                text.take(MAX_REPLY_LENGTH).lineSequence().any { looksLikeNumericEquation(it.trim()) }
            }
            return DriveLiteChatReview(replyTooLong = question != null || requested || hasMath)
        }

        val finalAnswer = when {
            question != null -> readFinalAnswer(prose, question) ?: DriveLiteFinalAnswerCheck.Unverified.ANSWER
            requested -> DriveLiteFinalAnswerCheck.Unverified.QUESTION
            else -> null
        }
        var hasUnparsedSteps = false
        val checks = prose.asSequence().flatMap(::readProse).distinct().mapNotNull { (request, tex) ->
            if (request == null) hasUnparsedSteps = true
            request?.let { check(it, tex) }
        }.toList()
        return DriveLiteChatReview(finalAnswer, checks, hasUnparsedSteps)
    }

    /** Used by one streamed Markdown segment. The caller supplies only visible, non-code text. */
    internal class Streaming {
        private var previousChecks = emptyMap<String, List<DriveLiteChatCheck>>()

        fun verify(text: String, formulas: List<LatexMath>): List<DriveLiteChatCheck> {
            val nextChecks = mutableMapOf<String, List<DriveLiteChatCheck>>()
            val results = if (text.length <= MAX_REPLY_LENGTH) {
                formulas.asSequence()
                    .filter { it.isClosedInStream(text) && isProseMath(text, it) && !hasRemainder(text, it) }
                    .distinctBy(LatexMath::tex)
                    .flatMap { math ->
                        val checks = previousChecks[math.tex] ?: readMath(math)
                            .filter { it.request != null }
                            .distinct()
                            .take(MAX_STREAMING_CHECKS)
                            .mapNotNull { (request, tex) -> request?.let { check(it, tex) } }
                            .toList()
                        nextChecks[math.tex] = checks
                        checks.asSequence()
                    }
                    .take(MAX_STREAMING_CHECKS)
                    .toList()
            } else {
                emptyList()
            }
            previousChecks = nextChecks
            return results
        }
    }

    private fun readProse(text: String): Sequence<Claim> = sequence {
        var start = 0
        for (math in findLatexMathForVerification(text).filter { it.display }) {
            yieldAll(readTextWithInlineMath(text.substring(start, math.start)))
            if (isProseMath(text, math)) yieldAll(readMath(math))
            start = math.end
        }
        yieldAll(readTextWithInlineMath(text.substring(start)))
    }

    private fun readTextWithInlineMath(text: String): Sequence<Claim> = sequence {
        val inline = findLatexMathForVerification(text).asSequence().filterNot { it.display }.flatMap { math ->
            when {
                !isProseMath(text, math) -> emptySequence()
                hasRemainder(text, math) -> sequenceOf(Claim(null))
                else -> readMath(math)
            }
        }.toList()
        yieldAll(inline)
        val requests = inline.mapTo(mutableSetOf(), Claim::request)
        yieldAll(readTextRows(text).filterNot(requests::contains).map { Claim(it) })
    }

    private fun readMath(math: LatexMath): Sequence<Claim> = readRows(
        latexRows(math.tex).asSequence().map { answerText(it.replace(whitespace, " ")) },
        mathBlock = true,
    ).map { Claim(it, math.tex) }

    private fun readTextRows(text: String): Sequence<DriveLiteRequest?> = readRows(
        proseRows(text).map { line ->
            when {
                !line.any(Char::isDigit) -> ""
                line.length > DriveLiteFormula.MAX_LENGTH -> line.trim()
                else -> answerText(line, allowListMarker = true)
            }
        },
    )

    private fun proseRows(text: String): Sequence<String> = sequence {
        val lines = text.lines()
        var table: TableColumns? = null
        for ((index, line) in lines.withIndex()) {
            if (!isProseLine(line)) {
                table = null
                yield("")
                continue
            }
            val activeTable = table
            val cells = tableCells(line)
            if (activeTable != null && cells != null) {
                if (!cells.all(tableDivider::matches)) {
                    val label = expressionText(cells.first()).lowercase()
                    when {
                        cells.size == 2 && label in answerHeadings -> yield("答え: ${cells[1]}")
                        activeTable.expression in cells.indices && activeTable.answer in cells.indices ->
                            yield("${cells[activeTable.expression]} = ${cells[activeTable.answer]}")
                    }
                }
                continue
            }
            val divider = lines.getOrNull(index + 1)?.let(::tableCells)
            table = if (cells != null && divider?.size == cells.size && divider.all(tableDivider::matches)) {
                val expression = cells.indexOfFirst { expressionText(it).lowercase() in expressionHeaders }
                val answer = cells.indexOfFirst { expressionText(it).lowercase() in answerHeaders }
                TableColumns(expression, answer)
            } else null
            if (table == null) yieldAll(line.splitToSequence(sentenceBreak)) else yield("")
        }
    }

    private fun tableCells(line: String): List<String>? {
        val text = line.trim()
        if ('|' !in text || "\\|" in text) return null
        return text.removePrefix("|").removeSuffix("|").split('|').map(String::trim)
            .takeIf { it.size >= 2 }
    }

    private fun readFinalAnswer(prose: List<String>, question: Question): DriveLiteFinalAnswerCheck? {
        val rows = prose.asSequence().flatMap { text ->
            sequence {
                var start = 0
                for (math in findLatexMathForVerification(text).filter { it.display }) {
                    yieldAll(proseRows(text.substring(start, math.start)).map { ReplyRow(it) })
                    if (isProseMath(text, math)) {
                        if (math.hasClosingDelimiter) {
                            yieldAll(latexRows(math.tex).asSequence().map { ReplyRow(it.replace(whitespace, " "), true) })
                        } else {
                            yield(ReplyRow("?", true))
                        }
                    }
                    start = math.end
                }
                yieldAll(proseRows(text.substring(start)).map { ReplyRow(it) })
            }
        }.map { row ->
            val text = statementText(row.text, allowListMarker = !row.mathBlock).replaceFirst(markdownHeading, "")
            val heading = text.lowercase() in answerHeadings
            row.copy(
                text = if (heading) "" else answerValueText(text),
                declaredAnswer = heading || declaredAnswerPrefix.containsMatchIn(text),
            )
        }.toList()
        val declared = rows.indexOfLast(ReplyRow::declaredAnswer)
        if (declared >= 0) {
            return rows.subList(declared, rows.size).firstOrNull { it.text.isNotBlank() }
                ?.let { checkFinalAnswer(question, it) }
        }
        rows.asReversed().firstNotNullOfOrNull { row ->
            row.text.takeIf { it.length <= DriveLiteFormula.MAX_LENGTH && !it.endsWith('?') }
                ?.let(question::directAnswer)
        }?.let { return it }
        return rows.lastOrNull { it.text.isNotBlank() && it.text != "以上" }?.let { checkFinalAnswer(question, it) }
    }

    private fun isProseLine(line: String): Boolean =
        !line.startsWith("    ") && !line.startsWith('\t') && !line.trimStart().startsWith('>')

    private fun isProseMath(text: String, math: LatexMath): Boolean {
        val lineStart = text.lastIndexOf('\n', math.start - 1) + 1
        return isProseLine(text.substring(lineStart, math.start))
    }

    private fun hasRemainder(text: String, math: LatexMath): Boolean =
        !math.display && remainderSuffix.matchAt(text, math.end) != null

    private fun readRows(rows: Sequence<String>, mathBlock: Boolean = false): Sequence<DriveLiteRequest?> = sequence {
        var continuedFrom: String? = null
        for (row in rows) {
            if (row.length > DriveLiteFormula.MAX_LENGTH || row.isBlank()) {
                if (looksLikeNumericEquation(row, mathBlock)) yield(null)
                continuedFrom = null
                continue
            }
            val links = equationRelation.findAll(row).toList()
            val first = links.firstOrNull()
            val left = row.take(first?.range?.first ?: row.length).trim()
            val single = if (links.size < 2 && left.isNotEmpty()) readClaim(row) else null
            if (single != null) {
                yield(single)
                continuedFrom = if (first != null && (single is DriveLiteRequest.Arithmetic || single is DriveLiteExpressionRequest)) {
                    if (first.value == "=") left else row.substring(first.range.last + 1).trim()
                } else null
                continue
            }
            var source = left.ifEmpty { continuedFrom.orEmpty() }
            continuedFrom = null
            if (!mathBlock && (source.isEmpty() || links.size == 1 && left.isNotEmpty())) {
                if (looksLikeNumericEquation(row)) yield(null)
                continue
            }
            if (mathBlock && links.isEmpty()) {
                continuedFrom = left.takeIf { DriveLiteFormula.parse(it) != null }
            }
            for ((index, link) in links.withIndex()) {
                val answerEnd = links.getOrNull(index + 1)?.range?.first ?: row.length
                val answer = row.substring(link.range.last + 1, answerEnd).trim()
                val request = expressionRequest(source, answer, link.value, allowLiteral = mathBlock)
                if (request != null) {
                    yield(request)
                    // An equality after an approximation refers to the rounded value.
                    if (link.value != "=") source = answer
                } else {
                    if (looksLikeNumericEquation(row, mathBlock)) yield(null)
                    if (!mathBlock) break
                    // A symbolic row can end with a numeric substitution. Check subsequent
                    // arithmetic from that value without claiming the symbolic step was verified.
                    source = answer.takeIf { DriveLiteFormula.parse(it) != null }.orEmpty()
                }
                continuedFrom = source.takeIf(String::isNotEmpty)
            }
        }
    }

    private fun looksLikeNumericEquation(row: String, mathBlock: Boolean = false): Boolean {
        if (row.endsWith('?') || (!mathBlock && !mathStart.containsMatchIn(row))) return false
        val relation = equationRelation.find(row) ?: return false
        return row.substring(relation.range.last + 1).any(Char::isDigit) &&
            !isoDate.matches(row.substring(0, relation.range.first).trim())
    }

    private fun readClaim(text: String): DriveLiteRequest? {
        val legacyText = text.normalizeLiteralFractions()
        arithmeticClaim.matchEntire(legacyText)?.let { return it.arithmeticRequest(it.groupValues[4]) }
        conversionStatement.matchEntire(legacyText)?.let {
            val (value, from, answer) = it.destructured
            val claimed = readQuantity(answer) ?: readMixedDuration(answer)
            if (claimed != null) {
                return DriveLiteRequest.Conversion(value.numeric(), units.getValue(from), claimed.unit, claimed.value)
            }
        }
        comparisonClaim.matchEntire(legacyText)?.let {
            val claimed = booleans[it.groupValues[4].lowercase()] ?: true
            return it.thresholdRequest(claimed)
        }
        japaneseComparisonClaim.matchEntire(legacyText)?.let {
            return it.japaneseThresholdRequest(it.groupValues[4].isEmpty())
        }
        val (expression, connector, answer) = expressionClaim.matchEntire(text)?.destructured ?: return null
        return expressionRequest(expression, answer, connector)
    }

    private fun readQuestion(question: String): Question? {
        val normalized = expressionText(question).replaceFirst(questionPrefix, "").trim().removeSuffix("。").trimEnd()
        val clauses = normalized.split(questionSentenceBreak).map(String::trim)
        val instructions = clauses.drop(1)
        val formatInstruction = instructions.singleOrNull()?.let(conversionFormatInstruction::matchEntire)
        val format = when (formatInstruction?.groupValues?.get(1)) {
            "小数", "小数表記" -> ConversionFormat.DECIMAL
            "時間だけ", "時間のみ" -> ConversionFormat.SINGLE_UNIT
            else -> ConversionFormat.ANY
        }
        val questionText = if (formatInstruction != null || instructions.all(tableFormatInstruction::matches)) {
            clauses.first()
        } else normalized
        val cleanQuestion = questionText.replace(sentencePeriod, "").trimEnd()
        val withoutQuestion = cleanQuestion.removeSuffix("?").trimEnd().replace(questionEnding, "").trim()
        val expression = unwrapMath(
            if (cleanQuestion.endsWith('?')) withoutQuestion.removeSuffix("=").trimEnd() else withoutQuestion,
        )
        val legacyExpression = expression.normalizeLiteralFractions()
        conversionQuestion.matchEntire(legacyExpression)?.let {
            val (_, value, from, requestedUnit) = it.groupValues
            return conversionQuestion(value.numeric(), units.getValue(from), units.getValue(requestedUnit), format)
        }
        if (format != ConversionFormat.ANY) return null
        electricalConversionQuestion.matchEntire(legacyExpression)?.let {
            val (_, value, from, requestedUnit) = it.groupValues
            val source = value + " " + electricalUnits.getValue(from).symbol
            val to = electricalUnits.getValue(requestedUnit)
            return Question { answer, relation ->
                val quantity = electricalQuantityAnswer.matchEntire(answer.normalizeLiteralFractions())
                if (quantity == null) missingConversionUnit(answer)
                else {
                    val (_, claimed, unit) = quantity.groupValues
                    expressionRequest(source, claimed + " " + to.symbol, relation)?.let { request ->
                        verifyConversion(request, electricalUnits.getValue(unit) == to)
                    }
                }
            }
        }
        comparisonQuestion.matchEntire(legacyExpression)?.let { match ->
            return Question { answer, _ ->
                booleans[answer.lowercase()]?.let { checked(match.thresholdRequest(it)) }
            }
        }
        japaneseComparisonQuestion.matchEntire(legacyExpression)?.let { match ->
            return Question { answer, _ ->
                booleans[answer.lowercase()]?.let { checked(match.japaneseThresholdRequest(it)) }
            }
        }
        if (isoDate.matches(expression)) return null
        val arithmetic = arithmeticQuestion.matchEntire(legacyExpression)
        val formula = DriveLiteFormula.parse(expression) ?: return null
        if (formula.literalPlaces != null) return null
        return Question { answer, relation ->
            val literal = answer.normalizeLiteralFractions()
            val simple = if (numberAnswer.matches(literal) && relation !in listOf("≈", "≒", "≃")) {
                arithmetic?.arithmeticRequest(literal)
            } else null
            val request = simple ?: expressionRequest(expression, answer, relation)
            request?.let(::checked)
        }
    }

    private fun conversionQuestion(value: String, from: DriveLiteUnit, to: DriveLiteUnit, format: ConversionFormat): Question {
        val sourceValue = Rational.parse(value)
        return object : Question {
            override fun verify(answer: String, relation: String?): DriveLiteFinalAnswerCheck? {
                val text = answer.normalizeLiteralFractions()
                val single = readQuantity(text)
                val claimed = single ?: readMixedDuration(text) ?: return missingConversionUnit(answer)
                val correctFormat = when (format) {
                    ConversionFormat.ANY -> true
                    ConversionFormat.SINGLE_UNIT -> single != null
                    ConversionFormat.DECIMAL -> single != null && '/' !in single.value
                }
                val request = DriveLiteRequest.Conversion(value, from, to, claimed.value)
                return verifyConversion(request, claimed.unit == to && correctFormat)
            }

            override fun directAnswer(statement: String): DriveLiteFinalAnswerCheck? {
                val (source, unit, answer) = conversionStatement.matchEntire(statement.normalizeLiteralFractions())
                    ?.destructured ?: return null
                if (sourceValue == null || sourceValue != Rational.parse(source.numeric()) || units[unit] != from) return null
                return verify(answer, null)
            }
        }
    }

    private fun readQuantity(text: String): Quantity? {
        val (value, unit) = quantityAnswer.matchEntire(text)?.destructured ?: return null
        return Quantity(value.numeric(), units.getValue(unit))
    }

    private fun readMixedDuration(text: String): Quantity? {
        val (whole, larger, remainder, smaller) = mixedDuration.matchEntire(text)?.destructured ?: return null
        val largeUnit = units.getValue(larger)
        val smallUnit = units.getValue(smaller)
        if (largeUnit.baseUnits <= smallUnit.baseUnits) return null
        val main = Rational.parse(whole.numeric())?.takeIf { it.sign >= 0 } ?: return null
        val extra = Rational.parse(remainder.numeric())?.takeIf { it.sign >= 0 } ?: return null
        val ratio = Rational.of(smallUnit.baseUnits.toBigInteger(), largeUnit.baseUnits.toBigInteger())
        return Quantity((main + extra * ratio).display(), largeUnit)
    }

    private fun missingConversionUnit(answer: String): DriveLiteFinalAnswerCheck? =
        DriveLiteFinalAnswerCheck.Unverified.UNIT.takeIf { numberAnswer.matches(answer.normalizeLiteralFractions()) }

    private fun checked(request: DriveLiteRequest) = DriveLiteFinalAnswerCheck.Checked(check(request))

    private fun verifyConversion(request: DriveLiteRequest, correctUnit: Boolean): DriveLiteFinalAnswerCheck.Checked {
        val check = check(request)
        val verified = check.result as? DriveLiteResult.Verified
        return if (verified != null && !correctUnit) {
            DriveLiteFinalAnswerCheck.Checked(check.copy(result = DriveLiteResult.Corrected(verified.expected, verified.approximate)))
        } else DriveLiteFinalAnswerCheck.Checked(check)
    }

    private fun checkFinalAnswer(question: Question, row: ReplyRow): DriveLiteFinalAnswerCheck? {
        val statement = row.text
        if (statement.length > DriveLiteFormula.MAX_LENGTH || statement.endsWith('?')) return null
        question.verify(statement, null)?.let { return it }
        question.directAnswer(statement)?.let { return it }
        when (val claim = readClaim(statement)) {
            is DriveLiteRequest.Threshold -> return question.verify(claim.claimed.toString(), null)
            is DriveLiteRequest.Conversion -> return conversionStatement.matchEntire(statement.normalizeLiteralFractions())
                ?.groupValues?.get(3)?.let { question.verify(it, null) }
            else -> Unit
        }
        val relations = equationRelation.findAll(statement).toList()
        if (relations.isNotEmpty()) {
            val source = statement.substring(0, relations.first().range.first).trim()
            val numericMathRow = row.mathBlock &&
                (source.isEmpty() || readRows(sequenceOf(statement), mathBlock = true).any { it != null })
            if (canReadAnswerSource(source) || numericMathRow) {
                val last = relations.last()
                return question.verify(statement.substring(last.range.last + 1).trim(), last.value)
            }
            return null
        }
        val (source, relation, answer) = expressionClaim.matchEntire(statement)?.destructured ?: return null
        return if (canReadAnswerSource(source.trim())) question.verify(answer.trim(), relation) else null
    }

    private fun canReadAnswerSource(source: String): Boolean =
        !isoDate.matches(source) && (
            DriveLiteFormula.parse(source) != null || quantityAnswer.matches(source.normalizeLiteralFractions())
        )

    private fun expressionRequest(
        source: String,
        answer: String,
        connector: String? = null,
        allowLiteral: Boolean = false,
    ): DriveLiteExpressionRequest? {
        val expression = unwrapMath(source.trim())
        if (isoDate.matches(expression)) return null
        val formula = DriveLiteFormula.parse(expression) ?: return null
        if (formula.literalPlaces != null && formula.literalUnit == null && !allowLiteral) return null

        val approximate = approximatePrefix.find(answer) != null || connector in listOf("≈", "≒", "≃")
        val visibleAnswer = unwrapMath(answer.replaceFirst(approximatePrefix, "").trim())
        val truncated = ellipsis.containsMatchIn(visibleAnswer)
        val claim = visibleAnswer.replace(ellipsis, "").trimEnd()
        val claimed = DriveLiteFormula.parse(claim) ?: return null
        val rounding = when {
            truncated -> RoundingMode.DOWN
            approximate -> RoundingMode.HALF_UP
            else -> null
        }
        if (rounding != null && claimed.literalPlaces == null) return null
        return DriveLiteExpressionRequest(
            expression.displayFormula(),
            formula,
            claim.displayFormula(),
            claimed,
            rounding,
            inferApproximation = connector != "=",
        )
    }

    private fun MatchResult.arithmeticRequest(claimed: String): DriveLiteRequest.Arithmetic? {
        val (_, left, operator, right) = groupValues
        if (operator == "/" && ('/' in left || '/' in right)) {
            val index = groups[2]!!.range.first - range.first
            // More than one slash needs whitespace around the operator to disambiguate fractions.
            if (!value[index - 1].isWhitespace() || !value[index + 1].isWhitespace()) return null
        }
        return DriveLiteRequest.Arithmetic(left.numeric(), driveLiteOperators.getValue(operator), right.numeric(), claimed.numeric())
    }

    private fun MatchResult.thresholdRequest(claimed: Boolean): DriveLiteRequest.Threshold {
        val (_, value, operator, limit) = groupValues
        return DriveLiteRequest.Threshold(value.numeric(), comparisons.getValue(operator), limit.numeric(), claimed)
    }

    private fun MatchResult.japaneseThresholdRequest(claimed: Boolean): DriveLiteRequest.Threshold {
        val (_, value, limit, operator) = groupValues
        return DriveLiteRequest.Threshold(value.numeric(), japaneseComparisons.getValue(operator), limit.numeric(), claimed)
    }

    private fun check(request: DriveLiteRequest, tex: String? = null) =
        DriveLiteChatCheck(request, DriveLiteVerifier.verify(request), tex)

    private fun answerText(text: String, allowListMarker: Boolean = false): String {
        return answerValueText(statementText(text, allowListMarker))
    }

    private fun statementText(text: String, allowListMarker: Boolean): String =
        expressionText(text).let { if (allowListMarker) it.replaceFirst(listMarker, "") else it }

    private fun answerValueText(statement: String): String =
        unwrapMath(statement.trimEnd().removeSuffix("。").replace(sentencePeriod, "").trimEnd()
            .replaceFirst(declaredAnswerPrefix, "").replaceFirst(answerLeadIn, "").replace(answerEnding, "").trim())

    private fun expressionText(text: String): String {
        val normalized = buildString(text.length) {
            for (character in text) {
                append(
                    when (character) {
                        in '\uFF01'..'\uFF5E' -> character - 0xFEE0
                        '\u3000', '\u00A0', '\u202F' -> ' '
                        '−' -> '-'
                        else -> character
                    },
                )
            }
        }
        return stripMathDelimiters(ElectricalUnit.normalizeTex(normalized
            .replace(emphasis) { it.groupValues[1] }
            .replace(inlineCode) { it.groupValues[1] }
            .replace(latexBox) { it.groupValues[1] }
            .replace(latexUnit) { it.groupValues[1] }
            .replace(latexDelimiterSize, "")
            .replace(latexSpacing, " ")
            .replace(latexStyle, "")
            .replace(latexFractionStyle) { "\\frac" }
            .replace("\\times", "×").replace("\\cdot", "×").replace("\\div", "÷")
            .replace("\\approx", "≈").replace("\\simeq", "≃")
            .replace("\\leq", "≤").replace("\\geq", "≥")
            .trim()))
    }

    private fun stripMathDelimiters(text: String): String {
        val formulas = findLatexMath(text)
        if (formulas.isEmpty()) return text
        return buildString(text.length) {
            var start = 0
            for (formula in formulas) {
                append(text, start, formula.start)
                append(formula.tex)
                start = formula.end
            }
            append(text, start, text.length)
        }
    }

    private fun unwrapMath(text: String): String = stripMathDelimiters(text).trim()

    private fun String.numeric() = replace(",", "")

    private fun String.normalizeLiteralFractions() = replace(latexFraction) { it.groupValues[1] + "/" + it.groupValues[2] }

    private fun String.displayFormula() = replace(latexDisplayFraction) {
        "(${it.groupValues[1]}/${it.groupValues[2]})"
    }.replace("\\sqrt", "√")

    private fun alternatives(tokens: Set<String>) =
        tokens.sortedByDescending(String::length).joinToString("|", transform = Regex::escape)
}
