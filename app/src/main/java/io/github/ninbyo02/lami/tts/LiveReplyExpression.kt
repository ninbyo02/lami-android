package io.github.ninbyo02.lami.tts

internal enum class LiveReplyExpression { BRIGHT, GENTLE }

/** One cue belongs to a single spoken sentence, even when successive sentences have the same expression. */
internal class LiveReplyExpressionCue(val expression: LiveReplyExpression)

// Match direct, conventional openings. A quotation or an ordinary explanation starts in the usual pose.
private val BRIGHT_OPENING = Regex("^(?:(?:それは|本当に)[、,，\\s]*)?(?:[よ良]かった(?:ですね|です)|おめでとう(?:ございます)?)(?=$|[。.!！、,，\\s])")
private val GENTLE_OPENING = Regex("^(?:(?:それは|どうか)[、,，\\s]*)?(?:無理(?:は|を)?しないで(?:ください)?(?:ね)?|大変(?:でしたね|だったね|ですね)|お大事に(?:してください)?)(?=$|[。.!！、,，\\s])")

internal fun liveReplyExpressionCue(sentenceOpening: String): LiveReplyExpressionCue? {
    val text = sentenceOpening.trimStart()
    val expression = when {
        BRIGHT_OPENING.containsMatchIn(text) -> LiveReplyExpression.BRIGHT
        GENTLE_OPENING.containsMatchIn(text) -> LiveReplyExpression.GENTLE
        else -> return null
    }
    return LiveReplyExpressionCue(expression)
}
