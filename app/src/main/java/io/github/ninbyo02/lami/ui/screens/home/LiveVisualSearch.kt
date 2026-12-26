package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import io.github.ninbyo02.lami.skills.web.WebSearchContext
import io.github.ninbyo02.lami.skills.web.WebSearchRequest
import io.github.ninbyo02.lami.skills.web.WebSearchSource
import io.github.ninbyo02.lami.skills.web.cleanWebSearchText
import io.github.ninbyo02.lami.skills.web.inferWebSearchRequest
import io.github.ninbyo02.lami.skills.web.webSearchQueryProblem
import io.github.ninbyo02.lami.skills.web.webSearchRoutingText
import io.github.ninbyo02.lami.tts.LiveConversationSpeech
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeoutOrNull

internal enum class LiveVisualSearchStage(val progressAnswer: String) {
    OBSERVING("画像を確認しています。"),
    SEARCHING("候補を探しています。"),
    ANSWERING("結果をまとめています。"),
}

internal class LiveSearchProgressRequest
internal data class LiveVisualSearchResult(
    val prompt: String, val evidence: WebSearchContext, val question: String, val revision: Long,
)
internal data class LiveVisualSearchAnswer<T>(val value: T, val question: String)

/** Keep the search surfaces together instead of adding captures to Home's large content lambda. */
internal data class HomeWebSearches(
    val composer: WebSearchConversation,
    val live: LiveVisualSearch,
    val bindings: WebSearchHomeBindings?,
)

private const val LIVE_VISUAL_SOURCE_CHARS = 220

/** Leave room for the image and answer in the local model's context; full links stay intact. */
private fun WebSearchContext.forLiveImage(): WebSearchContext = WebSearchContext(snapshot, sources.map { source ->
    source.copy(
        hit = source.hit.copy(snippet = cleanWebSearchText(source.hit.snippet, LIVE_VISUAL_SOURCE_CHARS)),
        body = source.body?.let { cleanWebSearchText(it, LIVE_VISUAL_SOURCE_CHARS) },
    )
}, skill, freshnessRequested)

/** Each live search owns its retrieval, speech and condition changes independently of the composer. */
internal class LiveVisualSearch(val web: WebSearchConversation) {
    private class Task(val owner: WebSearchOwner, val question: String, val isCurrent: () -> Boolean,
        val onStage: (LiveVisualSearchStage) -> Unit) {
        var revision by mutableStateOf(0L)
        var accepting = true
        var readyRevision: Long? = null
        var conditions = initialLiveSearchConditions(question)
        var removedConditions = emptySet<LiveSearchConditionKind>()
        var observation: LiveVisualSearchObservation? = null
        var followUp: String? = null
        var textSubject: String? = null
        var previousTopic: String? = null
        val speaking = mutableSetOf<CompletableDeferred<Unit>>()
        var retrieval: Deferred<WebSearchContext>? = null
    }
    private var task by mutableStateOf<Task?>(null)
    private var progressJob: Job? = null
    var progressRequest by mutableStateOf<LiveSearchProgressRequest?>(null)
        private set
    var spokenProgress by mutableStateOf<String?>(null)
        private set
    var stage by mutableStateOf<LiveVisualSearchStage?>(null)
        private set
    var sources by mutableStateOf<List<WebSearchSource>>(emptyList())
        private set
    var conditions by mutableStateOf<List<LiveSearchCondition>>(emptyList())
        private set
    var refinementCount by mutableStateOf(0L)
        private set
    var speechInProgress by mutableStateOf(false)
    val acceptsConditions: Boolean get() = task?.let { it.accepting && it.isCurrent() } == true
    val statusTitle: String? get() = when (stage) {
        LiveVisualSearchStage.OBSERVING -> "画像の特徴を確認中…"
        LiveVisualSearchStage.SEARCHING -> web.statusTitle ?: "候補を検索中…"
        LiveVisualSearchStage.ANSWERING -> "検索結果から候補をまとめています…"
        null -> null
    }

    private fun begin(owner: WebSearchOwner, question: String, isCurrent: () -> Boolean, seed: LiveVisualSearchSeed? = null,
        onStage: (LiveVisualSearchStage) -> Unit = {}): Task {
        clear()
        return Task(owner, seed?.question ?: question, isCurrent, onStage).also {
            if (seed != null) {
                it.conditions = seed.conditions.toList()
                it.removedConditions = seed.removedConditions.toSet()
                it.observation = seed.observation
                it.followUp = seed.followUp
                it.textSubject = seed.textSubject
                it.previousTopic = seed.previousTopic
            }
            task = it
            conditions = it.conditions
            stage = if (it.textSubject == null) LiveVisualSearchStage.OBSERVING else LiveVisualSearchStage.SEARCHING
        }
    }

    /** Export values before cancellation; the session memory separately owns its bounded image copy. */
    fun snapshot(): LiveVisualSearchSeed? = task?.takeIf { it.isCurrent() }?.let {
        LiveVisualSearchSeed(it.question, it.conditions.toList(), it.removedConditions.toSet(), it.observation, it.followUp,
            it.textSubject, it.previousTopic)
    }

    private fun checkCurrent(current: Task) {
        if (task !== current || !current.isCurrent()) throw CancellationException("検索の対象が変わりました。")
    }

    /** Hold publication only while a user is speaking, never for an idle, continuously open mic. */
    fun beginContinuation(onAccepted: (String) -> Unit = {}): LiveSpeechContinuation? {
        val current = task?.takeIf { it.accepting && it.isCurrent() } ?: return null
        val speech = CompletableDeferred<Unit>()
        var open = true
        current.speaking += speech
        return LiveSpeechContinuation(
            isCurrent = { open && task === current && current.accepting && current.isCurrent() },
            accept = { text ->
                if (!open || task !== current || !current.accepting || !current.isCurrent()) false
                else if (isLiveSearchProgressQuestion(text)) {
                    if (current.readyRevision != current.revision && progressRequest == null) {
                        progressRequest = LiveSearchProgressRequest()
                    }
                    true
                } else {
                    val updates = if (webSearchRoutingText(text) != null) liveSearchConditionUpdates(text) else null
                    if (updates == null) false else {
                        val next = mergeLiveSearchConditions(current.conditions, updates)
                        val removed = (current.removedConditions - updates.map { it.kind }.toSet()) +
                            updates.filter { it.text.isEmpty() }.map { it.kind }
                        if (next != current.conditions || removed != current.removedConditions) {
                            current.conditions = next
                            current.removedConditions = removed
                            current.revision++
                            conditions = next
                            refinementCount++
                            sources = emptyList()
                            // This only cancels retrieval. Image observation and native inference are
                            // serialized by the owning media job, and must finish before another starts.
                            current.retrieval?.cancel()
                        }
                        onAccepted(text)
                        true
                    }
                }
            },
            close = { open = false; current.speaking.remove(speech); speech.complete(Unit) },
        )
    }

    fun cancelProgress() {
        progressRequest = null
        progressJob?.cancel()
    }

    /** Use the short, cancellable output path so the result can take over the speaker. */
    suspend fun speakProgress(
        request: LiveSearchProgressRequest,
        voice: LiveConversationSpeech?,
        canSpeak: () -> Boolean,
    ) {
        if (progressRequest !== request) return
        if (progressJob != null || voice == null) {
            progressRequest = null
            return
        }
        progressJob = currentCoroutineContext().job
        try {
            val (reported, pcm) = withTimeoutOrNull(3_000) {
                snapshotFlow(canSpeak).first { it }
                val phase = stage ?: return@withTimeoutOrNull null
                val samples = voice.prepareAnnouncement(phase.progressAnswer) ?: return@withTimeoutOrNull null
                phase to samples
            } ?: return
            currentCoroutineContext().ensureActive()
            if (progressRequest !== request || stage != reported || task?.isCurrent?.invoke() != true || !canSpeak()) return
            spokenProgress = reported.progressAnswer
            voice.playBackchannel(pcm)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The search and its visible progress remain available if speech fails.
        } finally {
            spokenProgress = null
            progressJob = null
            if (progressRequest === request) progressRequest = null
        }
    }

    private suspend fun readyToPublish(
        current: Task, revision: Long, seal: Boolean = true, canPublish: () -> Boolean = { true },
    ): Boolean {
        checkCurrent(current)
        current.readyRevision = revision
        if (current.revision == revision) cancelProgress()
        while (true) {
            checkCurrent(current)
            val speaking = current.speaking.firstOrNull()
            if (speaking != null) {
                speaking.await()
                continue
            }
            if (current.revision != revision) return false
            if (!canPublish()) {
                snapshotFlow { task !== current || !current.isCurrent() || current.revision != revision || canPublish() }.first { it }
                continue
            }
            val output = progressJob?.takeIf { spokenProgress != null }
            cancelProgress()
            if (output == null) {
                if (seal) current.accepting = false
                return true
            }
            output.join()
        }
    }

    private suspend fun observe(current: Task, describe: suspend (String) -> String): LiveVisualSearchObservation {
        checkCurrent(current)
        current.onStage(LiveVisualSearchStage.OBSERVING)
        val raw = describe(liveVisualSearchObservationPrompt(current.question))
        currentCoroutineContext().ensureActive()
        checkCurrent(current)
        return (parseLiveVisualSearchObservation(raw) ?: throw WebSearchFailedException(
            "画像の特徴を読み取れず、検索を開始できませんでした。調べたい物を少し近くから映して、もう一度話してください。",
        )).also { current.observation = it }
    }

    private suspend fun retrieve(
        current: Task,
        query: (List<LiveSearchCondition>) -> WebSearchRequest,
        answerPrompt: (String) -> String,
    ): LiveVisualSearchResult = coroutineScope {
        while (true) {
            checkCurrent(current)
            val revision = current.revision
            val conditions = current.conditions
            stage = LiveVisualSearchStage.SEARCHING
            current.onStage(LiveVisualSearchStage.SEARCHING)
            val retrieval = async { web.search(current.owner, query(conditions)).forLiveImage() }
            current.retrieval = retrieval
            val evidence = try { retrieval.await() } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                checkCurrent(current)
                if (revision != current.revision) continue else throw cancelled
            } finally { if (current.retrieval === retrieval) current.retrieval = null }
            currentCoroutineContext().ensureActive()
            checkCurrent(current)
            if (revision != current.revision) continue
            sources = evidence.sources
            stage = LiveVisualSearchStage.ANSWERING
            current.onStage(LiveVisualSearchStage.ANSWERING)
            val question = liveVisualSearchQuestion(current.question, conditions, current.removedConditions) +
                current.followUp?.let { "\n今回の追加依頼：$it" }.orEmpty()
            return@coroutineScope LiveVisualSearchResult(answerPrompt(question), evidence, question, revision)
        }
        @Suppress("UNREACHABLE_CODE") error("unreachable")
    }

    private suspend fun retrieve(current: Task, observation: LiveVisualSearchObservation): LiveVisualSearchResult =
        retrieve(current, { observation.request(current.question + current.followUp.orEmpty(), it) },
            { liveVisualSearchAnswerPrompt(it, observation) })

    /** Seal the latest results at a speech boundary before handing them to the selected conversation model. */
    suspend fun lookupText(
        owner: WebSearchOwner,
        seed: LiveVisualSearchSeed,
        isCurrent: () -> Boolean,
        canPublish: () -> Boolean = { true },
        onStage: (LiveVisualSearchStage) -> Unit,
    ): LiveVisualSearchResult {
        val current = begin(owner, seed.question, isCurrent, seed, onStage)
        val base = inferWebSearchRequest(checkNotNull(current.textSubject), current.previousTopic)
        checkCurrent(current)
        webSearchQueryProblem(base)?.let { throw WebSearchFailedException(it) }
        // Later turns can refer to the compact subject without repeating the conversation that resolved it.
        current.textSubject = base.query
        current.previousTopic = null
        while (true) {
            val result = retrieve(current, { conditions ->
                val filters = conditions.joinToString(" ") { it.text }
                val baseWords = cleanWebSearchText(base.query, 239 - filters.length)
                base.copy(query = listOf(baseWords, filters).filter(String::isNotBlank).joinToString(" "))
            }, { it })
            if (readyToPublish(current, result.revision, canPublish = canPublish)) return result
        }
    }

    suspend fun lookup(
        owner: WebSearchOwner,
        question: String,
        isCurrent: () -> Boolean,
        describe: suspend (String) -> String,
    ): LiveVisualSearchResult {
        val current = begin(owner, question, isCurrent)
        return retrieve(current, observe(current, describe))
    }

    /** Read the image in the foreground, leaving the same search open for spoken refinements. */
    suspend fun observeImage(
        owner: WebSearchOwner,
        seed: LiveVisualSearchSeed,
        isCurrent: () -> Boolean,
        describe: suspend (String) -> String,
        onStage: (LiveVisualSearchStage) -> Unit,
    ) {
        val current = begin(owner, seed.question, isCurrent, seed, onStage)
        if (current.observation == null) observe(current, describe)
    }

    /** Wait for the next conversational turn. Keep accepting revisions through answer generation. */
    suspend fun lookupObservedImage(owner: WebSearchOwner, canPublish: () -> Boolean): LiveVisualSearchResult {
        val current = observedTask(owner)
        val observation = checkNotNull(current.observation)
        while (true) {
            val result = retrieve(current, observation)
            if (readyToPublish(current, result.revision, seal = false, canPublish = canPublish)) return result
        }
    }

    suspend fun <T> answerObservedImage(
        owner: WebSearchOwner,
        lookup: LiveVisualSearchResult,
        generate: suspend (LiveVisualSearchResult, () -> Boolean) -> T,
    ): LiveVisualSearchAnswer<T> {
        val current = observedTask(owner)
        return generateAnswer(current, checkNotNull(current.observation), lookup, generate)
    }

    private fun observedTask(owner: WebSearchOwner): Task =
        task?.takeIf { it.owner == owner && it.accepting && it.isCurrent() && it.observation != null }
            ?: throw CancellationException("画像検索の対象が変わりました。")

    /** An amended answer is discarded before publication; the same observed image is searched again. */
    suspend fun <T> answer(
        owner: WebSearchOwner,
        question: String,
        isCurrent: () -> Boolean,
        describe: suspend (String) -> String,
        seed: LiveVisualSearchSeed? = null,
        onStage: (LiveVisualSearchStage) -> Unit = {},
        generate: suspend (LiveVisualSearchResult, () -> Boolean) -> T,
    ): LiveVisualSearchAnswer<T> {
        val current = begin(owner, question, isCurrent, seed, onStage)
        val observation = current.observation ?: observe(current, describe)
        return generateAnswer(current, observation, null, generate)
    }

    private suspend fun <T> generateAnswer(
        current: Task,
        observation: LiveVisualSearchObservation,
        initial: LiveVisualSearchResult?,
        generate: suspend (LiveVisualSearchResult, () -> Boolean) -> T,
    ): LiveVisualSearchAnswer<T> {
        var prefetched = initial
        while (true) {
            checkCurrent(current)
            val result = prefetched?.takeIf { it.revision == current.revision } ?: retrieve(current, observation)
            prefetched = null
            val value = try {
                generate(result) { task === current && current.isCurrent() && current.revision == result.revision }
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                checkCurrent(current)
                if (current.revision != result.revision) continue else throw failure
            }
            currentCoroutineContext().ensureActive()
            if (readyToPublish(current, result.revision)) return LiveVisualSearchAnswer(value, result.question)
        }
    }

    fun finish(owner: WebSearchOwner) {
        if (task?.owner == owner) {
            cancelProgress()
            task?.accepting = false
            task?.speaking?.toList()?.forEach { it.complete(Unit) }
            task?.speaking?.clear()
            stage = null
            web.cancel()
        }
    }

    fun clear() {
        cancelProgress()
        task?.accepting = false
        task?.speaking?.toList()?.forEach { it.complete(Unit) }
        task?.retrieval?.cancel()
        task = null
        stage = null
        sources = emptyList()
        conditions = emptyList()
        refinementCount = 0
        web.cancel()
    }

    fun clearImage() {
        if (task?.textSubject == null) clear()
    }
}
