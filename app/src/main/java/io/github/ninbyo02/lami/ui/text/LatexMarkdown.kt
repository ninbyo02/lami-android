package io.github.ninbyo02.lami.ui.text

import io.github.ninbyo02.lami.math.LatexMath
import io.github.ninbyo02.lami.math.findLatexMath
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.CustomNode
import org.commonmark.node.Node
import org.commonmark.node.Text
import org.commonmark.parser.Parser
import org.commonmark.renderer.NodeRenderer
import org.commonmark.renderer.html.AttributeProvider
import org.commonmark.renderer.html.HtmlNodeRendererContext
import org.commonmark.renderer.html.HtmlRenderer

private val extensions = listOf(StrikethroughExtension.create(), TablesExtension.create())
private val parser = Parser.builder().extensions(extensions).build()
private val renderer = HtmlRenderer.builder()
    .extensions(extensions)
    .escapeHtml(true)
    .attributeProviderFactory {
        AttributeProvider { _, tag, attributes ->
            if (tag == "a") {
                val destination = attributes["href"].orEmpty()
                if (!destination.startsWith("https://", ignoreCase = true) &&
                    !destination.startsWith("http://", ignoreCase = true)
                ) {
                    attributes.remove("href")
                }
            }
            if (tag == "img") attributes.remove("src")
        }
    }
    .nodeRendererFactory(::LatexNodeRenderer)
    .build()

private val boldText = Regex("""(?<!\*)\*\*([^*\r\n]+)\*\*(?!\*)""")
private val markdownCode = Regex("""(\x60+)[^\r\n]*?\1""")

/** Supplies the whitespace CommonMark requires next to Japanese punctuation in bold prose. */
internal fun normalizeJapaneseMarkdownEmphasis(text: String): String {
    if ("**" !in text) return text
    val protected by lazy(LazyThreadSafetyMode.NONE) {
        findLatexMath(text).map { it.start until it.end } + markdownCode.findAll(text).map { it.range }.toList()
    }
    val boundaries = sortedSetOf<Int>()
    for (match in boldText.findAll(text)) {
        val content = match.groupValues[1]
        val start = match.range.first
        val end = match.range.last + 1
        val needsStartSpace = content.first() in "「『（【［《〈" && text.getOrNull(start - 1)?.isJapaneseLetter() == true
        val needsEndSpace = content.last() in "」』）】］》〉！？" && text.getOrNull(end)?.isJapaneseLetter() == true
        if (!needsStartSpace && !needsEndSpace) continue
        if (protected.any { it.first < end && start <= it.last }) continue
        if (needsStartSpace) boundaries += start
        if (needsEndSpace) boundaries += end
    }
    if (boundaries.isEmpty()) return text
    return buildString(text.length + boundaries.size) {
        var start = 0
        for (boundary in boundaries) {
            append(text, start, boundary)
            append('\u2009')
            start = boundary
        }
        append(text, start, text.length)
    }
}

private fun Char.isJapaneseLetter(): Boolean = when (Character.UnicodeScript.of(code)) {
    Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> true
    else -> false
}

internal data class LatexMathNote(val text: String, val correction: Boolean)

internal fun renderLatexMarkdown(
    text: String,
    formulas: List<LatexMath>,
    notes: Map<String, List<LatexMathNote>> = emptyMap(),
): String {
    var marker = "LAMITEX"
    while (text.contains(marker)) marker += "Q"
    val markdown = buildString {
        var start = 0
        for ((index, formula) in formulas.withIndex()) {
            append(text, start, formula.start)
            append(marker)
            append(index)
            append('Z')
            start = formula.end
        }
        append(text, start, text.length)
    }
    val pattern = Regex("${marker}(\\d+)Z")
    val document = parser.parse(markdown)
    document.accept(object : AbstractVisitor() {
        override fun visit(textNode: Text) {
            val literal = textNode.literal
            val matches = pattern.findAll(literal).mapNotNull { match ->
                match.groupValues[1].toIntOrNull()?.let(formulas::getOrNull)?.let { match to it }
            }.toList()
            if (matches.isEmpty()) return
            var start = 0
            for ((match, formula) in matches) {
                if (start < match.range.first) {
                    textNode.insertBefore(Text(literal.substring(start, match.range.first)))
                }
                textNode.insertBefore(
                    LatexNode(formula, text.substring(formula.start, formula.end), notes[formula.tex].orEmpty()),
                )
                start = match.range.last + 1
            }
            if (start < literal.length) textNode.insertBefore(Text(literal.substring(start)))
            textNode.unlink()
        }
    })
    return renderer.render(document)
}

private class LatexNode(val math: LatexMath, val original: String, val notes: List<LatexMathNote>) : CustomNode()

private class LatexNodeRenderer(private val context: HtmlNodeRendererContext) : NodeRenderer {
    override fun getNodeTypes(): Set<Class<out Node>> = setOf(LatexNode::class.java)

    override fun render(node: Node) {
        val formula = node as LatexNode
        val kind = if (formula.math.display) "math-block" else "math-inline"
        context.writer.tag("span", mapOf("class" to kind, "data-tex" to formula.math.tex))
        context.writer.text(formula.original)
        context.writer.tag("/span")
        for (note in formula.notes) {
            val style = buildString {
                append("math-check")
                if (formula.math.display) append(" math-check-block")
                if (note.correction) append(" math-check-correction")
            }
            context.writer.tag("span", mapOf("class" to style))
            context.writer.text(note.text)
            context.writer.tag("/span")
        }
    }
}
