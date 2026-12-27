package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.tts.SpeechInlineCode
import io.github.ninbyo02.lami.tts.SpeechUnits
import io.github.ninbyo02.lami.tts.readCelsiusForJapaneseVoice
import io.github.ninbyo02.lami.tts.readLatexForJapaneseSpeech
import io.github.ninbyo02.lami.tts.readMarkdownLinkLabelsForSpeech
import io.github.ninbyo02.lami.tts.withoutWebSearchSources

private const val ORDERED_LIST_MARKER = "[0-9]{1,9}[.)]"
private val fenceListMarker = Regex("^(?:[-+*]|$ORDERED_LIST_MARKER)[ \\t]+")
private val pendingListMarker = Regex("""(?:[-+*]|[0-9]{1,9}[.)]?)""")
private val spokenOrderedListMarker = Regex("(?m)^([ \\t]*)$ORDERED_LIST_MARKER[ \\t]+")

/** A Markdown list marker belongs to its source line, before speech removes whitespace or splits sentences. */
internal fun omitOrderedListMarkersForSpeech(text: String): String = spokenOrderedListMarker.replace(text, "$1")

/** Complete semantic spans before measuring the cumulative speech cursor. */
internal fun assistantStreamingSpeechText(text: String, final: Boolean): String {
    val prose = omitOrderedListMarkersForSpeech(assistantStreamingProse(text, final))
    val math = readLatexForJapaneseSpeech(prose, final)
    val links = readMarkdownLinkLabelsForSpeech(math, holdPendingLink = !final)
    val inline = SpeechInlineCode.render(links, final, keepIsoDelimiters = true, keepShortDelimiters = true)
    return SpeechUnits.render(readCelsiusForJapaneseVoice(SpeechUnits.completePrefix(inline, final)))
}

/** Project cumulative Markdown to prose before measuring the spoken prefix.
 * Pending fence markers are held until their meaning is known; code never enters
 * the speech queue, and closing a fence does not revise already queued prose.
 */
internal fun assistantStreamingProse(
    text: String,
    final: Boolean,
    describeFence: ((String) -> String)? = null,
): String = buildString {
    val source = withoutWebSearchSources(text.replace("\r\n", "\n").replace('\r', '\n'))
    var fence: Char? = null
    var fenceLength = 0
    var fenceQuoteDepth = 0
    var start = 0
    while (start < source.length) {
        val newline = source.indexOf('\n', start)
        val end = if (newline < 0) source.length else newline
        val line = source.substring(start, end)
        val complete = newline >= 0 || final
        var body = line.trimStart(' ', '\t')
        var quoteDepth = 0
        while (body.startsWith('>')) {
            quoteDepth++
            body = body.drop(1).trimStart(' ', '\t')
        }
        // A fenced block in a quotation also ends when that quotation ends.
        if (fence != null && quoteDepth < fenceQuoteDepth) fence = null
        // A list marker in literal code is not a new Markdown container.
        if (fence == null) fenceListMarker.find(body)?.let { body = body.substring(it.range.last + 1).trimStart(' ', '\t') }
        val marker = body.firstOrNull()?.takeIf { it == '`' || it == '~' }
        val length = if (marker == null) 0 else body.takeWhile { it == marker }.length
        if (fence != null) {
            if (complete && quoteDepth == fenceQuoteDepth && marker == fence && length >= fenceLength && body.drop(length).isBlank()) {
                fence = null
            }
        } else if (length >= 3 && (marker != '`' || '`' !in body.drop(length))) {
            fence = marker
            fenceLength = length
            fenceQuoteDepth = quoteDepth
            describeFence?.let { describe ->
                append(describe(body.substring(length)))
                if (newline >= 0) append('\n')
            }
        } else if (!complete && (body.isEmpty() || marker != null && length == body.length ||
                pendingListMarker.matches(body))
        ) {
            // A later token can complete a fence or list marker on this line.
        } else {
            append(line)
            if (newline >= 0) append('\n')
        }
        if (newline < 0) break
        start = newline + 1
    }
}
