package io.github.ninbyo02.lami.skills.web

import io.github.ninbyo02.lami.tts.JapaneseMorphology
import java.text.Normalizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val REFERENCE_TOPIC = "(?:話|件|候補|もの|物|条件|商品|製品|施設)"
private val REFERENCE = Regex("^(?:(?:さっき|先ほど|先程|前回)(?:の$REFERENCE_TOPIC)?|前の$REFERENCE_TOPIC|その$REFERENCE_TOPIC|同じ条件|(?:それ|あれ)(?=$|[のはをについて、,\\s]))")
private val TOPIC_SEPARATOR = Regex("[。！？!?\\n]+|(?:だけど|けれども|ですが|ちなみに)[、,]")
private val CORRECTION = Regex("[\\p{L}\\p{N}・-]{1,30}(?:ではなく|じゃなく|でなく)[、,\\s]*")
private val PRIVATE_ADDRESS = Regex("(?i)https?://[^\\s、。]+|[\\w.+%-]+@[\\w.-]+\\.[a-z]{2,}|(?:電話番号|住所|パスワード|暗証番号)(?:は|[:：])[^、。\\n]*")
private val MODEL_NUMBER = Regex("(?i)[a-z0-9]+(?:[-_.][a-z0-9]+)+")
private val CONTENT_PARTS = setOf("名詞", "形容詞", "接頭詞")
private val NON_CONTENT_DETAILS = setOf("代名詞", "非自立", "特殊")
private val FILLER = setOf("私", "僕", "自分", "もの", "物", "こと", "事", "これ", "それ", "あれ", "ここ", "そこ", "話", "件",
    "検索", "インターネット", "ネット", "ウェブ", "ラミィ", "お願い", "希望", "情報", "次", "今回", "先ほど",
    "please", "could", "would", "can", "you", "me", "a", "an", "the", "about", "for", "in", "find", "search", "look", "up")

/** Derive a compact query from content words. Earlier talk resolves a reference, not a new search. */
internal suspend fun inferWebSearchRequest(subject: String, previousTopic: String? = null): WebSearchRequest =
    withContext(Dispatchers.Default) {
        val current = subject.trim()
        val reference = REFERENCE.find(current)
        val dependent = current.isBlank() || reference != null
        val topic = if (dependent) previousTopic.orEmpty() else ""
        val addition = if (reference != null) current.removeRange(reference.range).trimStart(' ', '、', 'の', 'を', 'は', 'に') else current
        val inherited = searchKeywords(topic)
        val additional = searchKeywords(addition)
        val terms = if (dependent && inherited.isEmpty()) emptyList() else inherited + additional
        WebSearchRequest(
            query = cleanWebSearchText(terms.distinct().take(14).joinToString(" "), 240),
            requiresApproval = dependent || webSearchLooksSensitive(current),
        )
    }

private fun searchKeywords(raw: String): List<String> {
    if (raw.isBlank()) return emptyList()
    val text = Normalizer.normalize(raw.take(1_800), Normalizer.Form.NFKC)
        .replace(PRIVATE_ADDRESS, " ").replace(CORRECTION, " ").trim()
    val clause = TOPIC_SEPARATOR.split(text).lastOrNull { it.any(Char::isLetterOrDigit) }.orEmpty()
    if (clause.isBlank()) return emptyList()
    val tokens = JapaneseMorphology.tokenize(clause)
    val modelNumbers = MODEL_NUMBER.findAll(clause).toList()
    val words = mutableListOf<String>()
    var end = -1
    for (token in tokens) {
        val surface = token.surface
        if (token.position < end) continue
        val modelNumber = modelNumbers.firstOrNull { it.range.first == token.position }
        if (modelNumber != null) {
            words += modelNumber.value
            end = modelNumber.range.last + 1
            continue
        }
        val part = token.partOfSpeechLevel1
        val detail = token.partOfSpeechLevel2
        if (part !in CONTENT_PARTS || detail in NON_CONTENT_DETAILS || surface.lowercase() in FILLER ||
            !surface.any(Char::isLetterOrDigit)) continue
        val word = if (part == "形容詞") token.baseForm.takeUnless { it == "*" } ?: surface else surface
        if (words.isNotEmpty() && end == token.position && part != "形容詞") {
            words[words.lastIndex] += word
        } else words += word
        end = token.position + surface.length
    }
    val intent = when {
        Regex("買え|購入|販売").containsMatchIn(clause) -> "販売"
        Regex("開い|開く|何時から").containsMatchIn(clause) -> if (clause.contains("図書館")) "開館時間" else "営業時間"
        Regex("消して|消す").containsMatchIn(clause) -> "消し方"
        else -> null
    }
    return words + listOfNotNull(intent)
}
