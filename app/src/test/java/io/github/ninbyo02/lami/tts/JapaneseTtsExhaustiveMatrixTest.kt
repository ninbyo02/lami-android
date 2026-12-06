package io.github.ninbyo02.lami.tts

import io.github.ninbyo02.lami.ui.screens.home.sanitizeAssistantStreamingTextForTts
import io.github.ninbyo02.lami.ui.screens.home.sanitizeAssistantTextForTts
import io.github.ninbyo02.lami.ui.screens.home.splitQwenRealtimeStreamingText
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** Bounded exhaustive coverage of the reported vocabulary, not all Japanese speech. */
class JapaneseTtsExhaustiveMatrixTest {
    private data class Term(val id: String, val surface: String, val reading: String, val aliases: List<String>)
    private data class Case(val id: String, val text: String)
    private val assets = listOf(File("src/androidTest/assets/tts"), File("app/src/androidTest/assets/tts"))
        .first { it.isDirectory }
    private fun decode(text: String) = text.replace("\\n", "\n").replace("\\t", "\t").replace("\\\\", "\\")
    private fun rows(name: String) = assets.resolve(name).readLines().drop(1).filter(String::isNotBlank)
        .map { line -> line.split('\t').map(::decode) }
    private val terms = rows("terms.tsv").map { Term(it[0], it[1], it[2], listOf(it[1], it[2]) + it[3].split('|').filter(String::isNotEmpty)) }
    private val cases = rows("cases.tsv").map { Case(it[0], it[5]) }
    private fun hiragana(text: String) = text.map { if (it in 'ァ'..'ヶ') (it.code - 0x60).toChar() else it }.joinToString("")
    private val aliases = (terms.flatMap { term -> term.aliases.map { hiragana(it) to term.reading } } + ("例" to "れい"))
        .distinct().sortedByDescending { it.first.length }
    private fun canonical(text: String): String {
        var result = hiragana(text).replace("たとえば", "れい")
        for ((from, to) in aliases) result = result.replace(from, to)
        return result.filter(Char::isLetterOrDigit)
    }
    private fun speech(text: String): String {
        val clean = sanitizeAssistantTextForTts(text, preserveLayout = true)
        return ChatReplyPacing.retainLayout(clean, if (clean.isBlank()) "" else SpeechTextBuilder.build(clean))
    }
    private fun planned(text: String) = LamiSupertonicJapaneseText.split(speech(text))
    private fun balanced(text: String): Boolean {
        val pairs = mapOf('（' to '）', '(' to ')', '「' to '」', '『' to '』', '【' to '】', '[' to ']', '［' to '］')
        val expected = ArrayDeque<Char>()
        for (char in text) {
            when {
                char in pairs -> expected.addLast(pairs.getValue(char))
                char in pairs.values -> if (expected.isEmpty() || expected.removeLast() != char) return false
            }
        }
        return expected.isEmpty()
    }
    private fun layout(tokens: List<String>): List<Pair<Int, Int>> {
        var position = 0
        var pending = 0
        var hasSpeech = false
        val result = mutableListOf<Pair<Int, Int>>()
        for (token in tokens) {
            if (token.isBlank()) { pending = (pending + ChatReplyPacing.breakCount(token)).coerceAtMost(2); continue }
            val words = canonical(token)
            if (words.isEmpty()) continue
            if (hasSpeech && pending > 0) result += position to pending
            position += words.length
            hasSpeech = true
            pending = 0
        }
        return result
    }

    @Test fun allReportedTermsSurviveLayoutsOffsetsAndInputPartitions() {
        val failures = mutableListOf<String>()
        var manualChecks = 0
        var streamingChecks = 0
        fun failure(stage: String, id: String, offset: Int, partition: String, reason: String) {
            failures += listOf(stage, id, offset.toString(), partition, reason.replace('\n', ' ').replace('\t', ' ')).joinToString("\t")
        }
        fun checkPlan(id: String, offset: Int, partition: String, source: String, plan: List<String>) {
            val expected = canonical(speech(source))
            if (canonical(plan.joinToString("")) != expected) failure("content", id, offset, partition, "Meaningful text lost or repeated: $plan")
            if (plan.any { it.isNotBlank() && !ChatReplyPacing.isComma(it) && !balanced(it) })
                failure("parentheses", id, offset, partition, "Unbalanced synthesis phrase: $plan")
            val labels = Regex("(?<![\\p{L}\\p{N}])例[:：]").findAll(speech(source)).count()
            if (labels != plan.count(ChatReplyPacing::isExampleLabel))
                failure("example", id, offset, partition, "Expected $labels separately paced labels: $plan")
            val expectedLayout = layout(ChatReplyPacing.splitLayout(speech(source)) { line -> listOf(line) })
            if (layout(plan) != expectedLayout)
                failure("layout", id, offset, partition, "Line/paragraph boundaries changed: $plan")
            for (term in terms) {
                if (term.surface !in source) continue
                if (plan.none { canonical(it).contains(term.reading) })
                    failure("word", id, offset, partition, "${term.surface} split across synthesis phrases: $plan")
            }
        }
        fun streamed(case: Case, offset: Int, partition: Int) {
            streamingChecks++
            val source = "あ".repeat(offset) + case.text
            var consumed = 0
            var prefix: String? = null
            val spoken = mutableListOf<String>()
            fun update(text: String, final: Boolean) {
                val ready = splitQwenRealtimeStreamingText(text, final, consumed, prefix, shortPhrases = true)
                if (ready == null) {
                    failure("prefix", case.id, offset, partition.toString(), "Monotonic/final whitespace input was rejected")
                    return
                }
                for (raw in ready.texts) {
                    val start = consumed
                    consumed += raw.length
                    for (term in terms) {
                        var at = source.indexOf(term.surface)
                        while (at >= 0) {
                            var end = at + term.surface.length
                            if (source.getOrNull(end) in listOf('の', 'を', 'に', 'が', 'は', 'と', 'も', 'で', 'へ', 'や')) end++
                            if (consumed in (at + 1) until end)
                                failure("stream-boundary", case.id, offset, partition.toString(), "${term.surface}: boundary $consumed in $at..$end; raw=$raw")
                            at = source.indexOf(term.surface, at + term.surface.length)
                        }
                    }
                    val clean = sanitizeAssistantStreamingTextForTts(raw, preserveLayout = true)
                    if (clean.isNotEmpty()) spoken += LamiSupertonicJapaneseText.split(
                        ChatReplyPacing.retainLayout(clean, if (clean.isBlank()) "" else SpeechTextBuilder.build(clean)))
                    check(consumed >= start)
                }
                consumed = ready.consumedLength
                prefix = text.trimStart().take(consumed)
            }
            var partial = ""
            for (delta in source.chunked(partition)) { partial += delta; update(partial, false) }
            // Completion may trim the final blank lines without cancelling or repeating speech.
            update(source + "\n\n", false)
            update(source, true)
            val before = spoken.size
            update(source, true)
            if (spoken.size != before) failure("duplicate-final", case.id, offset, partition.toString(), "Repeated final repeated speech")
            checkPlan(case.id, offset, partition.toString(), source, spoken)
        }
        for (case in cases) {
            for (offset in 0..88) {
                manualChecks++
                val source = "あ".repeat(offset) + case.text
                checkPlan(case.id, offset, "manual", source, planned(source))
            }
            for (offset in 0..40) {
                val size = offset + case.text.length
                for (partition in listOf(1, 2, 3, 7, 16, 31, 32, size).distinct()) streamed(case, offset, partition)
            }
        }
        for (left in terms) for (right in terms) {
            val case = Case("pair-${left.id}-${right.id}", left.surface + "、" + right.surface + "。")
            for (partition in listOf(1, 2, 3, 7, 16, 31, 32, case.text.length).distinct()) streamed(case, 0, partition)
        }
        val out = File("build/outputs/tts-audit").apply { mkdirs() }
        out.resolve("host-failures.tsv").writeText("stage\tcase\toffset\tpartition\treason\n" + failures.joinToString("\n"))
        out.resolve("host-summary.properties").writeText("terms=${terms.size}\ncases=${cases.size}\nmanual_checks=$manualChecks\nstreaming_checks=$streamingChecks\nfailures=${failures.size}\n")
        assertTrue("${failures.size} issues across $manualChecks manual / $streamingChecks streaming conditions; see ${out.absolutePath}", failures.isEmpty())
    }
}
