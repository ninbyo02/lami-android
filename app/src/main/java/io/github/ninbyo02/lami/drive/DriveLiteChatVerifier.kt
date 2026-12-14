package io.github.ninbyo02.lami.drive

import io.github.ninbyo02.lami.math.ElectricalUnit
import io.github.ninbyo02.lami.math.LatexMath
import io.github.ninbyo02.lami.math.findLatexMath
import io.github.ninbyo02.lami.math.isClosedInStream
import io.github.ninbyo02.lami.math.latexRows
import java.math.RoundingMode

internal data class DriveLiteChatCheck(
    val request: DriveLiteRequest,
    val result: DriveLiteResult,
    val tex: String? = null,
)

internal object DriveLiteChatVerifier {
    private data class Claim(val request: DriveLiteRequest, val tex: String? = null)

    private const val MAX_REPLY_LENGTH = 32_768
    private const val MAX_CHECKS = 8
    private const val INTEGER = """(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)"""
    private const val NUMBER = """(?:[+-]?$INTEGER/[+-]?[0-9]+|[+-]?(?:$INTEGER(?:\.[0-9]+)?|\.[0-9]+))"""
    private const val ANSWER_CONNECTOR = """=|(?:の(?:答え|結果))?は|を計算すると\s*[、,]?|(?i:\b(?:is|equals)\b)"""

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
    private val operator = alternatives(driveLiteOperators.keys)
    private val comparator = alternatives(comparisons.keys)
    private val japaneseComparator = alternatives(japaneseComparisons.keys)
    private val boolean = alternatives(booleans.keys)
    private val arithmetic = """($NUMBER)\s*($operator)\s*($NUMBER)"""
    private val comparison = """($NUMBER)\s*($comparator)\s*($NUMBER)"""
    private val japaneseComparison = """($NUMBER)\s*は\s*($NUMBER)\s*($japaneseComparator)"""
    private val arithmeticClaim = Regex("""$arithmetic\s*(?:$ANSWER_CONNECTOR)\s*($NUMBER)""")
    private val expressionClaim = Regex("""(.+?)\s*([≈≒≃]|$ANSWER_CONNECTOR)\s*(.+)""")
    private val conversionClaim = Regex("""($NUMBER)\s*($unit)\s*(?:=|→|->|は)\s*($NUMBER)\s*($unit)""")
    private val comparisonClaim = Regex(
        """$comparison(?:\s*(?:=|:|は)\s*((?i:$boolean)))?""",
    )
    private val japaneseComparisonClaim = Regex("""$japaneseComparison\s*(ではない|ではありません)?""")
    private val arithmeticQuestion = Regex(arithmetic)
    private val conversionQuestion = Regex(
        """($NUMBER)\s*($unit)\s*(?:は\s*(?:何\s*)?|を\s*|(?i:in|to)\s+|=\s*\?\s*|→\s*|->\s*)($unit)""",
    )
    private val comparisonQuestion = Regex(comparison)
    private val japaneseComparisonQuestion = Regex(japaneseComparison)
    private val numberAnswer = Regex(NUMBER)
    private val quantityAnswer = Regex("""($NUMBER)\s*($unit)""")
    private val listMarker = Regex("""^(?:[-*+]\s+|[0-9]+[.)]\s+)""")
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
    private val answerPrefix = Regex(
        """^(?:(?:答え|結果|計算結果)(?:は|\s*:)|(?:計算すると|したがって|よって|はい|いいえ)[、,]|(?:the )?(?:answer|result)(?: is\b|\s*:))\s*""",
        RegexOption.IGNORE_CASE,
    )
    private val answerEnding = Regex("""\s*(?:です|でした|になります|となります)$""")
    private val questionPrefix = Regex("""^(?:what is|calculate|convert|is)\s+""", RegexOption.IGNORE_CASE)
    private val questionEnding = Regex(
        """\s*(?:(?:は\s*)?(?:成り立ちますか|成立しますか|成り立つ|成立する)|(?:を\s*)?計算して(?:ください)?|(?:に\s*)?換算して(?:ください)?|は\s*(?:いくつ(?:ですか)?|何(?:ですか)?)?|ですか)$""",
    )

    /** Accepts visible prose, with fenced code already separated by the chat renderer. */
    fun verify(prose: List<String>, precedingQuestion: String? = null): List<DriveLiteChatCheck> {
        if (prose.sumOf(String::length) > MAX_REPLY_LENGTH) return emptyList()
        val explicit = prose.asSequence()
            .flatMap(::readProse)
            .distinct()
            .take(MAX_CHECKS)
            .map { (request, tex) -> check(request, tex) }
            .toList()
        if (explicit.isNotEmpty() || precedingQuestion == null) return explicit

        val conciseReply = prose.singleOrNull()?.trim()?.takeIf { it.length <= DriveLiteFormula.MAX_LENGTH }
            ?: return emptyList()
        val question = precedingQuestion.trim().takeIf { it.length <= DriveLiteFormula.MAX_LENGTH }
            ?: return emptyList()
        return readQuestionAndAnswer(question, answerText(conciseReply))?.let { listOf(check(it)) }.orEmpty()
    }

    /** Used by one streamed Markdown segment. The caller supplies only visible, non-code text. */
    internal class Streaming {
        private var previousChecks = emptyMap<String, List<DriveLiteChatCheck>>()

        fun verify(text: String, formulas: List<LatexMath>): List<DriveLiteChatCheck> {
            val nextChecks = mutableMapOf<String, List<DriveLiteChatCheck>>()
            val results = if (text.length <= MAX_REPLY_LENGTH) {
                formulas.asSequence()
                    .filter { it.isClosedInStream(text) && isProseMath(text, it) }
                    .distinctBy(LatexMath::tex)
                    .flatMap { math ->
                        val checks = previousChecks[math.tex] ?: readMath(math)
                            .distinct()
                            .take(MAX_CHECKS)
                            .map { (request, tex) -> check(request, tex) }
                            .toList()
                        nextChecks[math.tex] = checks
                        checks.asSequence()
                    }
                    .take(MAX_CHECKS)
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
        for (math in findLatexMath(text).filter { it.display }) {
            yieldAll(readTextWithInlineMath(text.substring(start, math.start)))
            if (isProseMath(text, math)) yieldAll(readMath(math))
            start = math.end
        }
        yieldAll(readTextWithInlineMath(text.substring(start)))
    }

    private fun readTextWithInlineMath(text: String): Sequence<Claim> = sequence {
        val inline = findLatexMath(text).asSequence().filterNot { it.display }.flatMap { math ->
            if (isProseMath(text, math)) readMath(math) else emptySequence()
        }.toList()
        yieldAll(inline)
        val requests = inline.mapTo(mutableSetOf(), Claim::request)
        yieldAll(readTextRows(text).filterNot(requests::contains).map { Claim(it) })
    }

    private fun readMath(math: LatexMath): Sequence<Claim> = readRows(
        latexRows(math.tex).asSequence().map { answerText(it.replace(whitespace, " ")) },
        mathBlock = true,
    ).map { Claim(it, math.tex) }

    private fun readTextRows(text: String): Sequence<DriveLiteRequest> = readRows(
        text.lineSequence().flatMap { line ->
            if (isProseLine(line)) line.splitToSequence('。') else sequenceOf("")
        }.map { line ->
            if (line.length <= DriveLiteFormula.MAX_LENGTH && line.any { it in '0'..'9' || it in '０'..'９' }) {
                answerText(line, allowListMarker = true)
            } else {
                ""
            }
        },
    )

    private fun isProseLine(line: String): Boolean =
        !line.startsWith("    ") && !line.startsWith('\t') && !line.trimStart().startsWith('>')

    private fun isProseMath(text: String, math: LatexMath): Boolean {
        val lineStart = text.lastIndexOf('\n', math.start - 1) + 1
        return isProseLine(text.substring(lineStart, math.start))
    }

    private fun readRows(rows: Sequence<String>, mathBlock: Boolean = false): Sequence<DriveLiteRequest> = sequence {
        var continuedFrom: String? = null
        for (row in rows) {
            if (row.length > DriveLiteFormula.MAX_LENGTH || row.isBlank()) {
                continuedFrom = null
                continue
            }
            val links = equationRelation.findAll(row).take(MAX_CHECKS).toList()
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
            if (!mathBlock && (source.isEmpty() || links.size == 1 && left.isNotEmpty())) continue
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
                    if (!mathBlock) break
                    // A symbolic row can end with a numeric substitution. Check subsequent
                    // arithmetic from that value without claiming the symbolic step was verified.
                    source = answer.takeIf { DriveLiteFormula.parse(it) != null }.orEmpty()
                }
                continuedFrom = source.takeIf(String::isNotEmpty)
            }
        }
    }

    private fun readClaim(text: String): DriveLiteRequest? {
        val legacyText = text.normalizeLiteralFractions()
        arithmeticClaim.matchEntire(legacyText)?.let { return it.arithmeticRequest(it.groupValues[4]) }
        conversionClaim.matchEntire(legacyText)?.let {
            val (_, value, from, claimed, to) = it.groupValues
            return DriveLiteRequest.Conversion(value.numeric(), units.getValue(from), units.getValue(to), claimed.numeric())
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

    private fun readQuestionAndAnswer(question: String, reply: String): DriveLiteRequest? {
        val cleanQuestion = expressionText(question).replaceFirst(questionPrefix, "").trim()
        val withoutQuestion = cleanQuestion.removeSuffix("?").trimEnd().replace(questionEnding, "").trim()
        val expression = unwrapMath(
            if (cleanQuestion.endsWith('?')) withoutQuestion.removeSuffix("=").trimEnd() else withoutQuestion,
        )
        val legacyExpression = expression.normalizeLiteralFractions()
        val legacyReply = reply.normalizeLiteralFractions()
        arithmeticQuestion.matchEntire(legacyExpression)?.let {
            if (numberAnswer.matches(legacyReply)) return it.arithmeticRequest(legacyReply)
        }
        conversionQuestion.matchEntire(legacyExpression)?.let {
            val (_, value, from, requestedUnit) = it.groupValues
            val to = units.getValue(requestedUnit)
            val quantity = quantityAnswer.matchEntire(legacyReply)
            val claimed = when {
                quantity != null && units[quantity.groupValues[2]] == to -> quantity.groupValues[1]
                numberAnswer.matches(legacyReply) -> legacyReply
                else -> return null
            }
            return DriveLiteRequest.Conversion(value.numeric(), units.getValue(from), to, claimed.numeric())
        }
        booleans[reply.lowercase()]?.let { claimed ->
            return comparisonQuestion.matchEntire(legacyExpression)?.thresholdRequest(claimed)
                ?: japaneseComparisonQuestion.matchEntire(legacyExpression)?.japaneseThresholdRequest(claimed)
        }
        return expressionRequest(expression, reply)
    }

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
        val plain = expressionText(text)
        val statement = if (allowListMarker) plain.replaceFirst(listMarker, "") else plain
        return unwrapMath(statement.trimEnd().removeSuffix("。").replace(sentencePeriod, "").trimEnd()
            .replaceFirst(answerPrefix, "").replace(answerEnding, "").trim())
    }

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
