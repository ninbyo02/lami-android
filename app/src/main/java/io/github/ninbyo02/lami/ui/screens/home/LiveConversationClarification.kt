package io.github.ninbyo02.lami.ui.screens.home

import java.text.Normalizer

/** Qualify a clarification by its final wording and, for a named term, by the interrupted answer. */
internal fun isLiveReadingClarification(question: String, interruptedAnswer: String): Boolean {
    val text = Normalizer.normalize(question, Normalizer.Form.NFKC).trim()
        .trimEnd { it.isWhitespace() || it in "。.!?" }
        .filterNot(Char::isWhitespace)
    if (text.length !in 3..48) return false
    if (READING_CLARIFICATION.matches(text)) return true
    val statedTerm = READING_TERM_QUESTION.matchEntire(text)?.groupValues?.get(1) ?: return false
    val term = liveSpeechWords(statedTerm.removeSurrounding("「", "」").removeSurrounding("『", "』"))
    return term.length in 2..24 && term in liveSpeechWords(interruptedAnswer)
}

internal fun liveReadingClarificationPrompt(prompt: String): String =
    "$prompt\n\n直前の説明についての確認です。聞かれた点に一、二文で答えてください。元の説明はアプリが再開します。"

private const val MEANING_QUESTION = "(?:何|なに|どういう意味|どういうこと)(?:ですか|なの(?:ですか)?)?"
private val READING_CLARIFICATION = Regex(
    "(?:それ(?:って|は)|今の(?:は|って|[、,])|(?:その|今の)(?:用語|言葉)(?:は|って))$MEANING_QUESTION" +
        "|(?:その|今の(?:用語|言葉)の)意味(?:は(?:$MEANING_QUESTION)?|を教えて(?:ください)?)" +
        "|(?:その)?理由(?:は(?:何|なに)(?:ですか)?|は|(?:も|を)?(?:教えて|説明して)(?:ください)?)" +
        "|具体例(?:を)?(?:一つ|1つ|ひとつ)?(?:教えて|挙げて)(?:ください)?|(?:なぜ|どうして)(?:ですか)?",
)
private val READING_TERM_QUESTION = Regex(
    "(?:(?:今|さっき|先ほど)の)?(「[^「」]{2,24}」|『[^『』]{2,24}』|[^、,。.!?「」『』]{2,24}?)" +
        "(?:(?:って|とは|は)$MEANING_QUESTION|の意味(?:は|を教えて(?:ください)?))",
)
