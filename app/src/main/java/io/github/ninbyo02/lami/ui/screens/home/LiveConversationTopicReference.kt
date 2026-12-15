package io.github.ninbyo02.lami.ui.screens.home

import java.text.Normalizer

internal data class LiveConversationTopicReference(val subject: String, val followUp: String)

private val TOPIC_RETURN = Regex(
    "^(?:(?:さっき|先ほど|先程|前回|前)の)?([^、,。?!？「」『』\\n]{1,60}?)の(?:話題?|件|検索)(?:に|へ)" +
        "戻(?:って(?:ください|下さい)?|りたい(?:です)?|りましょう)[、,。\\s]*(.*)$",
)
private const val NAMED_DISCUSSION = "(?:(?:さっき|先ほど|前)の)?([^、,。?!？「」『』\\n]{2,36}?)の(?:話題?|件)"
private val TOPIC_STATEMENT = Regex("^$NAMED_DISCUSSION[、,\\s]+(.+)$")
private val TOPIC_REVIEW = Regex(
    "^$NAMED_DISCUSSION(?:は)?[、,\\s]*" +
        "(?:どこまで(?:決ま(?:った|りました)|決め(?:た|ました))(?:の|んですか|ですか|か)?|" +
        "(?:いま|今)?決ま(?:った|っている)こと(?:と(?:保留|未定)(?:事項)?)?(?:を)?(?:教えて|まとめて)(?:ください)?)[?？]?$",
)
private val TOPIC_PARTICLES = Regex("(?:について|に関する|に関して)|[のではをと、,・\\s]+")
private val TOPIC_SEARCH = Regex("(?:(?:もう一度|改めて|同じ条件で)[、,\\s]*)?(?:(?:ウェブ|ネット|インターネット|Web)で)?" +
    "(?:検索して|探して|探し直して|調べて)(?:ください|下さい|ほしい|お願い(?:します)?)?", RegexOption.IGNORE_CASE)

/** Select a remembered topic only when the utterance explicitly asks to return to it. */
internal fun liveConversationTopicReference(text: String): LiveConversationTopicReference? =
    TOPIC_RETURN.matchEntire(text)?.let { LiveConversationTopicReference(it.groupValues[1].trim(), it.groupValues[2].trim()) }

internal fun liveConversationTopicStatement(text: String): LiveConversationTopicReference? =
    TOPIC_STATEMENT.matchEntire(text)?.let { LiveConversationTopicReference(it.groupValues[1].trim(), it.groupValues[2].trim()) }

internal fun liveConversationTopicReview(text: String): String? =
    TOPIC_REVIEW.matchEntire(text)?.groupValues?.get(1)?.trim()

internal fun isLiveTopicSearchRequest(text: String): Boolean = TOPIC_SEARCH.matches(text)

internal fun liveTopicKey(text: String): String = topicWords(text).joinToString("")

/** Prefer an exact subject, and leave tied partial matches for the user to disambiguate. */
internal fun <T> matchingLiveTopics(subject: String, candidates: List<T>, name: (T) -> String): List<T> {
    val parts = topicWords(subject)
    if (parts.isEmpty()) return emptyList()
    val exact = candidates.filter { liveTopicKey(name(it)) == parts.joinToString("") }
    return exact.ifEmpty {
        candidates.filter { candidate -> liveTopicKey(name(candidate)).let { key -> parts.all(key::contains) } }
    }
}

private fun topicWords(text: String): List<String> = TOPIC_PARTICLES.split(Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase())
    .map { word -> word.filter(Char::isLetterOrDigit) }.filter(String::isNotEmpty)
