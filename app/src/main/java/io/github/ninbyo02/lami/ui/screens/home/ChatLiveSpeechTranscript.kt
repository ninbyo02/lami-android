package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.infrared.correctLightingCommandHomophones
import io.github.ninbyo02.lami.infrared.correctAcFanCommandHomophones
import io.github.ninbyo02.lami.laya.LayaAsrHypothesis
import io.github.ninbyo02.lami.laya.LayaFinalSpeechReview

/** Partial hypotheses replace one another; they are never appended or shared with another capture. */
internal class ChatLiveSpeechTranscript(private val preferAddressedSpeech: Boolean = false) {
    private val segments = mutableListOf<String>()
    private var partial: String? = null
    private var published: String? = null
    private var singleSegmentEvidence: List<LayaAsrHypothesis> = emptyList()

    fun update(alternatives: List<String>?): String? {
        val text = firstText(alternatives) ?: return null
        partial = text
        return publish()
    }

    fun commit(alternatives: List<String>?, confidence: FloatArray? = null): String? {
        val text = firstText(alternatives) ?: return null
        segments += text
        singleSegmentEvidence = if (segments.size == 1) hypotheses(alternatives, confidence) else emptyList()
        partial = null
        return publish()
    }

    // Some on-device implementations emit all words in partials, followed by an empty final bundle.
    fun finish(alternatives: List<String>?): String? = (firstText(alternatives)?.let(::withoutBackgroundPrefix) ?: combined())
        ?.let { correctAcFanCommandHomophones(correctLightingCommandHomophones(it)) }

    /**
     * Review only complete hypotheses for one utterance. Segment alternatives cannot be
     * concatenated into N-best turns. Never promote a secondary candidate or a later partial.
     */
    fun requiresFinalClarification(alternatives: List<String>?, confidence: FloatArray? = null): Boolean {
        val primary = firstText(alternatives)
        val evidence = when {
            primary != null && (segments.isEmpty() || partial == null && segments.singleOrNull() == primary) &&
                withoutBackgroundPrefix(primary) == primary ->
                hypotheses(alternatives, confidence)
            primary != null -> emptyList()
            segments.size == 1 && partial == null -> singleSegmentEvidence
            else -> emptyList()
        }
        return LayaFinalSpeechReview.requiresClarification(evidence)
    }

    private fun hypotheses(alternatives: List<String>?, confidence: FloatArray?): List<LayaAsrHypothesis> =
        alternatives.orEmpty().asSequence().mapIndexedNotNull { index, raw ->
            val text = raw.trim()
            text.takeIf { it.isNotEmpty() }?.let {
                LayaAsrHypothesis(it, confidence?.getOrNull(index)?.takeIf { score -> score in 0f..1f })
            }
        }.take(LayaFinalSpeechReview.MAX_HYPOTHESES).toList()

    private fun combined(): String? {
        val parts = segments + listOfNotNull(partial)
        var start = 0
        if (preferAddressedSpeech) {
            var quoteDepth = 0
            for ((index, text) in parts.withIndex()) {
                if (quoteDepth == 0 && liveSpeechHasAddress(text)) {
                    start = index
                    break
                }
                quoteDepth = quoteDepthAfter(text, quoteDepth)
            }
        }
        return buildString {
            for (index in start until parts.size) {
                val text = parts[index]
                // Japanese punctuation already separates segments. Insert a space for unformatted text.
                if (isNotEmpty() && last() !in "。！？、" && text.first() !in "。！？、") append(' ')
                append(text)
            }
        }.takeIf(String::isNotBlank)
    }

    /** A full final result can repeat segments already committed before the user addressed LAMI. */
    private fun withoutBackgroundPrefix(final: String): String {
        if (!preferAddressedSpeech || liveSpeechHasAddress(final)) return final
        var remaining = final
        var quoteDepth = 0
        for (segment in segments) {
            if (quoteDepth == 0 && liveSpeechHasAddress(segment)) break
            val prefix = segment.trimEnd(::segmentSeparator)
            if (prefix.isEmpty() || !remaining.startsWith(prefix)) break
            remaining = remaining.drop(prefix.length).trimStart(::segmentSeparator)
            quoteDepth = quoteDepthAfter(segment, quoteDepth)
            if (quoteDepth == 0 && liveSpeechHasAddress(remaining)) return remaining
        }
        return final
    }

    private fun segmentSeparator(char: Char): Boolean = char.isWhitespace() || char in "、,。.!?！？"

    private fun quoteDepthAfter(text: String, initialDepth: Int): Int = text.fold(initialDepth) { depth, char ->
        when (char) {
            '「', '『', '“' -> depth + 1
            '」', '』', '”' -> (depth - 1).coerceAtLeast(0)
            else -> depth
        }
    }

    private fun publish(): String? {
        val text = combined()
        if (text == published) return null
        published = text
        return text
    }

    private fun firstText(alternatives: List<String>?): String? =
        alternatives?.firstNotNullOfOrNull { it.trim().takeIf(String::isNotEmpty) }
}
