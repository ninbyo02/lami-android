package io.github.ninbyo02.lami.ui.screens.home

/** Compact notes for an explicitly named topic, held for the current live conversation. */
internal class LiveConversationTopicNotes {
    data class Changes(val title: String, val notes: List<LiveConversationNote>)

    data class Update(val topics: List<Changes>, val unscoped: List<LiveConversationNote>) {
        val recentNotes: List<LiveConversationNote>
            get() = unscoped + topics.flatMap { topic ->
                topic.notes.map { it.copy(topic = "${topic.title}の${it.topic}") }
            }
    }

    data class Topic(val title: String, val notes: List<LiveConversationNote>, val updatedAt: Long)

    private val topics = linkedMapOf<String, Topic>()

    fun matching(subject: String): List<Topic> = matchingLiveTopics(subject, topics.values.toList(), Topic::title)

    fun latest(): Topic? = topics.values.lastOrNull()

    fun prepare(
        words: String,
        ordinary: List<LiveConversationNote>,
        named: LiveConversationTopicReference?,
        previous: Changes?,
    ): Update {
        if (named != null) {
            val title = topics[liveTopicKey(named.subject)]?.title ?: named.subject
            val changes = scopedChanges(title, named.followUp, previous?.takeIf { it.title == title })
            return Update(listOf(changes), emptyList())
        }
        val qualified = ordinary.mapNotNull { note -> splitTitle(note)?.let { it to note } }
        if (qualified.isNotEmpty()) {
            val unscoped = ordinary - qualified.map { it.second }.toSet()
            val grouped = qualified.map { it.first }.groupBy { liveTopicKey(it.title) }
            val adjacentFields = unscoped.filter { grouped.size == 1 && TOPIC_FIELD.matches(it.topic) }
            val changes = grouped.map { (key, items) ->
                val title = topics[key]?.title ?: items.first().title
                Changes(title, items.flatMap { it.notes } + adjacentFields)
            }
            return Update(changes, unscoped - adjacentFields.toSet())
        }
        if (previous != null) {
            val changes = scopedChanges(previous.title, words, previous)
            val knownFields = topics[liveTopicKey(previous.title)]?.notes.orEmpty().map { it.topic }
            val continued = changes.notes.filter { TOPIC_FIELD.matches(it.topic) || it.topic in knownFields }
            if (continued.isNotEmpty()) {
                val names = continued.mapTo(mutableSetOf()) { it.topic }
                return Update(listOf(changes.copy(notes = continued)), ordinary.filterNot { it.topic in names })
            }
        }
        return Update(emptyList(), ordinary)
    }

    fun projected(changes: Changes): Topic? {
        val saved = topics[liveTopicKey(changes.title)] ?: return null
        return saved.copy(notes = mergeFields(saved.notes, changes.notes))
    }

    fun commit(changes: List<Changes>, now: Long) {
        for (change in changes) {
            if (change.notes.isEmpty()) continue
            val key = liveTopicKey(change.title)
            val old = topics.remove(key)
            topics[key] = Topic(change.title, mergeFields(old?.notes.orEmpty(), change.notes), now)
            if (topics.size > MAX_TOPICS) topics.remove(topics.keys.first())
        }
    }

    fun expire(now: Long) {
        topics.values.removeAll { now < it.updatedAt }
    }

    fun clear() = topics.clear()

    private fun scopedChanges(title: String, words: String, previous: Changes?): Changes {
        val saved = topics[liveTopicKey(title)]?.notes.orEmpty()
        val notes = liveConversationNoteUpdates(
            words, saved, previous?.notes?.singleOrNull(), allowShortChange = true, allowDateChange = true,
        ).map { it.copy(topic = it.topic.removePrefix("${title}の")) }
        return Changes(title, notes)
    }

    private fun splitTitle(note: LiveConversationNote): Changes? {
        val (title, field) = QUALIFIED_FIELD.matchEntire(note.topic)?.destructured ?: return null
        if (RELATIVE_TITLE.matches(title)) return null
        return Changes(title, listOf(note.copy(topic = field)))
    }

    private fun mergeFields(old: List<LiveConversationNote>, updates: List<LiveConversationNote>): List<LiveConversationNote> {
        val byName = old.associateByTo(linkedMapOf(), LiveConversationNote::topic)
        for (note in updates) {
            byName.remove(note.topic)
            byName[note.topic] = note
        }
        return byName.values.toList().takeLast(MAX_FIELDS)
    }

    private companion object {
        const val MAX_TOPICS = 12
        const val MAX_FIELDS = 8
        const val FIELD = "(?:日程|実施日|日時|目的地|行き先|会場|集合場所|行程|宿泊先|交通手段|予算|上限|人数|締め?切り?|期限|条件|" +
            "(?:(?:行き|帰り|往路|復路|出発|到着|集合|開始|終了|帰宅)(?:の)?)?(?:時間|時刻))"
        val TOPIC_FIELD = Regex(FIELD)
        val QUALIFIED_FIELD = Regex("([\\p{L}\\p{N}・]{2,36}?)の($FIELD)")
        val RELATIVE_TITLE = Regex("行き|帰り|往路|復路|出発|到着|集合|開始|終了|帰宅|当日|前日|翌日")
    }
}
