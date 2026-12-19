package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.skills.web.webSearchRoutingText
import io.github.ninbyo02.lami.tts.withoutWebSearchSources
import java.text.Normalizer

internal data class LiveMemoryScope(val chatId: Int, val sessionId: Long, val model: String)
internal class LiveMemoryTurn(val context: String)
internal data class LiveMemoryRequest(
    val turn: LiveMemoryTurn?,
    val frames: List<ChatLiveCameraFrame>,
    val search: LiveVisualSearchSeed? = null,
    val clarification: String? = null,
    val topicReviewReply: String? = null,
)

/** Main-thread confined, session-only, bounded reference notes. The router always receives the user's words. */
internal class LiveConversationMemory(private val clock: () -> Long) {
    private enum class Kind { CHAT, SEARCH, REMOTE }
    private class Entry(
        val token: LiveMemoryTurn, val request: String, var kind: Kind, val at: Long,
        var frames: List<ChatLiveCameraFrame>, val resumes: LiveMemoryTurn? = null,
        var noteUpdates: List<LiveConversationNote> = emptyList(),
        var topicUpdates: List<LiveConversationTopicNotes.Changes> = emptyList(),
        val searchId: Long? = null,
    ) { var reply: String? = null }
    private data class Search(
        val id: Long, val seed: LiveVisualSearchSeed, val frames: List<ChatLiveCameraFrame>, val at: Long,
    ) {
        val title get() = seed.observation?.category ?: seed.textSubject?.takeIf(String::isNotBlank) ?: seed.question
    }
    private data class Discussion(val title: String, val request: String, val reply: String, val noteTopics: Set<String>, val at: Long)
    private data class ConfirmedNote(val note: LiveConversationNote, val at: Long)
    private var scope: LiveMemoryScope? = null
    private var active: Entry? = null
    private var deferredSearch: Entry? = null
    private var suspended: Entry? = null
    private val recent = ArrayDeque<Entry>()
    private val notes = linkedMapOf<String, ConfirmedNote>()
    private val searchTopics = linkedMapOf<Long, Search>()
    private val discussions = linkedMapOf<String, Discussion>()
    private val topicNotes = LiveConversationTopicNotes()
    private val olderConversation = LiveConversationSummary()
    private var search: Search? = null
    private var searchFocused = false
    private var nextSearchId = 0L

    /** Use the current notes without taking ownership of a turn. The accepted input is checked again. */
    fun previewChatContext(scope: LiveMemoryScope, request: String): String = if (this.scope == scope) {
        context(emptyList(), includeNotes = true, resuming = false, summaryRequest = request)
    } else ""

    fun prepare(
        scope: LiveMemoryScope,
        text: String,
        frames: List<ChatLiveCameraFrame>,
        allowImages: Boolean = true,
        textSearchSubject: String? = null,
    ): LiveMemoryRequest {
        if (this.scope != scope) { clear(); this.scope = scope }
        expire()
        if (!allowImages) discardImages()
        val words = memoryWords(text)
        if (FORGET.matches(words)) {
            clear()
            return LiveMemoryRequest(null, frames, clarification = "このライブ会話の引き継ぎ情報を消しました。")
        }
        liveConversationTopicReview(words)?.let { subject ->
            active = null
            val matches = topicNotes.matching(subject)
            val reply = when (matches.size) {
                0 -> summarizedTopicReview(subject)
                1 -> matches.single().notes.sortedBy { it.pending }.joinToString("") { it.spokenSummary() }
                else -> topicChoices(matches.map { it.title })
            }
            return LiveMemoryRequest(null, emptyList(), topicReviewReply = reply)
        }
        val reference = liveConversationTopicReference(words)
        val namedSearch = if (reference == null) null else {
            val candidates = (searchTopics.values + listOfNotNull(search)).associateBy { it.id }.values.toList()
            val matches = matchingLiveTopics(reference.subject, candidates, Search::title)
            if (matches.size > 1) return clarification(frames, topicChoices(matches.map { it.title }))
            matches.singleOrNull()
        }
        val namedNotes = if (reference == null || namedSearch != null) null else {
            val matches = topicNotes.matching(reference.subject)
            if (matches.size > 1) return clarification(frames, topicChoices(matches.map { it.title }))
            matches.singleOrNull()
        }
        val discussion = if (reference == null || namedSearch != null || namedNotes != null) null else {
            val matches = matchingLiveTopics(reference.subject, discussions.values.toList(), Discussion::title)
            if (matches.size > 1) return clarification(frames, topicChoices(matches.map { it.title }))
            matches.singleOrNull()
        }
        val summarizedTopic = if (reference == null || namedSearch != null || namedNotes != null || discussion != null) null else {
            val matches = olderConversation.matching(reference.subject)
            if (matches.size > 1) return clarification(frames, topicChoices(matches.map { it.title }))
            matches.singleOrNull() ?: return clarification(frames, "「${short(reference.subject, 45)}」の話題が残っていません。対象をもう一度教えてください。")
        }
        val explicitSearch = if (reference == null) SEARCH_REFERENCE.find(words) else null
        val followUp = reference?.followUp ?: explicitSearch?.let { words.drop(it.value.length).trimStart(' ', '、', ',') } ?: words
        val updates = liveSearchConditionUpdates(followUp)
        val continueAny = reference == null && CONTINUE.matches(words)
        val continueSearch = SEARCH_CONTINUE.matches(followUp)
        val cheaper = CHEAPER.matches(followUp)
        val namedLookup = namedSearch != null && (updates != null || cheaper || continueSearch || isLiveTopicSearchRequest(followUp))
        val referencedSearch = if (reference != null) namedLookup else explicitSearch != null || cheaper ||
            continueSearch && (searchFocused || Regex("検索|候補|同じ条件").containsMatchIn(followUp))
        var seed: LiveVisualSearchSeed? = null
        var selectedFrames = frames
        var resumes: LiveMemoryTurn? = null
        var reusedSearch: Search? = null
        val previous = suspended ?: recent.lastOrNull()
        if (continueAny && previous?.kind == Kind.REMOTE) {
            return clarification(frames, "家電操作を続ける場合は、機器名と操作をもう一度指定してください。記憶した依頼だけでは再送していません。")
        }
        val searchAllowed = webSearchRoutingText(text) != null
        val continuePreviousSearch = reference == null &&
            (updates != null && searchFocused || continueAny && suspended?.kind == Kind.SEARCH)
        if (searchAllowed && (referencedSearch || continuePreviousSearch)) {
            val saved = namedSearch ?: search ?: return clarification(frames, "前の検索対象が残っていません。探したいものをもう一度指定してください。")
            if (saved.seed.usesImage && saved.frames.isEmpty()) return clarification(frames, "前の検索画像を引き継げませんでした。対象を映して、もう一度検索を依頼してください。")
            // An explicit reference still needs a complete supported filter or a bounded continuation.
            if (namedLookup || updates != null || continueSearch || continueAny || cheaper) {
                val nextUpdates = updates ?: if (cheaper) listOf(
                    LiveSearchCondition(LiveSearchConditionKind.ORDER, "価格の安い順"),
                ) else emptyList()
                seed = saved.seed.copy(
                    question = if (namedLookup && !saved.seed.usesImage && saved.seed.previousTopic == null) saved.title else saved.seed.question,
                    conditions = mergeLiveSearchConditions(saved.seed.conditions, nextUpdates),
                    removedConditions = (saved.seed.removedConditions - nextUpdates.map { it.kind }.toSet()) +
                        nextUpdates.filter { it.text.isEmpty() }.map { it.kind },
                    followUp = short(if (namedLookup) followUp else text, 180),
                )
                selectedFrames = saved.frames
                reusedSearch = saved
                resumes = suspended?.takeIf { it.kind == Kind.SEARCH && it.searchId == saved.id }?.token
            } else return clarification(frames, "前の検索に追加する条件を指定してください。「予算は1万円まで」「同じ条件で別の候補を探して」のように言えます。")
        } else if (namedSearch != null) {
            if (textSearchSubject != null) {
                return clarification(frames, "「${short(namedSearch.title, 45)}」の検索で追加する条件を指定してください。")
            }
            selectedFrames = emptyList()
            search = namedSearch.copy(at = clock()).also(::compactSearch)
        } else if (discussion != null || namedNotes != null || summarizedTopic != null) {
            selectedFrames = emptyList()
        } else if (continueAny && suspended?.kind == Kind.CHAT) {
            val pending = checkNotNull(suspended)
            if (allowImages && pending.frames.isEmpty()) return clarification(frames, "中断した依頼の画像を引き継げませんでした。対象と依頼をもう一度指定してください。")
            selectedFrames = pending.frames
            resumes = pending.token
        }
        val newSearch = reference == null && (textSearchSubject != null || allowImages && liveVisualSearchRequested(text))
        val kind = if (searchAllowed && (seed != null || newSearch)) Kind.SEARCH else Kind.CHAT
        val previousTopic = previous?.takeIf { it.kind != Kind.REMOTE }?.request
        val priorTopic = previous?.topicUpdates?.singleOrNull()?.takeIf { suspended == null && !searchFocused }
        val ordinaryNotes = if (kind == Kind.CHAT) liveConversationNoteUpdates(
            words = words,
            saved = notes.values.map { it.note },
            previous = recent.lastOrNull()?.noteUpdates?.singleOrNull(),
            allowShortChange = priorTopic == null && previous?.kind == Kind.CHAT && suspended == null && !searchFocused,
        ) else emptyList()
        val topicUpdate = if (kind == Kind.CHAT && namedSearch == null) {
            val named = if (reference != null) reference.copy(subject = namedNotes?.title ?: reference.subject)
                else liveConversationTopicStatement(words)
            topicNotes.prepare(words, ordinaryNotes, named, priorTopic)
        } else null
        val noteUpdates = topicUpdate?.recentNotes ?: ordinaryNotes
        val updatedTopic = topicUpdate?.topics?.singleOrNull()?.let(topicNotes::projected)
        val context = when {
            namedSearch != null -> buildString { appendSearchContext(seed ?: namedSearch.seed, namedSearch.title) }
            updatedTopic != null -> topicNotesContext(updatedTopic)
            discussion != null -> discussionContext(discussion, noteUpdates)
            summarizedTopic != null -> summarizedTopicContext(summarizedTopic, noteUpdates)
            kind == Kind.SEARCH && seed == null -> {
                if (suspended?.kind == Kind.SEARCH) suspended = null
                recent.removeAll { it.kind == Kind.SEARCH }
                ""
            }
            else -> context(noteUpdates, includeNotes = kind == Kind.CHAT, resuming = resumes != null, summaryRequest = text)
        }
        searchFocused = kind == Kind.SEARCH || namedSearch != null || isStandaloneLiveGreeting(text) && searchFocused
        var searchId: Long? = null
        if (kind == Kind.SEARCH) {
            if (seed == null) seed = if (textSearchSubject == null) LiveVisualSearchSeed(short(text, 1_000)) else {
                val (subject, conditions) = initialLiveTextSearchSubject(textSearchSubject)
                LiveVisualSearchSeed(short(text, 1_000), conditions = conditions, textSubject = subject, previousTopic = previousTopic)
            }
            if (!seed.usesImage) selectedFrames = emptyList()
            searchId = reusedSearch?.id ?: existingTextSearchId(seed) ?: ++nextSearchId
            search = Search(searchId, seed, reusedSearch?.frames ?: retainedFrames(selectedFrames), clock())
        }
        val token = LiveMemoryTurn(context)
        active = Entry(token, short(text, 240), kind, clock(), emptyList(), resumes, noteUpdates,
            topicUpdate?.topics.orEmpty(), searchId)
        return LiveMemoryRequest(token, selectedFrames, seed)
    }

    private fun topicChoices(titles: List<String>): String =
        "似た話題が複数あります。${titles.take(3).joinToString("、") { "「${short(it, 40)}」" }}のどれですか？"

    private fun existingTextSearchId(seed: LiveVisualSearchSeed): Long? {
        val subject = seed.textSubject?.takeIf(String::isNotBlank) ?: return null
        val key = liveTopicKey(subject)
        return searchTopics.values.lastOrNull { !it.seed.usesImage && liveTopicKey(it.title) == key }?.id
    }

    private fun clarification(frames: List<ChatLiveCameraFrame>, reply: String) = LiveMemoryRequest(null, frames, clarification = reply)

    fun markRemote(token: LiveMemoryTurn?) {
        expire()
        val current = active?.takeIf { it.token === token } ?: return
        current.kind = Kind.REMOTE
        current.frames = emptyList()
        current.noteUpdates = emptyList()
        current.topicUpdates = emptyList()
        searchFocused = false
    }

    fun rememberSearch(token: LiveMemoryTurn?, seed: LiveVisualSearchSeed, frames: List<ChatLiveCameraFrame>) {
        expire()
        val current = active?.takeIf { it.token === token && it.kind == Kind.SEARCH }
            ?: deferredSearch?.takeIf { it.token === token } ?: return
        val ownedSearch = searchFor(current) ?: return
        val updated = ownedSearch.copy(
            seed = seed.copy(conditions = seed.conditions.toList(), removedConditions = seed.removedConditions.toSet()),
            frames = if (seed.usesImage) retainedFrames(frames) else emptyList(), at = clock(),
        )
        if (search?.id == updated.id) search = updated
        compactSearch(updated)
        if (current === active) {
            searchFocused = true
            if (suspended?.token === current.resumes) suspended = null
        }
    }

    fun deferSearch(token: LiveMemoryTurn?): Boolean {
        val entry = active?.takeIf { it.token === token } ?: return false
        val lookup = searchFor(entry)?.takeIf { !it.seed.usesImage || it.seed.observation != null } ?: return false
        compactSearch(lookup)
        deferredSearch = entry
        active = null
        return true
    }

    fun ownsDeferredSearch(token: LiveMemoryTurn?): Boolean = deferredSearch?.token?.let { it === token } == true

    fun resumeSearch(token: LiveMemoryTurn?): Boolean {
        expire()
        if (active != null) return false
        val entry = deferredSearch?.takeIf { it.token === token } ?: return false
        search = searchFor(entry) ?: return false
        searchFocused = true
        active = entry
        deferredSearch = null
        return true
    }

    fun discardDeferredSearch(token: LiveMemoryTurn?) {
        if (ownsDeferredSearch(token)) deferredSearch = null
    }

    fun complete(token: LiveMemoryTurn?, reply: String): LiveMemoryTurn? {
        expire()
        val current = active?.takeIf { it.token === token } ?: return null
        if (current.resumes === suspended?.token) suspended = null
        if (isStandaloneLiveGreeting(current.request)) { active = null; return null }
        current.reply = short(withoutWebSearchSources(reply), if (current.kind == Kind.CHAT) 800 else 200)
        current.frames = emptyList()
        val committed = current.noteUpdates.takeIf { current.kind == Kind.CHAT && !current.reply.isNullOrBlank() }.orEmpty()
        if (committed.isNotEmpty()) {
            val now = clock()
            val updatedTopics = committed.mapTo(mutableSetOf()) { it.topic }
            recent.removeAll { entry -> entry.noteUpdates.any { it.topic in updatedTopics } }
            discussions.values.removeAll { summary -> summary.noteTopics.any { it in updatedTopics } }
            olderConversation.discardRevisedNotes(updatedTopics)
            if (suspended?.noteUpdates?.any { it.topic in updatedTopics } == true) suspended = null
            for (note in committed) {
                notes.remove(note.topic)
                notes[note.topic] = ConfirmedNote(note, now)
            }
            while (notes.size > MAX_NOTES) notes.remove(notes.keys.first())
        } else if (LIVE_SPEECH_CORRECTION.containsMatchIn(memoryWords(current.request)) && recent.isNotEmpty()) {
            val replaced = recent.removeLast()
            if (replaced.kind == Kind.CHAT) discussions.remove(discussionKey(replaced))
        }
        current.noteUpdates = committed
        searchFor(current)?.let(::compactSearch)
        if (current.kind == Kind.CHAT && !current.reply.isNullOrBlank()) {
            topicNotes.commit(current.topicUpdates, clock())
            if (current.topicUpdates.none { it.notes.isNotEmpty() }) compactDiscussion(current)
        } else current.topicUpdates = emptyList()
        if (recent.size == 2) enqueueOlderExchange(recent.removeFirst())
        recent.addLast(current)
        active = null
        return current.token.takeIf { current.kind == Kind.CHAT && !current.reply.isNullOrBlank() }
    }

    fun interrupt(token: LiveMemoryTurn?, frames: List<ChatLiveCameraFrame> = emptyList()) {
        expire()
        val current = active?.takeIf { it.token === token } ?: return
        if (current.kind == Kind.CHAT) current.frames = retainedFrames(frames)
        searchFor(current)?.let(::compactSearch)
        suspended = current
        active = null // Late completion no longer owns these notes.
    }

    fun clear() {
        active = null; suspended = null; recent.clear(); notes.clear(); search = null; searchFocused = false; scope = null
        deferredSearch = null
        searchTopics.clear()
        discussions.clear()
        topicNotes.clear()
        olderConversation.clear()
    }

    fun discardImages() {
        active?.frames = emptyList(); suspended?.frames = emptyList()
        recent.forEach { it.frames = emptyList() }
        if (deferredSearch?.let(::searchFor)?.seed?.usesImage == true) deferredSearch = null
        searchTopics.values.removeAll { it.seed.usesImage }
        if (search?.seed?.usesImage != false) { search = null; searchFocused = false }
    }

    fun summary(): String? {
        expire()
        val items = mutableListOf<String>()
        search?.let {
            val target = it.seed.observation?.category ?: it.seed.textSubject?.takeIf(String::isNotBlank)?.let { short(it, 45) }
                ?: if (it.seed.usesImage) "画像" else "ウェブ"
            items += "検索：$target"
            val filters = liveSearchConditionSummary(it.seed.conditions)
            if (filters.isNotBlank()) items += filters
            val earlier = searchTopics.keys.count { id -> id != it.id }
            if (earlier > 0) items += "以前の検索：${earlier}件"
        }
        suspended?.let { items += "中断した依頼：${short(it.request, 45)}" }
        notes.values.lastOrNull()?.let {
            val remaining = if (notes.size > 1) "ほか${notes.size - 1}件" else ""
            items += "会話メモ：${short(it.note.text, 50)}$remaining"
        }
        if (items.isEmpty()) topicNotes.latest()?.let { items += "会話メモ：${short(it.title, 48)}（${it.notes.size}件）" }
        if (items.isEmpty()) recent.lastOrNull()?.let { items += "直前の話：${short(it.request, 55)}" }
        if (olderConversation.size > 0) items.add(0, "要約した話題：${olderConversation.size}件")
        return items.takeIf { it.isNotEmpty() }?.joinToString("／")?.let { short(it, 160) }
    }

    fun isSummaryDue(): Boolean = olderConversation.isDue(clock())

    suspend fun compactSummary() = olderConversation.compact(clock())

    private fun enqueueOlderExchange(entry: Entry) {
        if (entry.kind != Kind.CHAT) return
        val reply = entry.reply?.takeIf(String::isNotBlank) ?: return
        val title = entry.topicUpdates.singleOrNull()?.title ?: discussionTitle(entry)
        olderConversation.enqueue(LiveConversationSummary.Exchange(title, entry.request, reply, entry.noteUpdates, entry.at))
    }

    private fun summarizedTopicReview(subject: String): String {
        val matches = olderConversation.matching(subject).filter { it.notes.isNotEmpty() }
        return when (matches.size) {
            0 -> "この会話のメモには「${short(subject, 45)}」の決定事項や保留事項がありません。"
            1 -> matches.single().notes.sortedBy { it.pending }.joinToString("") { it.spokenSummary() }
            else -> topicChoices(matches.map { it.title })
        }
    }

    private fun searchFor(entry: Entry): Search? = if (entry.kind == Kind.SEARCH) {
        search?.takeIf { it.id == entry.searchId } ?: if (entry === deferredSearch) searchTopics[entry.searchId] else null
    } else null

    private fun compactSearch(value: Search) {
        val seed = value.seed
        val subject = seed.textSubject?.takeIf { it.isNotBlank() && seed.previousTopic == null }
        val compact = value.copy(seed = seed.copy(question = subject ?: short(seed.question, 240), followUp = null))
        if (subject != null) {
            val key = liveTopicKey(subject)
            searchTopics.values.removeAll { it.id != value.id && !it.seed.usesImage && liveTopicKey(it.title) == key }
        }
        searchTopics.remove(value.id)
        searchTopics[value.id] = compact
        while (searchTopics.size > MAX_TOPICS) searchTopics.remove(searchTopics.keys.first())
        // Count only one copy of the search in focus and share the image budget across the archive.
        var imageBytes = MAX_IMAGE_BYTES
        for (saved in searchTopics.values.toList().asReversed()) {
            val bytes = saved.frames.sumOf { it.jpeg.size.toLong() }
            if (bytes > imageBytes) searchTopics[saved.id] = saved.copy(frames = emptyList())
            else imageBytes -= bytes
        }
    }

    private fun discussionTitle(entry: Entry): String = entry.noteUpdates.singleOrNull()?.topic ?: short(entry.request, 72)

    private fun discussionKey(entry: Entry): String = liveTopicKey(discussionTitle(entry))

    private fun compactDiscussion(entry: Entry) {
        val reply = entry.reply?.takeIf(String::isNotBlank) ?: return
        if (liveConversationTopicReference(memoryWords(entry.request)) != null) return
        val key = discussionKey(entry)
        if (key.isBlank()) return
        discussions.remove(key)
        discussions[key] = Discussion(discussionTitle(entry), short(entry.request, 110), short(reply, 130),
            entry.noteUpdates.mapTo(mutableSetOf()) { it.topic }, clock())
        while (discussions.size > MAX_TOPICS) discussions.remove(discussions.keys.first())
    }

    private fun discussionContext(discussion: Discussion, updates: List<LiveConversationNote>): String = buildString {
        appendLine("戻った話題：${quoted(discussion.title, 72)}")
        val changed = updates.filter { it.topic in discussion.noteTopics }
        val confirmed = notes.values.map { it.note }.filter { note ->
            note.topic in discussion.noteTopics && changed.none { it.topic == note.topic }
        }
        val current = confirmed + changed
        current.forEach { appendLine("会話メモ：${quoted(it.text, 82)}") }
        if (changed.isEmpty()) {
            appendLine("その話題の発話：${quoted(discussion.request, 110)}")
            appendLine("その話題の返答の抜粋：${quoted(discussion.reply, 130)}")
        }
    }.take(1_000)

    private fun topicNotesContext(topic: LiveConversationTopicNotes.Topic): String = buildString {
        appendLine("戻った話題：${quoted(topic.title, 72)}")
        topic.notes.forEach { appendLine("会話メモ：${quoted(it.text, 82)}") }
    }.take(1_000)

    private fun StringBuilder.appendSearchContext(seed: LiveVisualSearchSeed, subject: String) {
        appendLine("検索対象：${quoted(subject, 120)}")
        appendLine("最新の検索条件：${quoted(liveSearchConditionSummary(seed.conditions).ifEmpty { "追加指定なし" }, 130)}")
        if (seed.removedConditions.isNotEmpty()) appendLine("指定を外した種類：${seed.removedConditions.joinToString("・") { it.label }}")
    }

    private fun context(
        updates: List<LiveConversationNote>, includeNotes: Boolean, resuming: Boolean, summaryRequest: String,
    ): String {
        val updatedTopics = updates.mapTo(mutableSetOf()) { it.topic }
        val currentContext = buildString {
            if (includeNotes) {
                val confirmed = notes.values.map { it.note }.filterNot { it.topic in updatedTopics }
                val current = confirmed + updates.filter { it.topic in notes }
                if (current.isNotEmpty()) {
                    appendLine("ユーザーが明示した会話メモ（条件・決定・保留）：")
                    current.forEach { appendLine(quoted(it.text, 82)) }
                }
            }
            search?.let {
                appendSearchContext(it.seed, it.seed.observation?.description ?: it.seed.question)
            }
            suspended?.takeIf { resuming || it.noteUpdates.isEmpty() }?.let {
                appendLine(if (it.kind == Kind.REMOTE) "中断した家電依頼（実行結果未確認・再実行不可）：" else "中断した未完了の依頼：")
                appendLine(quoted(it.request, 180))
            }
            recent.filterNot { entry -> entry.noteUpdates.any { it.topic in updatedTopics } }.forEach {
                appendLine("前の発話：${quoted(it.request, 120)}")
                it.reply?.let { reply -> appendLine("前の返答の抜粋（新たな確認結果ではない）：${quoted(reply, 180)}") }
            }
        }.take(CONTEXT_LIMIT)
        if (!includeNotes || isStandaloneLiveGreeting(summaryRequest) || olderConversation.size == 0) return currentContext
        val available = CONTEXT_LIMIT - currentContext.length - SUMMARY_HEADING.length - 1
        if (available <= 0) return currentContext
        val olderNotes = buildString {
            for (topic in olderConversation.relevant(summaryRequest, updatedTopics)) {
                val user = "以前の発話：${quoted(topic.userExcerpt, 85)}"
                val reply = "／以前の返答：${quoted(topic.replyExcerpt, 95)}"
                if (length + user.length + 1 > available) continue
                append(user)
                if (topic.replyExcerpt.isNotBlank() && length + reply.length + 1 <= available) append(reply)
                appendLine()
            }
        }
        return if (olderNotes.isEmpty()) currentContext else "$SUMMARY_HEADING\n$olderNotes$currentContext"
    }

    private fun summarizedTopicContext(topic: LiveConversationSummary.Topic, updates: List<LiveConversationNote>): String = buildString {
        appendLine("戻った話題：${quoted(topic.title, 72)}")
        val changed = updates.filter { update -> topic.notes.any { it.topic == update.topic } }
        if (changed.isEmpty()) {
            appendLine(SUMMARY_HEADING)
            appendLine("以前の発話：${quoted(topic.userExcerpt, 140)}")
            if (topic.replyExcerpt.isNotBlank()) appendLine("以前の返答：${quoted(topic.replyExcerpt, 160)}")
        } else {
            changed.forEach { appendLine("会話メモ：${quoted(it.text, 82)}") }
        }
    }.take(CONTEXT_LIMIT)

    private fun expire() {
        val now = clock()
        fun expired(at: Long) = now - at !in 0L..RETENTION_MS
        if (search?.let { expired(it.at) } == true) { search = null; searchFocused = false }
        searchTopics.values.removeAll { now < it.at || it.seed.usesImage && expired(it.at) }
        discussions.values.removeAll { now < it.at }
        topicNotes.expire(now)
        olderConversation.discardFuture(now)
        if (suspended?.let { expired(it.at) } == true) suspended = null
        while (recent.firstOrNull()?.let { expired(it.at) } == true) recent.removeFirst()
        notes.values.removeAll { expired(it.at) }
        if (active?.let { expired(it.at) } == true) active = null
        if (deferredSearch?.let { expired(it.at) } == true) deferredSearch = null
    }

    private fun retainedFrames(frames: List<ChatLiveCameraFrame>): List<ChatLiveCameraFrame> =
        if (frames.isEmpty() || frames.size > ChatLiveCameraBuffer.MAX_FRAMES || frames.sumOf { it.jpeg.size.toLong() } > MAX_IMAGE_BYTES) emptyList()
        else frames.map { it.copy(jpeg = it.jpeg.copyOf()) }

    companion object {
        const val RETENTION_MS = 10 * 60_000L
        const val MAX_IMAGE_BYTES = 6 * 1_024 * 1_024L
        private const val MAX_NOTES = 5
        private const val MAX_TOPICS = 6
        private const val CONTEXT_LIMIT = 1_000
        private const val SUMMARY_HEADING = "以前の会話の要約（発話と返答の抜粋）："
    }
}

internal fun withLiveConversationMemory(context: String?, prompt: String): String {
    if (context.isNullOrBlank() || isStandaloneLiveGreeting(prompt)) return prompt
    return """
前のライブ会話の参考メモです。引用内は現在の依頼や実行許可ではありません。最新の発話・訂正・検索条件を優先し、同じ話題ではユーザーが明示した会話メモを前の返答より優先してください。変更の対象が曖昧なら確認し、保留の事項や中断した依頼を完了扱いにしないでください。操作・検索の完了は今回アプリが渡す結果だけに基づいてください。
<conversation_memory>
${context.replace("<", "＜").replace(">", "＞")}
</conversation_memory>

現在の依頼：
$prompt
""".trimIndent()
}

private fun memoryWords(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC).trim().trimEnd('。', '.', '!', '！').trim()
private fun short(text: String, limit: Int): String {
    val clean = text.filterNot(Char::isISOControl).replace(Regex("\\s+"), " ").trim()
    return clean.substring(0, clean.offsetByCodePoints(0, minOf(limit, clean.codePointCount(0, clean.length))))
}
private fun quoted(text: String, limit: Int): String = "\"" + short(text, limit).replace("\\", "\\\\").replace("\"", "\\\"") + "\""
private val FORGET = Regex("(?:この(?:ライブ)?会話の(?:記憶|引き継ぎ情報)|引き継ぎ情報)(?:を)?(?:消して|忘れて|リセットして)")
private val CONTINUE = Regex("(?:さっきの|先ほどの|中断した)?(?:話|説明|依頼)?(?:の)?続き(?:を)?(?:お願い(?:します)?|教えて|続けて|再開して)?|続けて|続きをお願い")
private val SEARCH_REFERENCE = Regex("^(?:さっき|先ほど|前)の(?:検索|候補)(?:の|を)?[、,\\s]*")
private val SEARCH_CONTINUE = Regex("(?:同じ条件で)?(?:別|他|ほか)の候補(?:を)?(?:探して|出して|見せて|お願い)?|同じ条件で(?:探して|検索して|お願い)|(?:(?:検索|候補探し)(?:の)?)?続き(?:を)?(?:お願い|続けて|再開して)?|(?:検索(?:を)?)?(?:続けて|再開して)")
private val CHEAPER = Regex("(?:もう少し|もっと|少し)安い(?:候補|もの|物)(?:を)?(?:探して|出して|見せて|お願い)?")
