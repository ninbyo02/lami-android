package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.tts.SUPERTONIC_LIVE_CPU_MAX_CODE_POINTS
import io.github.ninbyo02.lami.tts.LivePcmSentencePauses
import io.github.ninbyo02.lami.tts.QWEN_STREAMING_EARLY_SENTENCE_LIMIT
import io.github.ninbyo02.lami.tts.QwenRealtimePhrasePolicy
import io.github.ninbyo02.lami.tts.completePlainMathPrefix

/** Queues confirmed speech from a partial reply and emits the remainder once it completes. */
internal class LiveConversationSpeechChunks(
    private val maxEarlySentences: Int = 1,
    private val allowOpeningClause: Boolean = false,
    private val realtimeQwenPhrases: Boolean = false,
    private val streamConfirmedSentences: Boolean = false,
) {
    init {
        require(maxEarlySentences in 1..QWEN_STREAMING_EARLY_SENTENCE_LIMIT)
    }

    private var consumedPrefix = ""
    private var finished = false
    private var earlySentences = 0
    val sentenceProgress = LivePcmSentencePauses(trackSynthesisPace = streamConfirmedSentences)
    private val delivered = mutableListOf<String>()
    val deliveredParts: List<String> get() = delivered
    val hasQueuedSpeech: Boolean get() = earlySentences > 0

    fun onPartial(fullText: String, speak: (String) -> Unit) {
        if (finished || earlyLimitReached()) return
        val text = fullText.trimStart()
        if (!text.startsWith(consumedPrefix)) return
        val pending = text.substring(consumedPrefix.length)
        if (realtimeQwenPhrases && MARKUP.containsMatchIn(pending)) return
        val chunks = if (realtimeQwenPhrases) {
            val ready = QwenRealtimePhrasePolicy.split(completePlainMathPrefix(pending), final = false)
            StreamingTtsTextChunks(ready, consumedPrefix.length + ready.sumOf(String::length))
        } else splitStreamingTtsText(
            text,
            consumedLength = consumedPrefix.length,
            confirmedJapaneseSentencesOnly = true,
        )
        val earlyChunks = chunks.texts.ifEmpty { earlyClause(pending)?.let(::listOf).orEmpty() }
        var offset = consumedPrefix.length
        for (chunk in earlyChunks) {
            // Code, links, list markers and quotations can change the reading once closed.
            if (MARKUP.containsMatchIn(chunk)) return
            offset += chunk.length
            val speech = sanitizeAssistantTextForTts(chunk)
            if (speech.isNotBlank()) {
                consumedPrefix = text.substring(0, offset)
                earlySentences++
                deliver(speech, speak)
                if (finished || earlyLimitReached()) return
            }
        }
    }

    private fun earlyLimitReached(): Boolean = !streamConfirmedSentences && earlySentences == maxEarlySentences

    private fun earlyClause(pending: String): String? {
        if (!allowOpeningClause || MARKUP.containsMatchIn(pending)) return null
        if (!hasQueuedSpeech) return OPENING_CLAUSE.find(pending)?.value
        val limit = sentenceProgress.nextClauseLimit() ?: return null
        // A partial continuation may end at a natural pause in plain Japanese. Other text waits for its sentence.
        return CONTINUATION_CLAUSE.find(pending)?.value?.takeIf { it.length - 1 <= limit }
    }

    fun finish(fullText: String, speak: (String) -> Unit) {
        finish(fullText, onRevisedPrefix = {}, speak = speak)
    }

    fun finish(fullText: String, onRevisedPrefix: () -> Unit, speak: (String) -> Unit) {
        if (finished) return
        finished = true
        val text = fullText.trimStart()
        if (!hasQueuedSpeech || text.startsWith(consumedPrefix)) {
            val suffix = if (hasQueuedSpeech) text.substring(consumedPrefix.length) else text
            sanitizeAssistantTextForTts(suffix).takeIf(String::isNotBlank)?.let { deliver(it, speak) }
            return
        }
        val normalized = sanitizeAssistantTextForTts(text)
        val normalizedPrefix = sanitizeAssistantTextForTts(consumedPrefix)
        if (normalized.startsWith(normalizedPrefix)) {
            normalized.substring(normalizedPrefix.length).trim().takeIf(String::isNotBlank)?.let { deliver(it, speak) }
        } else {
            onRevisedPrefix()
        }
    }

    private fun deliver(text: String, speak: (String) -> Unit) {
        delivered += text
        speak(text)
    }

    private companion object {
        const val JAPANESE_LETTERS = """\p{sc=Han}\p{sc=Hiragana}\p{sc=Katakana}ー々"""
        val OPENING_CLAUSE = Regex(
            "^[$JAPANESE_LETTERS]{6,${SUPERTONIC_LIVE_CPU_MAX_CODE_POINTS - 1}}、(?=[$JAPANESE_LETTERS])",
        )
        val CONTINUATION_CLAUSE = Regex(
            "^[$JAPANESE_LETTERS]{${LivePcmSentencePauses.MIN_CONTINUATION_CODE_POINTS}," +
                "${LivePcmSentencePauses.MAX_CONTINUATION_CODE_POINTS}}、(?=[$JAPANESE_LETTERS])",
        )
        val MARKUP = Regex(
            """[`*_~\x24\[\]<>{}#|\\()（）【】「」『』"“”∝∵∴]|(?i:[a-z][a-z0-9+.-]*://|www\.|mailto:)|(?m)^\s*(?:[-+•]|[0-9]+\.)\s""",
        )
    }
}
