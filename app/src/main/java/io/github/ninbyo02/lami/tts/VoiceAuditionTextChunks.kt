package io.github.ninbyo02.lami.tts

/** Keep clauses bounded even when the audition text contains no punctuation. */
internal object VoiceAuditionTextChunks {
    const val MAX_PIECE_CODE_POINTS = 80

    fun split(text: String): List<String> = split(text) { _, _ -> true }

    fun split(text: String, boundaryAllowed: (String, Int) -> Boolean): List<String> {
        val pieces = mutableListOf<String>()
        val current = StringBuilder()
        var currentCodePoints = 0
        var i = 0
        while (i < text.length) {
            val codePoint = text.codePointAt(i)
            val next = i + Character.charCount(codePoint)
            current.appendCodePoint(codePoint)
            currentCodePoints++
            val char = if (codePoint <= Char.MAX_VALUE.code) codePoint.toChar() else '\u0000'
            val decimal = char == '.' && i > 0 && i + 1 < text.length &&
                text[i - 1].isDigit() && text[i + 1].isDigit()
            val sentence = char in "。！？!?\n" || char == '.' && !decimal &&
                (next == text.length || text[next].isWhitespace())
            val softBoundary = char in "、，,;；" || char.isWhitespace()
            val target = if (pieces.isEmpty()) 24 else 80
            val hardBoundary = currentCodePoints >= MAX_PIECE_CODE_POINTS
            if ((sentence || softBoundary && currentCodePoints >= target || hardBoundary) && boundaryAllowed(text, next)) {
                // A nearby boundary keeps ordinary Latin words intact. A single
                // overlong word or unpunctuated Japanese span still needs a hard cut.
                val wordBoundary = if (hardBoundary && !sentence && !softBoundary) {
                    current.indexOfLast { it.isWhitespace() || it in "、，,;；" }
                        .takeIf { it > 0 }?.plus(1)
                        ?.takeIf { boundaryAllowed(text, next - current.length + it) }
                } else null
                val end = wordBoundary ?: current.length
                current.substring(0, end).trim().takeIf { it.isNotEmpty() }?.let(pieces::add)
                current.delete(0, end)
                currentCodePoints = current.codePointCount(0, current.length)
            }
            i = next
        }
        current.toString().trim().takeIf { it.isNotEmpty() }?.let(pieces::add)
        return pieces
    }
}
