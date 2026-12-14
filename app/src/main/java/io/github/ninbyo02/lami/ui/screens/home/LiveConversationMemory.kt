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
)

/** Main-thread confined, session-only, bounded reference notes. The router always receives the user's words. */
internal class LiveConversationMemory(private val clock: () -> Long) {
    private enum class Kind { CHAT, SEARCH, REMOTE }
    private class Entry(
        val token: LiveMemoryTurn, val request: String, var kind: Kind, val at: Long,
        var frames: List<ChatLiveCameraFrame>, val resumes: LiveMemoryTurn? = null,
        var noteUpdates: List<LiveConversationNote> = emptyList(),
    ) { var reply: String? = null }
    private data class Search(val seed: LiveVisualSearchSeed, val frames: List<ChatLiveCameraFrame>, val at: Long)
    private data class ConfirmedNote(val note: LiveConversationNote, val at: Long)
    private var scope: LiveMemoryScope? = null
    private var active: Entry? = null
    private var suspended: Entry? = null
    private val recent = ArrayDeque<Entry>()
    private val notes = linkedMapOf<String, ConfirmedNote>()
    private var search: Search? = null
    private var searchFocused = false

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
        val explicitSearch = SEARCH_REFERENCE.find(words)
        val followUp = explicitSearch?.let { words.drop(it.value.length).trimStart(' ', '、', ',') } ?: words
        val updates = liveSearchConditionUpdates(followUp)
        val continueAny = CONTINUE.matches(words)
        val continueSearch = SEARCH_CONTINUE.matches(followUp)
        val referencedSearch = explicitSearch != null || CHEAPER.matches(followUp) ||
            continueSearch && (searchFocused || Regex("検索|候補|同じ条件").containsMatchIn(followUp))
        var seed: LiveVisualSearchSeed? = null
        var selectedFrames = frames
        var resumes: LiveMemoryTurn? = null
        val previous = suspended ?: recent.lastOrNull()
        if (continueAny && previous?.kind == Kind.REMOTE) {
            return clarification(frames, "家電操作を続ける場合は、機器名と操作をもう一度指定してください。記憶した依頼だけでは再送していません。")
        }
        val searchAllowed = webSearchRoutingText(text) != null
        if (searchAllowed && (referencedSearch || updates != null && searchFocused || continueAny && suspended?.kind == Kind.SEARCH)) {
            val saved = search ?: return clarification(frames, "前の検索対象が残っていません。対象を映して、探したいものをもう一度指定してください。")
            if (saved.seed.usesImage && saved.frames.isEmpty()) return clarification(frames, "前の検索画像を引き継げませんでした。対象を映して、もう一度検索を依頼してください。")
            // An explicit reference still needs a complete supported filter or a bounded continuation.
            if (updates != null || continueSearch || continueAny || CHEAPER.matches(followUp)) {
                val nextUpdates = updates ?: if (CHEAPER.matches(followUp)) listOf(
                    LiveSearchCondition(LiveSearchConditionKind.ORDER, "価格の安い順"),
                ) else emptyList()
                seed = saved.seed.copy(
                    conditions = mergeLiveSearchConditions(saved.seed.conditions, nextUpdates),
                    removedConditions = (saved.seed.removedConditions - nextUpdates.map { it.kind }.toSet()) +
                        nextUpdates.filter { it.text.isEmpty() }.map { it.kind },
                    followUp = short(text, 180),
                )
                selectedFrames = saved.frames
                if (suspended?.kind == Kind.SEARCH) resumes = suspended?.token
            } else return clarification(frames, "前の検索に追加する条件を指定してください。「予算は1万円まで」「同じ条件で別の候補を探して」のように言えます。")
        } else if (continueAny && suspended?.kind == Kind.CHAT) {
            val pending = checkNotNull(suspended)
            if (allowImages && pending.frames.isEmpty()) return clarification(frames, "中断した依頼の画像を引き継げませんでした。対象と依頼をもう一度指定してください。")
            selectedFrames = pending.frames
            resumes = pending.token
        }
        val kind = if (searchAllowed && (seed != null || textSearchSubject != null || allowImages && liveVisualSearchRequested(text))) {
            Kind.SEARCH
        } else Kind.CHAT
        val previousTopic = previous?.takeIf { it.kind != Kind.REMOTE }?.request
        val noteUpdates = if (kind == Kind.CHAT) liveConversationNoteUpdates(
            words = words,
            saved = notes.values.map { it.note },
            previous = recent.lastOrNull()?.noteUpdates?.singleOrNull(),
            allowShortChange = previous?.kind == Kind.CHAT && suspended == null && !searchFocused,
        ) else emptyList()
        val context = if (kind == Kind.SEARCH && seed == null) {
            if (suspended?.kind == Kind.SEARCH) suspended = null
            recent.removeAll { it.kind == Kind.SEARCH }
            ""
        } else context(noteUpdates, includeNotes = kind == Kind.CHAT, resuming = resumes != null)
        val token = LiveMemoryTurn(context)
        active = Entry(token, short(text, 240), kind, clock(), emptyList(), resumes, noteUpdates)
        searchFocused = kind == Kind.SEARCH || kind == Kind.CHAT && isStandaloneLiveGreeting(text) && searchFocused
        if (kind == Kind.SEARCH) {
            if (seed == null) seed = if (textSearchSubject == null) LiveVisualSearchSeed(short(text, 1_000)) else {
                val (subject, conditions) = initialLiveTextSearchSubject(textSearchSubject)
                LiveVisualSearchSeed(short(text, 1_000), conditions = conditions, textSubject = subject, previousTopic = previousTopic)
            }
            if (!seed.usesImage) selectedFrames = emptyList()
            search = Search(seed, retainedFrames(selectedFrames), clock())
        }
        return LiveMemoryRequest(token, selectedFrames, seed)
    }

    private fun clarification(frames: List<ChatLiveCameraFrame>, reply: String) = LiveMemoryRequest(null, frames, clarification = reply)

    fun markRemote(token: LiveMemoryTurn?) {
        expire()
        val current = active?.takeIf { it.token === token } ?: return
        current.kind = Kind.REMOTE
        current.frames = emptyList()
        current.noteUpdates = emptyList()
        searchFocused = false
    }

    fun rememberSearch(token: LiveMemoryTurn?, seed: LiveVisualSearchSeed, frames: List<ChatLiveCameraFrame>) {
        expire()
        val current = active?.takeIf { it.token === token && it.kind == Kind.SEARCH } ?: return
        search = Search(seed.copy(conditions = seed.conditions.toList(), removedConditions = seed.removedConditions.toSet()),
            retainedFrames(frames), clock())
        searchFocused = true
        // Keep only one retained image bundle per search; the suspended entry can borrow it later.
        if (suspended?.token === current.resumes) suspended = null
    }

    fun complete(token: LiveMemoryTurn?, reply: String): LiveMemoryTurn? {
        expire()
        val current = active?.takeIf { it.token === token } ?: return null
        if (current.resumes === suspended?.token) suspended = null
        if (isStandaloneLiveGreeting(current.request)) { active = null; return null }
        current.reply = short(withoutWebSearchSources(reply), 200)
        current.frames = emptyList()
        val committed = current.noteUpdates.takeIf { current.kind == Kind.CHAT && !current.reply.isNullOrBlank() }.orEmpty()
        if (committed.isNotEmpty()) {
            val now = clock()
            val updatedTopics = committed.mapTo(mutableSetOf()) { it.topic }
            recent.removeAll { entry -> entry.noteUpdates.any { it.topic in updatedTopics } }
            if (suspended?.noteUpdates?.any { it.topic in updatedTopics } == true) suspended = null
            for (note in committed) {
                notes.remove(note.topic)
                notes[note.topic] = ConfirmedNote(note, now)
            }
            while (notes.size > MAX_NOTES) notes.remove(notes.keys.first())
        } else if (LIVE_SPEECH_CORRECTION.containsMatchIn(memoryWords(current.request)) && recent.isNotEmpty()) {
            recent.removeLast()
        }
        current.noteUpdates = committed
        if (recent.size == 2) recent.removeFirst()
        recent.addLast(current)
        active = null
        return current.token.takeIf { current.kind == Kind.CHAT && !current.reply.isNullOrBlank() }
    }

    fun interrupt(token: LiveMemoryTurn?, frames: List<ChatLiveCameraFrame> = emptyList()) {
        expire()
        val current = active?.takeIf { it.token === token } ?: return
        if (current.kind == Kind.CHAT) current.frames = retainedFrames(frames)
        suspended = current
        active = null // Late completion no longer owns these notes.
    }

    fun clear() {
        active = null; suspended = null; recent.clear(); notes.clear(); search = null; searchFocused = false; scope = null
    }

    fun discardImages() {
        active?.frames = emptyList(); suspended?.frames = emptyList()
        recent.forEach { it.frames = emptyList() }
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
        }
        suspended?.let { items += "中断した依頼：${short(it.request, 45)}" }
        notes.values.lastOrNull()?.let {
            val remaining = if (notes.size > 1) "ほか${notes.size - 1}件" else ""
            items += "会話メモ：${short(it.note.text, 50)}$remaining"
        }
        if (items.isEmpty()) recent.lastOrNull()?.let { items += "直前の話：${short(it.request, 55)}" }
        return items.takeIf { it.isNotEmpty() }?.joinToString("／")?.let { short(it, 160) }
    }

    private fun context(updates: List<LiveConversationNote>, includeNotes: Boolean, resuming: Boolean): String = buildString {
        val updatedTopics = updates.mapTo(mutableSetOf()) { it.topic }
        if (includeNotes) {
            val confirmed = notes.values.map { it.note }.filterNot { it.topic in updatedTopics }
            val current = confirmed + updates.filter { it.topic in notes }
            if (current.isNotEmpty()) {
                appendLine("ユーザーが明示した会話メモ（条件・決定・保留）：")
                current.forEach { appendLine(quoted(it.text, 82)) }
            }
        }
        search?.let {
            appendLine("検索対象：${quoted(it.seed.observation?.description ?: it.seed.question, 120)}")
            appendLine("最新の検索条件：${quoted(liveSearchConditionSummary(it.seed.conditions).ifEmpty { "追加指定なし" }, 130)}")
            if (it.seed.removedConditions.isNotEmpty()) appendLine("指定を外した種類：${it.seed.removedConditions.joinToString("・") { kind -> kind.label }}")
        }
        suspended?.takeIf { resuming || it.noteUpdates.isEmpty() }?.let {
            appendLine(if (it.kind == Kind.REMOTE) "中断した家電依頼（実行結果未確認・再実行不可）：" else "中断した未完了の依頼：")
            appendLine(quoted(it.request, 180))
        }
        recent.filterNot { entry -> entry.noteUpdates.any { it.topic in updatedTopics } }.forEach {
            appendLine("前の発話：${quoted(it.request, 120)}")
            it.reply?.let { reply -> appendLine("前の返答の抜粋（新たな確認結果ではない）：${quoted(reply, 180)}") }
        }
    }.take(1_000)

    private fun expire() {
        val now = clock()
        fun expired(at: Long) = now - at !in 0L..RETENTION_MS
        if (search?.let { expired(it.at) } == true) { search = null; searchFocused = false }
        if (suspended?.let { expired(it.at) } == true) suspended = null
        while (recent.firstOrNull()?.let { expired(it.at) } == true) recent.removeFirst()
        notes.values.removeAll { expired(it.at) }
        if (active?.let { expired(it.at) } == true) active = null
    }

    private fun retainedFrames(frames: List<ChatLiveCameraFrame>): List<ChatLiveCameraFrame> =
        if (frames.isEmpty() || frames.size > ChatLiveCameraBuffer.MAX_FRAMES || frames.sumOf { it.jpeg.size.toLong() } > MAX_IMAGE_BYTES) emptyList()
        else frames.map { it.copy(jpeg = it.jpeg.copyOf()) }

    companion object {
        const val RETENTION_MS = 10 * 60_000L
        const val MAX_IMAGE_BYTES = 6 * 1_024 * 1_024L
        private const val MAX_NOTES = 5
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
