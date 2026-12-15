package io.github.ninbyo02.lami.tts

/** Format complete inline spans before speech chunking, holding only an unfinished span. */
internal object SpeechInlineCode {
    private data class Span(val start: Int, val content: Int, val close: Int, val end: Int)

    fun render(text: String, final: Boolean, preserveIsoDates: Boolean = true, keepIsoDelimiters: Boolean = false,
        keepShortDelimiters: Boolean = false): String = buildString {
        var cursor = 0
        while (cursor < text.length) {
            val start = nextOpening(text, cursor)
            if (start < 0) { append(text, cursor, text.length); break }
            append(text, cursor, start)
            val span = spanAt(text, start)
            if (span == null || !final && span.end == text.length) {
                if (final) append(text, start, text.length)
                break
            }
            val code = text.substring(span.content, span.close).trim()
            val math = readInlineMathForJapaneseSpeech(code)
            // Keep ISO tokens on the existing context-sensitive date-reading path.
            if (math != null) append(math)
            else if (keepShortDelimiters && code.length <= 20 && '\n' !in code &&
                text.codePointCount(span.start, span.end) <= 32) append(text, span.start, span.end)
            else if (preserveIsoDates && SpeechIsoDateTime.matchesToken(code)) {
                if (keepIsoDelimiters) append(text, span.start, span.end) else append(code)
            }
            else append(SpeechTextBuilder.convertInlineCode(code))
            cursor = span.end
        }
    }

    fun protectedRanges(text: String): List<IntRange> = buildList {
        var cursor = 0
        while (cursor < text.length) {
            val start = nextOpening(text, cursor)
            if (start < 0) break
            val span = spanAt(text, start) ?: break
            add(span.start until span.end)
            cursor = span.end
        }
    }

    private fun nextOpening(text: String, from: Int): Int {
        var cursor = from
        while (cursor < text.length) {
            val start = text.indexOf('`', cursor)
            if (start < 0) return -1
            var slashes = 0
            var before = start - 1
            while (before >= 0 && text[before--] == '\\') slashes++
            val run = tickRun(text, start)
            if (slashes % 2 == 0 && run <= 2) return start
            cursor = start + run
        }
        return -1
    }

    private fun spanAt(text: String, start: Int): Span? {
        val count = tickRun(text, start)
        var cursor = start + count
        while (cursor < text.length) {
            val close = text.indexOf('`', cursor)
            if (close < 0) return null
            val run = tickRun(text, close)
            if (run == count) return Span(start, start + count, close, close + count)
            cursor = close + run
        }
        return null
    }

    private fun tickRun(text: String, start: Int): Int {
        var end = start
        while (end < text.length && text[end] == '`') end++
        return end - start
    }
}
