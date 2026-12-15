package io.github.ninbyo02.lami.tts

/** Keep clauses bounded even when the audition text contains no punctuation. */
internal object VoiceAuditionTextChunks {
    const val MAX_PIECE_CODE_POINTS = 80

    private data class Span(val start: Int, val end: Int, val extraLength: Int) {
        fun splits(boundary: Int) = start < boundary && boundary < end
    }

    fun split(text: String): List<String> = split(text) { _, _ -> true }

    fun split(
        text: String,
        places: List<LamiPostalPronunciation.Place> = emptyList(),
        contextual: List<LamiContextualPronunciation.Reading> = emptyList(),
        maxPieceCodePoints: Int = MAX_PIECE_CODE_POINTS,
        boundaryAllowed: (String, Int) -> Boolean,
    ): List<String> {
        val pieces = mutableListOf<String>()
        val current = StringBuilder()
        var currentCodePoints = 0
        var i = 0
        val spans = mutableListOf<Span>()
        val candidates = places.map { Span(it.start, it.end, it.extraLength) } +
            contextual.map { Span(it.context.first, it.context.last + 1, it.extraLength) }
        for (span in candidates.sortedBy { it.start }) {
            val previous = spans.lastOrNull()
            if (previous != null && span.start < previous.end) {
                spans[spans.lastIndex] = Span(previous.start, maxOf(previous.end, span.end), previous.extraLength + span.extraLength)
            } else spans += span
        }
        val spanStarts = spans.associateBy { it.start }
        while (i < text.length) {
            val codePoint = text.codePointAt(i)
            var next = i + Character.charCount(codePoint)
            while (next < text.length && isCombiningMark(text.codePointAt(next))) {
                next += Character.charCount(text.codePointAt(next))
            }
            val points = text.codePointCount(i, next)
            val span = spanStarts[i]
            val cost = if (span == null) points else text.codePointCount(span.start, span.end) + span.extraLength
            if (current.isNotEmpty() && currentCodePoints + cost > maxPieceCodePoints &&
                (span != null || points > 1 && boundaryAllowed(text, i))) {
                current.toString().trim().takeIf(String::isNotEmpty)?.let(pieces::add)
                current.clear()
                currentCodePoints = 0
            }
            current.append(text, i, next)
            currentCodePoints += points + (span?.extraLength ?: 0)
            val char = if (codePoint <= Char.MAX_VALUE.code) codePoint.toChar() else '\u0000'
            val decimal = char == '.' && i > 0 && i + 1 < text.length &&
                text[i - 1].isDigit() && text[i + 1].isDigit()
            val sentence = char in "。！？!?\n" || char == '.' && !decimal &&
                (next == text.length || text[next].isWhitespace())
            val softBoundary = char in "、，,;；" || char.isWhitespace()
            val target = if (pieces.isEmpty()) minOf(24, maxPieceCodePoints) else maxPieceCodePoints
            val hardBoundary = currentCodePoints >= maxPieceCodePoints
            if ((sentence || softBoundary && currentCodePoints >= target || hardBoundary) &&
                spans.none { it.splits(next) } && boundaryAllowed(text, next)) {
                // A nearby boundary keeps ordinary Latin words intact. A single
                // overlong word or unpunctuated Japanese span still needs a hard cut.
                val wordBoundary = if (hardBoundary && !sentence && !softBoundary) {
                    current.indexOfLast { it.isWhitespace() || it in "、，,;；" }
                        .takeIf { it > 0 }?.plus(1)
                        ?.takeIf { offset ->
                            val boundary = next - current.length + offset
                            spans.none { it.splits(boundary) } && boundaryAllowed(text, boundary)
                        }
                } else null
                val end = wordBoundary ?: current.length
                current.substring(0, end).trim().takeIf { it.isNotEmpty() }?.let(pieces::add)
                current.delete(0, end)
                currentCodePoints = current.codePointCount(0, current.length) +
                    spans.sumOf { if (it.start in next - current.length until next) it.extraLength else 0 }
            }
            i = next
        }
        current.toString().trim().takeIf { it.isNotEmpty() }?.let(pieces::add)
        return pieces
    }

    private fun isCombiningMark(point: Int): Boolean = when (Character.getType(point)) {
        Character.NON_SPACING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt(),
        Character.ENCLOSING_MARK.toInt() -> true
        else -> false
    }
}
