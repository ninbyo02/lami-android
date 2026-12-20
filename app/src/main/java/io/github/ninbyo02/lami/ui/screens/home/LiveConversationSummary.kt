package io.github.ninbyo02.lami.ui.screens.home

import java.text.Normalizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Extracts older conversation notes without acquiring an inference engine or sending another request. */
internal class LiveConversationSummary {
    class Exchange(
        val title: String,
        val request: String,
        val reply: String,
        val notes: List<LiveConversationNote>,
        val at: Long,
    )

    data class Topic(
        val title: String,
        val userExcerpt: String,
        val replyExcerpt: String,
        val notes: List<LiveConversationNote>,
        val at: Long,
    )

    private val pending = ArrayDeque<Exchange>()
    private val topics = linkedMapOf<String, Topic>()
    val size: Int get() = topics.size

    fun enqueue(exchange: Exchange) {
        pending.addLast(exchange)
        if (pending.size > MAX_PENDING) pending.removeFirst()
    }

    fun isDue(now: Long): Boolean = pending.size >= BATCH_SIZE ||
        pending.firstOrNull()?.let { now - it.at >= MAX_WAIT_MS } == true

    // The caller owns this state on Main. Only the immutable batch goes to the worker.
    suspend fun compact(now: Long) {
        if (!isDue(now)) return
        val batch = pending.toList()
        val summaries = withContext(Dispatchers.Default) { batch.map(::summarize) }
        for ((exchange, topic) in batch.zip(summaries)) {
            // Forgetting the session or correcting an archived fact can revoke an in-flight exchange.
            if (!pending.remove(exchange)) continue
            val key = liveTopicKey(topic.title)
            if (key.isEmpty() || topic.userExcerpt.isBlank()) continue
            topics.remove(key)
            topics[key] = topic
            if (topics.size > MAX_TOPICS) {
                val oldest = topics.entries.firstOrNull { it.value.notes.isEmpty() }?.key ?: topics.keys.first()
                topics.remove(oldest)
            }
        }
    }

    fun matching(subject: String): List<Topic> = matchingLiveTopics(subject, topics.values.toList(), Topic::title)

    fun relevant(request: String, revised: Set<String>): List<Topic> {
        val eligible = topics.values.filterNot { topic -> topic.notes.any { it.topic in revised } }
            .let { if (EARLY_REFERENCE.containsMatchIn(request)) it else it.asReversed() }
        val words = summaryWords(request)
        val matches = eligible.map { it to wordScore("${it.title} ${it.userExcerpt}", words) }
            .filter { (_, score) -> score > 0 }
            .sortedByDescending { (_, score) -> score }
            .map { (topic, _) -> topic }
        return matches.ifEmpty { eligible }.take(2)
    }

    fun discardRevisedNotes(names: Set<String>) {
        pending.removeAll { exchange -> exchange.notes.any { it.topic in names } }
        topics.values.removeAll { topic -> topic.notes.any { it.topic in names } }
    }

    fun discardFuture(now: Long) {
        pending.removeAll { it.at > now }
        topics.values.removeAll { it.at > now }
    }

    fun clear() {
        pending.clear()
        topics.clear()
    }

    private companion object {
        const val BATCH_SIZE = 4
        const val MAX_WAIT_MS = 5 * 60_000L
        const val MAX_PENDING = 12
        const val MAX_TOPICS = 24
    }
}

private val SUMMARY_WORD = Regex("[\\p{sc=Han}\\p{sc=Katakana}ー]{2,}|[a-z0-9]{3,}")
private val SENTENCE_BOUNDARY = Regex("(?<=[。！？!?])\\s*|(?<=\\.)\\s+|[\\r\\n]+")
private val EARLY_REFERENCE = Regex("最初(?:に|の)|はじめ(?:に|の)|当初|会話の初め|\\b(?:first|initially)\\b", RegexOption.IGNORE_CASE)
private val ACKNOWLEDGMENT = Regex("(?:はい|ええ|そうですね|なるほど|分かりました|わかりました|承知しました|了解しました)[。！？.!?、,]*")
private val COMMON_WORDS = setOf("説明", "質問", "意味", "要約", "最初", "会話", "当初", "the", "what", "how", "about", "first", "initially")

private fun summarize(exchange: LiveConversationSummary.Exchange): LiveConversationSummary.Topic {
    val words = summaryWords(exchange.request)
    val userExcerpt = if (exchange.notes.isEmpty()) excerpt(exchange.request, words) else {
        exchange.notes.joinToString("。", transform = LiveConversationNote::text)
    }
    val replyExcerpt = if (isLiveConversationGuidanceEcho(exchange.reply)) "" else excerpt(exchange.reply, words)
    return LiveConversationSummary.Topic(exchange.title, userExcerpt, replyExcerpt, exchange.notes, exchange.at)
}

private fun summaryWords(text: String): Set<String> = SUMMARY_WORD.findAll(summaryText(text))
    .map { it.value }.filterNot { it in COMMON_WORDS }.toSet()

private fun wordScore(text: String, words: Set<String>): Int {
    val normalized = summaryText(text)
    return words.filter(normalized::contains).sumOf(String::length)
}

private fun excerpt(text: String, words: Set<String>): String = SENTENCE_BOUNDARY.splitToSequence(text)
    .map(String::trim).filter { it.isNotEmpty() && !ACKNOWLEDGMENT.matches(it) }
    .maxByOrNull { wordScore(it, words) }.orEmpty()

private fun summaryText(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase()
