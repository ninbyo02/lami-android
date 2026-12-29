package io.github.ninbyo02.lami.viewmodels

import io.github.ninbyo02.lami.skills.RetrievedReplyContext
import io.github.ninbyo02.lami.ui.screens.home.LocalReplyContext
import io.github.ninbyo02.lami.ui.screens.home.encode
import android.content.Context
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.ninbyo02.lami.UiState
import io.github.ninbyo02.lami.api.OllamaApiService
import io.github.ninbyo02.lami.api.OllamaRequest
import io.github.ninbyo02.lami.api.OllamaChatMessage
import io.github.ninbyo02.lami.api.OllamaOptions
import io.github.ninbyo02.lami.api.RetrofitClient
import io.github.ninbyo02.lami.api.SERVER_SELECTION_REQUIRED_MESSAGE
import io.github.ninbyo02.lami.api.bearerToken
import io.github.ninbyo02.lami.api.serverHttpClient
import io.github.ninbyo02.lami.codex.CodexConversation
import io.github.ninbyo02.lami.codex.CodexHtmlMessage
import io.github.ninbyo02.lami.db.dao.ChatLatestMessage
import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.entity.TitleSource
import io.github.ninbyo02.lami.db.repository.ChatRepository
import io.github.ninbyo02.lami.db.repository.DisplayedChatClaim
import io.github.ninbyo02.lami.db.repository.ModelPreferenceRepository
import io.github.ninbyo02.lami.tts.WEB_SEARCH_SOURCE_DELIMITER
import io.github.ninbyo02.lami.tts.historyTextWithoutWebSearchSources
import io.github.ninbyo02.lami.ui.components.InferenceTarget
import io.github.ninbyo02.lami.ui.model.ContextWindowFetchState
import io.github.ninbyo02.lami.ui.model.InferenceDisplayRate
import io.github.ninbyo02.lami.ui.model.InferenceStats
import io.github.ninbyo02.lami.ui.model.LiveInferenceProgress
import io.github.ninbyo02.lami.ui.model.measuredDecodeRate
import io.github.ninbyo02.lami.ui.screens.home.LIVE_SPECIFICATION_INSTRUCTIONS
import io.github.ninbyo02.lami.ui.screens.home.NaturalConversationPolicy
import io.github.ninbyo02.lami.ui.screens.home.LiveAnswerAttempt
import io.github.ninbyo02.lami.ui.screens.home.LiveAnswerTimeouts
import io.github.ninbyo02.lami.ui.screens.home.generateLiveAnswer
import io.github.ninbyo02.lami.ui.screens.home.NpuImageInputPolicy
import io.github.ninbyo02.lami.ui.screens.settings.ErrorCause
import io.github.ninbyo02.lami.ui.screens.settings.LemonadeAutoUnloadMode
import io.github.ninbyo02.lami.ui.screens.settings.PendingLemonadeAutoUnload
import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting
import io.github.ninbyo02.lami.ui.screens.settings.RemoteConnectionProfile
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.conversation.ConversationStyleSettings
import io.github.ninbyo02.lami.ui.screens.home.LIVE_CONVERSATION_INSTRUCTIONS
import io.github.ninbyo02.lami.ui.screens.home.liveConversationInstructions
import io.github.ninbyo02.lami.ui.screens.settings.LocalModelRoutingSettings
import io.github.ninbyo02.lami.ui.text.MarkdownStreamingMode
import io.github.ninbyo02.lami.ui.text.processEdgeGalleryCompatibleMarkdown
import io.github.ninbyo02.lami.util.RuntimeFlags
import io.github.ninbyo02.lami.util.RemoteChatAttachments
import io.github.ninbyo02.lami.util.validateUrlFormat
import io.github.ninbyo02.lami.util.normalizeServerBaseUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call as OkHttpCall
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import org.json.JSONObject
import org.json.JSONArray
import retrofit2.Call
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
data class ModelInfo(
    val name: String,
    val capabilities: ModelInputCapabilities = ModelInputCapabilities(),
    val videoConfigurationKey: String? = null,
    val isVideoProbeCandidate: Boolean = false,
    val transcribesVideoAudioSeparately: Boolean = false,
    val contextWindow: Int? = null,
    internal val supportsStreamingTimings: Boolean = false,
)

internal class RemoteInferenceProgress(
    val chatId: Int?,
    val progress: LiveInferenceProgress,
    val requiresFinalValidation: Boolean = false,
) {
    val displayText = MutableStateFlow<String?>(null)
    private val displayRate = InferenceDisplayRate()
    private var lastDisplayedAtMs: Long? = null

    fun publishText(text: String, nowMs: Long) {
        if (text.isNotBlank() && text != displayText.value) {
            if (lastDisplayedAtMs == null) displayRate.sample(text, nowMs)
            lastDisplayedAtMs = nowMs
        }
        displayText.value = text
    }

    fun completedDisplayRate(): Double? = lastDisplayedAtMs?.let { displayRate.sample(displayText.value, it) }
}

private const val DEFAULT_LEMONADE_UNLOAD_EVENT_URL = ""
private fun Message.isWebSearchReply(): Boolean = !isSendbyMe && WEB_SEARCH_SOURCE_DELIMITER in message

private val modelHttpClient = serverHttpClient(connectTimeoutMs = 5_000, readTimeoutMs = 10_000)
private val inferenceHttpClient = serverHttpClient(connectTimeoutMs = 10_000, readTimeoutMs = 120_000)
private val longInferenceHttpClient = serverHttpClient(connectTimeoutMs = 10_000, readTimeoutMs = 300_000)
private val liveInferenceHttpClient = serverHttpClient(
    connectTimeoutMs = 10_000, readTimeoutMs = LiveAnswerTimeouts.REMOTE_TEXT.firstTextMs,
)
private val unloadEventClient = serverHttpClient(connectTimeoutMs = 2_000, readTimeoutMs = 3_000)
private val jsonMediaType = "application/json".toMediaType()

internal fun fetchAvailableModelsFromServer(
    baseUrl: String,
    provider: RemoteProvider = RemoteProvider.OLLAMA,
    strata: StrataConnectionSettings = StrataConnectionSettings(),
): List<ModelInfo> {
    if (provider.usesOpenAiCompatibleApi()) {
        return fetchOpenAiCompatibleModelsFromServer(baseUrl, provider, strata)
    }
    val normalized = requireNotNull(parseConnectionUrl(baseUrl)) { "接続先のURLを確認してください" }
    val request = Request.Builder().url("${normalized.toString().trimEnd('/')}/api/tags")
        .bearerToken(strata.apiKeyFor(baseUrl)).build()
    return modelHttpClient.newCall(request).execute().use { response ->
        val body = response.body?.string().orEmpty()
        if (!response.isSuccessful) {
            throw RemoteResponseException(RemoteResponseException.Reason.HTTP_ERROR, response.code)
        }
        val models = parseRemoteResponseJson(body).optJSONArray("models")
            ?: throw RemoteResponseException(RemoteResponseException.Reason.INVALID_JSON)
        List(models.length()) { index ->
            val name = models.optJSONObject(index)?.takeIf { it.has("name") }?.optString("name")
                ?: throw RemoteResponseException(RemoteResponseException.Reason.INVALID_JSON)
            ModelInfo(name)
        }
    }
}

internal fun fetchOpenAiCompatibleModelsFromServer(
    baseUrl: String,
    provider: RemoteProvider,
    strata: StrataConnectionSettings = StrataConnectionSettings(),
): List<ModelInfo> {
    val config = provider.toOpenAiCompatibleConfig(baseUrl, strata)
    val request = Request.Builder().url("${config.baseUrl}models").bearerToken(config.defaultApiKey).build()
    return modelHttpClient.newCall(request).execute().use { response ->
        val body = response.body?.string().orEmpty()
        if (!response.isSuccessful) {
            throw RemoteResponseException(RemoteResponseException.Reason.HTTP_ERROR, response.code)
        }
        parseOpenAiCompatibleModels(body, provider)
    }
}

internal fun buildLemonadeUnloadEventJson(modelName: String, source: String = "lami-android"): String =
    JSONObject()
        .put("model_name", modelName)
        .put("source", source)
        .toString()

internal fun notifyLemonadeUnloadEvent(
    modelName: String,
    eventUrl: String = DEFAULT_LEMONADE_UNLOAD_EVENT_URL,
): Boolean {
    if (modelName.isBlank() || eventUrl.isBlank()) return false
    val validation = validateUrlFormat(eventUrl)
    if (!validation.isValid) {
        Log.w("LemonadeUnload", "Ignored invalid unload event URL")
        return false
    }
    return try {
        val request = Request.Builder().url(validation.normalizedUrl).header("Accept", "application/json")
            .post(buildLemonadeUnloadEventJson(modelName).encodeToByteArray().toRequestBody(jsonMediaType))
            .build()
        unloadEventClient.newCall(request).execute().use { response ->
            if (response.isSuccessful) {
                Log.i("LemonadeUnload", "Sent unload event to bridge")
            } else {
                Log.w("LemonadeUnload", "Unload event bridge returned HTTP ${response.code}")
            }
            response.isSuccessful
        }
    } catch (error: Exception) {
        Log.w("LemonadeUnload", "Failed to notify unload event bridge: ${error.remoteFailureLogDetails()}")
        false
    }
}

class OllamaViewModel(
    private val chatRepository: ChatRepository,
    private val modelPreferenceRepository: ModelPreferenceRepository,
    private val settingsPreferences: SettingsPreferences,
    private val initialSelectedModel: String?,
    baseUrlFlow: StateFlow<String>,
    private val shouldAutoLoadModels: Boolean = true,
    initialChatLamiAvatarSizeDp: Int? = null,
    private val availableModelsFetcher: suspend (String, RemoteProvider) -> List<ModelInfo> = { baseUrl, provider ->
        withContext(Dispatchers.IO) {
            val profile = settingsPreferences.remoteProfileFor(baseUrl, provider)
            fetchAvailableModelsFromServer(baseUrl, profile.provider, profile.connection)
        }
    },
) : ViewModel() {
    private val _uiState: MutableStateFlow<UiState> =
        MutableStateFlow(UiState.Initial)
    val uiState: StateFlow<UiState> =
        _uiState.asStateFlow()
    private val _selectedModel = MutableStateFlow<String?>(null)
    val selectedModel: StateFlow<String?> = _selectedModel.asStateFlow()
    private val _lamiUiState =
        MutableStateFlow(LamiUiState(state = mapToLamiState(_uiState.value, _selectedModel.value)))
    val lamiUiState: StateFlow<LamiUiState> = _lamiUiState.asStateFlow()
    private val _lamiState = MutableStateFlow(_lamiUiState.value.state)
    val lamiState: StateFlow<LamiState> = _lamiState.asStateFlow()
    private val _lamiAnimationStatus =
        MutableStateFlow(mapToAnimationLamiStatus(_lamiState.value, _uiState.value, _selectedModel.value))
    val lamiAnimationStatus: StateFlow<LamiStatus> = _lamiAnimationStatus.asStateFlow()
    private val _animationEpochMs = MutableStateFlow(SystemClock.uptimeMillis())
    val animationEpochMs: StateFlow<Long> = _animationEpochMs.asStateFlow()
    private val _isTtsPlaying = MutableStateFlow(false)
    val isTtsPlaying: StateFlow<Boolean> = _isTtsPlaying.asStateFlow()
    private val _latestInferenceStats = MutableStateFlow<InferenceStats?>(null)
    val latestInferenceStats: StateFlow<InferenceStats?> = _latestInferenceStats.asStateFlow()
    private val _remoteInferenceProgress = MutableStateFlow<RemoteInferenceProgress?>(null)
    internal val remoteInferenceProgress = _remoteInferenceProgress.asStateFlow()
    @Volatile
    private var activeRemoteCall: Call<ResponseBody>? = null
    @Volatile
    private var activeOpenAiCompatibleCall: OkHttpCall? = null
    @Volatile
    private var activeRemoteRequestJob: Job? = null
    @Volatile
    private var remoteRequestGeneration: Long = 0L
    @Volatile
    private var markdownStreamingMode: MarkdownStreamingMode = MarkdownStreamingMode.DEFAULT
    @Volatile
    private var remoteProvider: RemoteProvider = RemoteProvider.OLLAMA
    private data class LemonadeUnloadTarget(val baseUrl: String, val mode: LemonadeAutoUnloadMode) {
        fun matches(pending: PendingLemonadeAutoUnload): Boolean =
            baseUrl == normalizeServerBaseUrl(pending.baseUrl) && mode == pending.mode
    }
    private data class ScheduledLemonadeUnload(
        val job: Job,
        val target: LemonadeUnloadTarget,
        val requestGeneration: Long,
    )
    private val scheduledLemonadeUnload = AtomicReference<ScheduledLemonadeUnload?>()
    // Serialize reservation reads and writes separately from the network transport.
    private val lemonadePendingMutex = Mutex()
    private val remoteTransportMutex = Mutex()
    private data class ModelSource(val baseUrl: String, val provider: RemoteProvider)
    private data class ModelDetailsKey(val source: ModelSource, val modelName: String)
    private data class RemoteModelDetails(
        val contextWindow: Int?,
        val capabilities: ModelInputCapabilities?,
    )

    // Access model details and their shared fetches on the main dispatcher.
    private val modelDetailsCache = mutableMapOf<ModelDetailsKey, RemoteModelDetails>()
    private val modelDetailsRequests = mutableMapOf<ModelDetailsKey, Deferred<Unit>>()
    private var latestInferenceStatsModelKey: ModelDetailsKey? = null
    private var availableModelsSource: ModelSource? = null
    private var modelLoadGeneration = 0L

    private fun currentModelSource() = ModelSource(baseUrl.value.trimEnd('/'), remoteProvider)

    private fun buildContextWindowCacheKey(modelName: String): ModelDetailsKey =
        ModelDetailsKey(currentModelSource(), modelName.trim())

    private val _chats = MutableStateFlow<List<Chat>>(emptyList())
    val chats: StateFlow<List<Chat>> = _chats
    private val emptyChatCleanupMutex = Mutex()
    private val scheduledEmptyChatDeletes = mutableMapOf<Int, Job>()
    private var initialEmptyChatCleanupDone = false
    private val _availableModels = MutableStateFlow<List<ModelInfo>>(emptyList())
    val availableModels: StateFlow<List<ModelInfo>> = _availableModels.asStateFlow()
    private val _isLoadingModels = MutableStateFlow(false)
    val isLoadingModels: StateFlow<Boolean> = _isLoadingModels.asStateFlow()
    val baseUrl: StateFlow<String> = baseUrlFlow
    // Eager StateFlows keep the saved settings available when a new chat destination is composed.
    internal val chatLamiAvatarSizeDp: StateFlow<Int?> = settingsPreferences.chatLamiAvatarSizeDpFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = initialChatLamiAvatarSizeDp,
    )
    internal val localModelRoutingSettings = settingsPreferences.localModelRoutingSettingsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = LocalModelRoutingSettings(),
    )
    val localBaseModelFilePath = settingsPreferences.localBaseModelFilePathFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = null,
    )
    val localBaseModelDisplayName = settingsPreferences.localBaseModelDisplayNameFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = null,
    )
    val localGenericModelFilePath = settingsPreferences.localGenericModelFilePathFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = null,
    )
    val localGenericModelDisplayName = settingsPreferences.localGenericModelDisplayNameFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = null,
    )
    val preferredBackendDryRunSetting = settingsPreferences.preferredBackendDryRunSettingFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = PreferredBackendDryRunSetting.DEFAULT,
    )
    val inferenceTarget = settingsPreferences.inferenceTargetFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = InferenceTarget.LOCAL,
    )

    init {
        applyInitialSelectedModel(initialSelectedModel)
        viewModelScope.launch {
            lamiUiState.collect { state ->
                _lamiState.value = state.state
            }
        }
        viewModelScope.launch {
            lamiUiState
                .map { it.state }
                .distinctUntilChanged()
                .collect {
                    if (!RuntimeFlags.shouldDisableContinuousAnimations()) {
                        _animationEpochMs.value = SystemClock.uptimeMillis()
                    }
                }
        }
        viewModelScope.launch {
            combine(lamiUiState, _uiState, _selectedModel, _isTtsPlaying) { lamiUiState, uiState, selectedModel, isTtsPlaying ->
                mapToAnimationLamiStatus(
                    lamiState = lamiUiState.state,
                    uiState = uiState,
                    selectedModel = selectedModel,
                    isTtsPlaying = isTtsPlaying,
                )
            }.collect { mappedStatus ->
                if (mappedStatus != _lamiAnimationStatus.value && !RuntimeFlags.shouldDisableContinuousAnimations()) {
                    _animationEpochMs.value = SystemClock.uptimeMillis()
                }
                _lamiAnimationStatus.value = mappedStatus
            }
        }
        viewModelScope.launch {
            chatRepository.allChats.collect {
                _chats.value = it
            }
        }
        viewModelScope.launch {
            chatRepository.interruptInFlightAssistantMessagesAfterRestart(
                processStartedAtEpochMs = PROCESS_STARTED_AT_EPOCH_MS,
            )
        }
        viewModelScope.launch {
            settingsPreferences.markdownStreamingModeFlow
                .distinctUntilChanged()
                .collect { mode ->
                    markdownStreamingMode = mode
                }
        }
        viewModelScope.launch {
            settingsPreferences.remoteProviderFlow
                .distinctUntilChanged()
                .collect { provider ->
                    remoteProvider = provider
                    updateAvailableModelsSource(currentModelSource())
                }
        }
        viewModelScope.launch {
            combine(baseUrl, settingsPreferences.remoteConnectionProfileFlow) { url, profile ->
                profile.lemonadeUnloadTarget(url)
            }.distinctUntilChanged().collect {
                reconcileLemonadeAutoUnload()
            }
        }
        if (shouldAutoLoadModels) {
            viewModelScope.launch {
                val remoteModelListSettings = settingsPreferences.remoteConnectionProfileFlow.map { profile ->
                    profile.provider to profile.connection
                }
                combine(baseUrl, settingsPreferences.inferenceTargetFlow, remoteModelListSettings) { url, target, remote ->
                    Triple(url, target, remote)
                }
                    .distinctUntilChanged()
                    .collectLatest { (url, target, remote) ->
                        remoteProvider = remote.first
                        if (target == InferenceTarget.SERVER && url.isNotBlank()) {
                            loadAvailableModels()
                        } else {
                            modelLoadGeneration += 1
                            updateAvailableModelsSource(currentModelSource())
                            _isLoadingModels.value = false
                        }
                    }
            }
        }
    }

    fun applyInitialSelectedModel(initialModelName: String? = null) {
        if (!initialModelName.isNullOrBlank()) {
            availableModelsSource = currentModelSource()
            _selectedModel.value = initialModelName
        }
    }

    internal fun observeChatHistory(chatId: Int) = chatRepository.observeChatHistory(chatId)

    suspend fun readHistoryBody(messageId: Int): String? = chatRepository.readHistoryBody(messageId)

    suspend fun getLatestMessagesByChatIds(chatIds: List<Int>): List<ChatLatestMessage> =
        chatRepository.getLatestMessagesByChatIds(chatIds)

    suspend fun insert(message: Message) {
        if (message.isSendbyMe) {
            chatRepository.insert(message)
        } else {
            chatRepository.insertAssistantMessageAndAutoTitle(message)
        }
    }

    suspend fun insertAssistantMessageAndReturnId(message: Message): Long {
        return if (message.isSendbyMe) {
            chatRepository.insert(message)
            message.messageID.toLong()
        } else {
            chatRepository.insertAssistantMessageAndAutoTitleAndReturnId(message)
        }
    }

    suspend fun updateMessage(message: Message) {
        chatRepository.updateMessage(message)
    }

    suspend fun getMessageById(messageId: Int): Message? {
        return chatRepository.getMessageById(messageId)
    }

    suspend fun insertMessage(message: Message) {
        chatRepository.insert(message)
    }

    internal suspend fun insertCompletedTurn(
        chatId: Int,
        prompt: String,
        reply: String,
        imageUri: String? = null,
        replySourceSummary: String? = null,
    ): Long = chatRepository.insertCompletedTurn(chatId, prompt, reply, imageUri, replySourceSummary)

    suspend fun markAssistantMessageGenerating(messageId: Int): Boolean =
        chatRepository.markAssistantMessageGenerating(messageId)

    suspend fun updateGeneratingAssistantMessageContent(messageId: Int, message: String): Boolean =
        chatRepository.updateGeneratingAssistantMessageContent(messageId, message)

    suspend fun completeAssistantMessage(messageId: Int, message: String, originalResponse: String? = null): Boolean =
        chatRepository.completeAssistantMessage(messageId, message, originalResponse = originalResponse)

    suspend fun cancelAssistantMessage(messageId: Int): Boolean =
        chatRepository.cancelAssistantMessage(messageId)

    suspend fun failAssistantMessage(messageId: Int, message: String? = null): Boolean =
        chatRepository.failAssistantMessage(messageId = messageId, message = message)

    fun insertChat(chat: Chat) {
        viewModelScope.launch {
            insertChatAndReturnId(chat)
        }
    }

    suspend fun insertChatAndReturnId(chat: Chat, displayOwner: Any? = null): Int = emptyChatCleanupMutex.withLock {
        if (displayOwner != null) {
            val claim = chatRepository.createDisplayedChat(chat, displayOwner)
            onChatDisplayed(claim)
            return@withLock claim.chatId
        }
        val chatId = chatRepository.newChat(chat)
        if (chat.titleSource == TitleSource.TEMP && isPlaceholderTitle(chat.title) && chatId > 0) {
            scheduleAutoDeleteForEmptyTempChat(chatId)
        }
        chatId
    }

    internal suspend fun retainDisplayedChat(owner: Any, chatId: Int): Boolean = emptyChatCleanupMutex.withLock {
        val claim = chatRepository.retainDisplayedChat(owner, chatId) ?: return@withLock false
        onChatDisplayed(claim)
        true
    }

    internal suspend fun awaitChatDeletion(chatId: Int) = chatRepository.awaitChatDeletion(chatId)

    internal suspend fun codexConversation(chatId: Int, context: Context?): CodexConversation? =
        chatRepository.getOrCreateCodexConversation(chatId)?.let { CodexConversation.from(it, context) }

    internal fun releaseDisplayedChat(owner: Any) = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
        // Compose can dispose a screen while the Activity's ViewModel is being cleared.
        withContext(NonCancellable) {
            emptyChatCleanupMutex.withLock {
                scheduleCleanupAfterDisplay(chatRepository.releaseDisplayedChat(owner))
            }
        }
    }

    private suspend fun onChatDisplayed(claim: DisplayedChatClaim) {
        scheduledEmptyChatDeletes.remove(claim.chatId)?.cancel()
        if (claim.previousChatId != claim.chatId) scheduleCleanupAfterDisplay(claim.previousChatId)

        // First restore the screen's saved chat, then collect unused placeholders from earlier sessions.
        if (!initialEmptyChatCleanupDone) {
            try {
                chatRepository.cleanupEmptyTempPlaceholderChats()
                initialEmptyChatCleanupDone = true
            } catch (failure: SQLiteException) {
                Log.w("LamiChat", "Empty chat cleanup failed", failure)
            }
        }
    }

    private fun scheduleCleanupAfterDisplay(chatId: Int?) {
        if (chatId != null) scheduleAutoDeleteForEmptyTempChat(chatId)
    }

    private fun scheduleAutoDeleteForEmptyTempChat(chatId: Int) {
        scheduledEmptyChatDeletes.remove(chatId)?.cancel()
        scheduledEmptyChatDeletes[chatId] = viewModelScope.launch {
            delay(AUTO_DELETE_DELAY_MS)
            emptyChatCleanupMutex.withLock {
                scheduledEmptyChatDeletes.remove(chatId)
                try {
                    // The repository checks all owners again under its cleanup lock.
                    chatRepository.deleteChatIfStillEmptyTempPlaceholder(chatId)
                } catch (failure: SQLiteException) {
                    Log.w("LamiChat", "Empty chat cleanup failed for chat $chatId", failure)
                }
            }
        }
    }

    private fun isPlaceholderTitle(title: String): Boolean {
        val normalizedTitle = title.trim().lowercase()
        return normalizedTitle.isEmpty() || normalizedTitle == "new chat" || normalizedTitle == "newchat"
    }

    fun resetUiState() {
        _uiState.value = UiState.Initial
    }

    fun onUserInteraction() {
        _lamiUiState.update {
            it.copy(lastInteractionTimeMs = System.currentTimeMillis())
        }
    }

    fun onPromptSubmitted() {
        _isTtsPlaying.value = false
        val now = System.currentTimeMillis()
        _lamiUiState.value = LamiUiState(state = LamiState.Thinking, lastInteractionTimeMs = now)
    }

    fun onTtsPlaybackChanged(isPlaying: Boolean) {
        _isTtsPlaying.value = isPlaying
    }

    fun stopTtsPlayback() {
        _isTtsPlaying.value = false
    }

    fun onResponseReceived(textLength: Int) {
        val now = System.currentTimeMillis()
        _lamiUiState.value = LamiUiState(state = LamiState.Speaking(textLength), lastInteractionTimeMs = now)
    }

    fun moveToIdleIfStale(referenceTimeMs: Long, idleTimeoutMs: Long) {
        _lamiUiState.update { current ->
            current.idleAfterTimeout(referenceTimeMs, idleTimeoutMs, System.currentTimeMillis())
        }
    }

    fun sendPrompt(prompt: String, model: String?, attachmentUri: Uri? = null, context: Context? = null, onAttachmentPrepared: ((String?) -> Unit)? = null, chatId: Int? = null) {
        val expectedBaseUrl = baseUrl.value
        viewModelScope.launch {
            sendPrompt(
                prompt = prompt,
                model = model,
                attachmentUris = listOfNotNull(attachmentUri),
                chatId = chatId,
                context = context,
                expectedBaseUrl = expectedBaseUrl,
                onAttachmentPrepared = onAttachmentPrepared?.let { callback ->
                    { prepared -> callback(prepared?.firstOrNull()) }
                },
            )
        }
    }

    suspend fun sendPrompt(
        prompt: String,
        model: String?,
        attachmentUris: List<Uri> = emptyList(),
        context: Context? = null,
        audioUri: Uri? = null,
        videoAttachmentUri: Uri? = null,
        includeVideoAudio: Boolean = false,
        replyContext: RetrievedReplyContext? = null,
        chatId: Int? = null,
        codexThreadSuffix: String = "",
        onAttachmentPrepared: ((List<String>?) -> Unit)? = null,
        onRequestPrepared: (suspend (List<String>?) -> Unit)? = null,
        includeHistory: Boolean = true,
        systemInstructions: String? = null,
        isLiveConversation: Boolean = false,
        expectedBaseUrl: String = baseUrl.value,
        onInferenceStarting: (suspend () -> Unit)? = null,
        onLiveAnswerRetry: (() -> Unit)? = null,
        userTextForDeviceTime: String? = prompt,
    ) {
        val job = currentCoroutineContext()[Job]
        if (activeRemoteRequestJob != null && activeRemoteRequestJob !== job) cancelRemoteRequest()
        activeRemoteRequestJob = job
        val requestGeneration = beginRemoteRequestGeneration()
        onPromptSubmitted()
        cancelScheduledLemonadeUnload()
        _uiState.value = UiState.Loading
        _latestInferenceStats.value = null
        _remoteInferenceProgress.value = null
        var prepared: RemoteChatAttachments? = null
        var attachmentsRetained = false
        var scheduleUnload: (() -> Unit)? = null
        try {
            lemonadePendingMutex.withLock {
                ensureRemoteRequestGenerationActive(requestGeneration)
                // The new request invalidates the record currently in DataStore, including
                // a write that was already in progress when the old job was cancelled.
                withContext(NonCancellable) {
                    settingsPreferences.clearPendingLemonadeAutoUnloadIf {
                        isRemoteRequestGenerationActive(requestGeneration)
                    }
                }
            }
            ensureRemoteRequestGenerationActive(requestGeneration)
            val activeBaseUrl = RetrofitClient.approvedBaseUrl(expectedBaseUrl)
            val profile = activeBaseUrl?.let { settingsPreferences.remoteProfileFor(it) }
            if (activeBaseUrl == null || profile == null || RetrofitClient.approvedBaseUrl(activeBaseUrl) == null) {
                onResponseReceived(SERVER_SELECTION_REQUIRED_MESSAGE.length)
                updateErrorState(SERVER_SELECTION_REQUIRED_MESSAGE)
                return
            }
            val activeRemoteProvider = profile.provider
            val codexSettings = profile.codex
            val codexEnabled = codexSettings.isActive(activeRemoteProvider)
            val allowsModelTools = replyContext?.allowsModelTools != false
            val useCodex = codexEnabled && !isLiveConversation && allowsModelTools
            val codexConversation = if (useCodex && chatId != null) codexConversation(chatId, context) else null
            val style = settingsPreferences.conversationStyleFlow.first().resolveForModel(profile.conversationStyleIdentity(activeBaseUrl, model))
            val conversationInstructions = if (codexEnabled && isLiveConversation) {
                listOfNotNull(systemInstructions, LIVE_SPECIFICATION_INSTRUCTIONS).joinToString("\n\n")
            } else NaturalConversationPolicy.forRemote(
                explicit = if (isLiveConversation && systemInstructions == LIVE_CONVERSATION_INSTRUCTIONS)
                    liveConversationInstructions(style, local = false) else systemInstructions,
                useCodex = useCodex,
                prompt = prompt,
                hasMediaOrContext = attachmentUris.isNotEmpty() || audioUri != null ||
                    videoAttachmentUri != null || replyContext != null,
                style = style,
            )
            val instructions = listOfNotNull(conversationInstructions, replyContext?.modelInstructions)
                .takeIf { it.isNotEmpty() }?.joinToString("\n\n")
            if (model == null) {
                onResponseReceived("Please Choose A model".length)
                _uiState.value = UiState.Success("Please Choose A model")
                return
            }
            check(activeRemoteProvider != RemoteProvider.CODEX) { "推論サービスを選び、CodexでPC作業をオンにしてください。" }
            check(!useCodex || videoAttachmentUri == null) {
                "動画を直接送る場合はCodexでのPC作業をオフにしてください。"
            }
            check(videoAttachmentUri == null || activeRemoteProvider == RemoteProvider.LEMONADE) {
                "動画は対応するLemonadeサーバーで送信できます。"
            }
            val apiKey = profile.connection.apiKeyFor(activeBaseUrl).orEmpty()
            val transport = if (useCodex) {
                check(codexSettings.isConfigured) { "設定画面でCodexのPC接続先と接続キーを登録してください。" }
                validateUrlFormat(codexSettings.connection.baseUrl, authenticated = true)
            } else {
                validateUrlFormat(activeBaseUrl, authenticated = apiKey.isNotBlank())
            }
            require(transport.isValid) { transport.errorMessage ?: SERVER_SELECTION_REQUIRED_MESSAGE }
            val nativeApi = when {
                useCodex || activeRemoteProvider.usesOpenAiCompatibleApi() -> null
                isLiveConversation -> RetrofitClient.forEndpoint(activeBaseUrl, apiKey, readTimeoutMs =
                    LiveAnswerTimeouts.forRemote(attachmentUris.isNotEmpty() || audioUri != null || videoAttachmentUri != null).firstTextMs)
                else -> RetrofitClient.forEndpoint(activeBaseUrl, apiKey)
            }
            val modelSource = ModelSource(activeBaseUrl.trimEnd('/'), activeRemoteProvider)
            val modelKey = ModelDetailsKey(modelSource, model.trim())
            if (attachmentUris.isNotEmpty() || audioUri != null || videoAttachmentUri != null) {
                val appContext = checkNotNull(context) { "添付ファイルを読み込めませんでした。" }.applicationContext
                withContext(Dispatchers.IO) {
                    prepared = RemoteChatAttachments.prepare(
                        appContext, attachmentUris, audioUri, videoAttachmentUri, includeVideoAudio,
                    )
                }
            }
            val basePrompt = when {
                videoAttachmentUri != null -> effectiveRemoteVideoPrompt(prompt)
                prompt.isBlank() -> NpuImageInputPolicy.effectivePrompt(
                    prompt,
                    hasImages = attachmentUris.isNotEmpty(),
                    hasAudio = audioUri != null,
                )
                else -> prompt
            }
            val audioFile = prepared?.audioFile
            val audioRoute = if (audioFile != null && !useCodex) {
                resolveRemoteAudioRoute(activeRemoteProvider, activeBaseUrl, profile.connection, model)
            } else {
                null
            }
            val useLocalTranscript = audioFile != null && (useCodex || audioRoute?.transcribeLocally == true)
            val transcript = if (useLocalTranscript) {
                transcribeRemoteAudioLocally(
                    checkNotNull(context).applicationContext,
                    checkNotNull(audioFile),
                    genericModelPath = localGenericModelFilePath.value,
                    npuModelPath = localBaseModelFilePath.value,
                )
            } else {
                null
            }
            val effectiveContextWindow = resolveEffectiveContextWindowForRequest(modelKey, profile.connection)
            val priorMessages = if (includeHistory) {
                chatId?.let {
                    chatRepository.getRecentModelMessages(
                        it, REMOTE_CHAT_HISTORY_MESSAGE_LIMIT, remoteChatHistoryByteLimit(effectiveContextWindow),
                    )
                }.orEmpty()
            } else {
                emptyList()
            }
            val deviceTimeUserText = userTextForDeviceTime.takeIf {
                allowsModelTools && priorMessages.none { message -> message.isWebSearchReply() }
            }
            val effectivePrompt = replyContext?.withUserPrompt(basePrompt) ?: basePrompt
            val preparedPrompt = when {
                transcript != null -> promptWithRemoteAudioTranscript(effectivePrompt, transcript)
                prepared?.includesExtractedVideoAudio == true -> promptWithExtractedVideoAudio(effectivePrompt)
                else -> effectivePrompt
            }
            val modelHistory = priorMessages.map { message ->
                val content = if (useCodex && message.isWebSearchReply()) {
                    "この応答はウェブ検索の結果に基づくため省略しました。"
                } else {
                    historyTextWithoutWebSearchSources(message.message, message.isSendbyMe)
                }
                message.copy(message = content)
            }
            val remoteTokenBudget = resolveRemoteChatTokenBudget(
                contextWindow = effectiveContextWindow,
                currentContent = instructions?.let { "$it\n\n$preparedPrompt" } ?: preparedPrompt,
                currentImageCount = prepared?.base64Images.orEmpty().size,
                history = modelHistory,
            )
            val remoteMessages = instructions?.let { listOf(OllamaChatMessage(role = "system", content = it)) }.orEmpty() + buildRemoteChatMessages(
                history = modelHistory,
                currentContent = preparedPrompt,
                currentImages = prepared?.base64Images.orEmpty(),
                inputTokenBudget = remoteTokenBudget.inputTokenBudget,
            )
            val encodedImages = prepared?.base64Images.orEmpty()
            val encodedAudio = prepared?.base64Audio?.takeUnless { useLocalTranscript }
            val encodedVideo = prepared?.base64Video
            val transcribeVideoAudio = activeRemoteProvider == RemoteProvider.LEMONADE &&
                prepared?.includesExtractedVideoAudio == true && encodedAudio != null &&
                availableModelsSource == modelSource &&
                _availableModels.value.any { it.name == model && it.transcribesVideoAudioSeparately }
            val preparedAttachmentUris = prepared?.savedUriStrings?.takeIf { it.isNotEmpty() }
            currentCoroutineContext().ensureActive()
            ensureRemoteRequestGenerationActive(requestGeneration)
            withContext(NonCancellable) {
                onRequestPrepared?.invoke(preparedAttachmentUris)
                attachmentsRetained = onRequestPrepared != null
                onAttachmentPrepared?.invoke(preparedAttachmentUris)
                attachmentsRetained = attachmentsRetained || onAttachmentPrepared != null
            }
            currentCoroutineContext().ensureActive()
            ensureRemoteRequestGenerationActive(requestGeneration)
            onInferenceStarting?.invoke()
            currentCoroutineContext().ensureActive()
            ensureRemoteRequestGenerationActive(requestGeneration)
            var progress = LiveInferenceProgress(SystemClock.elapsedRealtime())
            val requiresFinalValidation = replyContext?.requiresFinalValidation == true
            var requestProgress = RemoteInferenceProgress(chatId, progress, requiresFinalValidation)
            _remoteInferenceProgress.value = requestProgress
            if (activeRemoteProvider != RemoteProvider.OLLAMA) {
                withContext(Dispatchers.Main.immediate) {
                    getOrStartModelDetailsFetch(modelKey, profile.connection)
                }
            }
            suspend fun collectAnswer(attempt: LiveAnswerAttempt?): StreamingResult =
                if (nativeApi == null) {
                    val serverPrompt = if (transcribeVideoAudio) {
                        val videoTranscript = transcribeLemonadeVideoAudio(
                            activeBaseUrl, model, requireNotNull(encodedAudio), requestGeneration, profile.connection,
                        )
                        if (videoTranscript.equals(NO_SPEECH_TRANSCRIPT, ignoreCase = true)) {
                            "$effectivePrompt\n\n動画の音声から発話を聞き取れませんでした。"
                        } else {
                            "$effectivePrompt\n\n動画の音声の文字起こし\n$videoTranscript"
                        }
                    } else {
                        preparedPrompt
                    }
                    collectOpenAiCompatibleStreamingResponse(
                        baseUrl = activeBaseUrl,
                        provider = audioRoute?.provider ?: activeRemoteProvider,
                        model = model,
                        prompt = serverPrompt,
                        userTextForDeviceTime = deviceTimeUserText,
                        base64Images = encodedImages,
                        base64Wav = encodedAudio.takeUnless { transcribeVideoAudio },
                        base64Mp4 = encodedVideo,
                        includesExtractedVideoAudio = !transcribeVideoAudio && prepared?.includesExtractedVideoAudio == true,
                        history = remoteMessages.dropLast(1),
                        maxOutputTokens = remoteTokenBudget.effectiveOutputTokens,
                        requestGeneration = requestGeneration,
                        requestProgress = requestProgress,
                        codexConversation = codexConversation,
                        codexThreadSuffix = codexThreadSuffix,
                        codexSettings = codexSettings.takeIf { useCodex },
                        connectionSettings = profile.connection,
                        unloadMode = profile.unloadMode,
                        liveAttempt = attempt,
                    )
                } else {
                    val request = OllamaRequest(
                        model = model,
                        messages = remoteMessages,
                        stream = true,
                        options = OllamaOptions(numPredict = remoteTokenBudget.effectiveOutputTokens),
                        keepAlive = if (activeRemoteProvider == RemoteProvider.OLLAMA) profile.unloadMode.ollamaKeepAlive() else null,
                    )
                    collectStreamingResponse(nativeApi, request, requestGeneration, requestProgress, attempt)
                }
            val streamingResult = withContext(Dispatchers.IO) {
                remoteTransportMutex.withLock {
                    ensureRemoteRequestGenerationActive(requestGeneration)
                    if (isLiveConversation && !useCodex) generateLiveAnswer(
                        isCurrent = { isRemoteRequestGenerationActive(requestGeneration) },
                        timeouts = LiveAnswerTimeouts.forRemote(
                            hasMedia = encodedImages.isNotEmpty() || encodedAudio != null || encodedVideo != null,
                        ),
                        shouldRetry = { (it as? RemoteResponseException)?.reason != RemoteResponseException.Reason.GPU_BUSY },
                        onRetry = { failure ->
                            Log.w("OllamaError", "Retrying live answer after ${failure.javaClass.simpleName}")
                            progress = LiveInferenceProgress(SystemClock.elapsedRealtime())
                            requestProgress = RemoteInferenceProgress(chatId, progress, requiresFinalValidation)
                            _remoteInferenceProgress.value = requestProgress
                            onLiveAnswerRetry?.invoke()
                        },
                        cancelGeneration = {
                            if (isRemoteRequestGenerationActive(requestGeneration)) {
                                activeRemoteCall?.cancel()
                                activeOpenAiCompatibleCall?.cancel()
                            }
                        },
                        generate = ::collectAnswer,
                    ) else collectAnswer(null)
                }
            }
            ensureRemoteRequestGenerationActive(requestGeneration)
            val finalText = replyContext?.finalReply(streamingResult.text) ?: streamingResult.text
            if (finalText.isBlank()) {
                onResponseReceived(0)
                updateErrorState("Empty response")
            } else {
                val generationTimeMs = progress.elapsedMs(SystemClock.elapsedRealtime())
                val finalChunk = streamingResult.finalChunk
                val inputTokens = finalChunk?.promptEvalCount
                val outputTokens = finalChunk?.evalCount
                val totalTokens = if (inputTokens != null && outputTokens != null) {
                    inputTokens + outputTokens
                } else {
                    null
                }
                val tokensPerSecond = finalChunk?.decodeRate
                val inferenceTimeSec = finalChunk?.totalDurationNs
                    ?.takeIf { it > 0L }
                    ?.div(1_000_000_000.0)
                    ?: (generationTimeMs / 1000.0)

                val stats = InferenceStats(
                    modelName = finalChunk?.model ?: model,
                    inputTokens = inputTokens,
                    outputTokens = outputTokens,
                    totalTokens = totalTokens,
                    tokensPerSecond = tokensPerSecond,
                    charsPerSecond = requestProgress.completedDisplayRate(),
                    tokenCountMode = outputTokens?.let { "exact" },
                    inferenceTimeSec = inferenceTimeSec,
                    generationTimeMs = generationTimeMs,
                    totalDurationMs = generationTimeMs,
                    modelLoadDurationNs = finalChunk?.loadDurationNs,
                    promptEvalDurationNs = finalChunk?.promptEvalDurationNs,
                    generationDurationNs = finalChunk?.evalDurationNs,
                    evalDurationNs = finalChunk?.evalDurationNs,
                    finishReason = finalChunk?.doneReason,
                    // アプリ側計測値。Ollama usage の load_duration とは別指標として扱う。
                    timeToFirstTokenMs = streamingResult.timeToFirstTokenMs,
                    imageInputCount = attachmentUris.size,
                    contextTokensUsed = totalTokens,
                    // 旧命名互換（段階的移行用）。
                    model = finalChunk?.model ?: model,
                    modelLabel = finalChunk?.model ?: model,
                    completionTokens = outputTokens,
                    assistantUpdateCount = streamingResult.assistantUpdateCount,
                )
                withContext(Dispatchers.Main.immediate) {
                    ensureRemoteRequestGenerationActive(requestGeneration)
                    latestInferenceStatsModelKey = modelKey
                    _latestInferenceStats.value = stats.withModelContextWindow(modelKey)
                }
                ensureRemoteRequestGenerationActive(requestGeneration)
                _uiState.value = UiState.Success(
                    outputText = finalText,
                    codexReport = if (useCodex) streamingResult.codexReport?.takeUnless { requiresFinalValidation } ?: finalText else null,
                    codexSpeechText = streamingResult.codexSpeechText?.takeUnless { requiresFinalValidation },
                    codexHtmlManifest = streamingResult.codexHtmlManifest,
                    originalResponse = (streamingResult.originalResponse ?: streamingResult.text).takeUnless { it == finalText },
                    localWeatherMemory = (replyContext as? LocalReplyContext)?.turnMemory()?.encode(),
                )
                if (!useCodex && activeRemoteProvider == RemoteProvider.LEMONADE && profile.unloadMode.delayMs != null) {
                    scheduleUnload = {
                        scheduleLemonadeAutoUnloadIfNeeded(
                            baseUrl = activeBaseUrl,
                            modelName = finalChunk?.model ?: model,
                            requestGeneration = requestGeneration,
                            mode = profile.unloadMode,
                            connection = profile.connection,
                        )
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            Log.i("OllamaCancel", "Remote request cancelled")
            if (isRemoteRequestGenerationActive(requestGeneration)) {
                _latestInferenceStats.value = null
            }
            throw cancelled
        } catch (failure: Exception) {
            if (!isRemoteRequestGenerationActive(requestGeneration)) return
            val message = failure.message ?: "サーバーから応答を取得できませんでした。"
            Log.e("OllamaError", "Remote request failed: ${failure.remoteFailureLogDetails()}")
            onResponseReceived(message.length)
            _latestInferenceStats.value = null
            updateErrorState(message)
        } finally {
            if (!attachmentsRetained) prepared?.delete()
            if (isRemoteRequestGenerationActive(requestGeneration)) _remoteInferenceProgress.value = null
            if (activeRemoteRequestJob === job) activeRemoteRequestJob = null
            if (isRemoteRequestGenerationActive(requestGeneration) && job?.isCancelled != true) scheduleUnload?.invoke()
        }
    }

    internal fun hasActiveRemoteRequest(): Boolean = activeRemoteRequestJob?.isActive == true

    fun cancelRemoteRequest() {
        remoteRequestGeneration += 1
        cancelScheduledLemonadeUnload()
        val job = activeRemoteRequestJob
        val call = activeRemoteCall
        val compatibleCall = activeOpenAiCompatibleCall
        activeRemoteCall = null
        activeOpenAiCompatibleCall = null
        activeRemoteRequestJob = null
        job?.cancel()
        call?.cancel()
        compatibleCall?.cancel()
        _latestInferenceStats.value = null
        _remoteInferenceProgress.value = null
    }

    private fun beginRemoteRequestGeneration(): Long {
        remoteRequestGeneration += 1
        return remoteRequestGeneration
    }

    private fun isRemoteRequestGenerationActive(requestGeneration: Long): Boolean {
        return remoteRequestGeneration == requestGeneration
    }

    private fun ensureRemoteRequestGenerationActive(requestGeneration: Long) {
        if (!isRemoteRequestGenerationActive(requestGeneration) || activeRemoteRequestJob?.isCancelled == true) {
            throw CancellationException("remote request stopped")
        }
    }

    private fun collectStreamingResponse(
        api: OllamaApiService,
        request: OllamaRequest,
        requestGeneration: Long,
        requestProgress: RemoteInferenceProgress,
        liveAttempt: LiveAnswerAttempt?,
    ): StreamingResult {
        val progress = requestProgress.progress
        val call = api.generateTextStream(request)
        activeRemoteCall = call
        try {
            ensureRemoteRequestGenerationActive(requestGeneration)
            val response = call.execute()
            ensureRemoteRequestGenerationActive(requestGeneration)
            if (!response.isSuccessful) {
                val error = response.errorBody()?.use { it.string() }
                throw remoteHttpResponseException(response.code(), error)
            }

            val body = response.body() ?: throw RemoteResponseException(RemoteResponseException.Reason.EMPTY_RESPONSE)
            val activeMarkdownStreamingMode = markdownStreamingMode
            val streamAssembler = when (activeMarkdownStreamingMode) {
                MarkdownStreamingMode.LAMI_RECOVERY_V1 -> SafeMarkdownStreamAssembler()
                MarkdownStreamingMode.EDGE_GALLERY_COMPAT -> null
            }
            val edgeGalleryTextBuilder = StringBuilder()
            val originalResponse = StringBuilder()
            var doneReceived = false
            val streamingUiUpdateIntervalMs = 80L
            val priorityFlushChars = setOf('。', '、', '！', '？', '\n')
            var lastUiUpdateAtMs = 0L
            var latestFlushedText: String? = null
            var finalChunk: StreamChunk? = null
            var timeToFirstTokenMs: Long? = null
            var assistantUpdateCount = 0

            body.charStream().buffered().use { reader ->
                while (true) {
                    ensureRemoteRequestGenerationActive(requestGeneration)
                    val rawLine = reader.readLine() ?: break
                    ensureRemoteRequestGenerationActive(requestGeneration)
                    val line = rawLine.trim()
                    if (line.isEmpty()) {
                        continue
                    }
                    val chunk = parseStreamingChunk(line)
                    if (!chunk.text.isNullOrEmpty() || !chunk.reasoningText.isNullOrEmpty()) {
                        if (liveAttempt?.reportProgress() == false) throw CancellationException("live answer stopped")
                    }
                    chunk.decodeRate?.takeIf { it > 0.0 }?.let { progress.backendTokensPerSecond = it }
                    if (shouldCaptureFirstAssistantToken(timeToFirstTokenMs, chunk.text)) {
                        // assistant 本文の最初の非空トークン受信時刻をアプリ側で確定する。
                        timeToFirstTokenMs = progress.elapsedMs(SystemClock.elapsedRealtime())
                    }
                    val chunkText = chunk.text
                    if (chunkText != null) originalResponse.append(chunkText)
                    val shouldAppendChunk = when (activeMarkdownStreamingMode) {
                        MarkdownStreamingMode.LAMI_RECOVERY_V1 -> !chunkText.isNullOrBlank() ||
                            (!latestFlushedText.isNullOrBlank() && chunkText?.any { it == '\n' || it == '\r' } == true)
                        MarkdownStreamingMode.EDGE_GALLERY_COMPAT -> !chunkText.isNullOrEmpty()
                    }
                    if (shouldAppendChunk && chunkText != null) {
                        val currentText = when (activeMarkdownStreamingMode) {
                            // Streaming Markdown Recovery Engine v1: legacy safe markdown recovery path.
                            MarkdownStreamingMode.LAMI_RECOVERY_V1 -> {
                                val assembler = checkNotNull(streamAssembler)
                                assembler.appendChunk(chunkText)
                                assembler.buildDisplayText()
                            }
                            MarkdownStreamingMode.EDGE_GALLERY_COMPAT -> {
                                edgeGalleryTextBuilder.append(processEdgeGalleryCompatibleMarkdown(chunkText))
                                edgeGalleryTextBuilder.toString()
                            }
                        }
                        val nowMs = System.currentTimeMillis()
                        val isIntervalElapsed = nowMs - lastUiUpdateAtMs >= streamingUiUpdateIntervalMs
                        val endsWithPriorityChar =
                            chunkText.lastOrNull() in priorityFlushChars ||
                                currentText.lastOrNull() in priorityFlushChars
                        if ((isIntervalElapsed || endsWithPriorityChar) && latestFlushedText != currentText) {
                            ensureRemoteRequestGenerationActive(requestGeneration)
                            publishStreamingText(requestProgress, currentText, liveAttempt = liveAttempt)
                            assistantUpdateCount += 1
                            lastUiUpdateAtMs = nowMs
                            latestFlushedText = currentText
                        }
                    }
                    if (chunk.done) {
                        progress.complete(SystemClock.elapsedRealtime())
                        finalChunk = chunk
                        val currentText = when (activeMarkdownStreamingMode) {
                            MarkdownStreamingMode.LAMI_RECOVERY_V1 -> checkNotNull(streamAssembler).buildDisplayText()
                            MarkdownStreamingMode.EDGE_GALLERY_COMPAT -> edgeGalleryTextBuilder.toString()
                        }
                        if (currentText.isNotEmpty() && latestFlushedText != currentText) {
                            publishStreamingText(requestProgress, currentText, liveAttempt = liveAttempt)
                            assistantUpdateCount += 1
                            latestFlushedText = currentText
                        }
                        doneReceived = true
                        break
                    }
                }
            }
            if (!doneReceived) {
                throw RemoteResponseException(RemoteResponseException.Reason.INCOMPLETE_STREAM)
            }
            val finalizedTextForPersist = when (activeMarkdownStreamingMode) {
                // SafeMarkdownStreamAssembler の finalizeResult() は、保存に使ってよい最終本文を返す。
                MarkdownStreamingMode.LAMI_RECOVERY_V1 -> checkNotNull(streamAssembler).finalizeResult()
                MarkdownStreamingMode.EDGE_GALLERY_COMPAT -> edgeGalleryTextBuilder.toString().trim()
            }
            if (finalizedTextForPersist.isEmpty()) {
                throw RemoteResponseException(RemoteResponseException.Reason.EMPTY_RESPONSE)
            }
            if (latestFlushedText != finalizedTextForPersist) {
                ensureRemoteRequestGenerationActive(requestGeneration)
                publishStreamingText(requestProgress, finalizedTextForPersist, liveAttempt = liveAttempt)
                assistantUpdateCount += 1
            }
            return StreamingResult(
                text = finalizedTextForPersist,
                originalResponse = originalResponse.toString().trim().takeUnless { it == finalizedTextForPersist },
                finalChunk = finalChunk,
                timeToFirstTokenMs = timeToFirstTokenMs,
                assistantUpdateCount = assistantUpdateCount,
            )
        } catch (failure: IOException) {
            throw failure.toRemoteResponseException()
        } finally {
            if (activeRemoteCall === call) {
                activeRemoteCall = null
            }
        }
    }

    private suspend fun collectOpenAiCompatibleStreamingResponse(
        baseUrl: String,
        provider: RemoteProvider,
        model: String,
        prompt: String,
        userTextForDeviceTime: String?,
        base64Images: List<String>,
        base64Wav: String?,
        base64Mp4: String?,
        includesExtractedVideoAudio: Boolean,
        history: List<OllamaChatMessage>,
        maxOutputTokens: Int,
        requestGeneration: Long,
        requestProgress: RemoteInferenceProgress,
        codexConversation: CodexConversation? = null,
        codexThreadSuffix: String = "",
        codexSettings: CodexExecutionSettings? = null,
        connectionSettings: StrataConnectionSettings,
        unloadMode: LemonadeAutoUnloadMode,
        liveAttempt: LiveAnswerAttempt? = null,
    ): StreamingResult {
        val progress = requestProgress.progress
        val sourceConfig = provider.toOpenAiCompatibleConfig(baseUrl, connectionSettings)
        val request = buildOpenAiCompatibleChatRequest(
            model, prompt, base64Images, base64Wav, base64Mp4, includesExtractedVideoAudio,
        )
        val messages = JSONArray()
        for (message in history) messages.put(JSONObject().put("role", message.role).put("content", message.content))
        messages.put(request.getJSONArray("messages").getJSONObject(0))
        request.put("messages", messages).put("max_tokens", maxOutputTokens)
        if (codexSettings == null) provider.lmStudioIdleTtl(unloadMode)?.let { request.put("ttl", it) }
        if (codexSettings == null &&
            availableModelsSource == ModelSource(baseUrl.trimEnd('/'), provider) &&
            _availableModels.value.any { it.name == model && it.supportsStreamingTimings }
        ) {
            request.put("timings_per_token", true)
        }
        val config = if (codexSettings == null) {
            sourceConfig
        } else {
            val conversationId = codexConversation?.id?.plus(codexThreadSuffix)
            prepareCodexRequest(request, provider, sourceConfig, codexSettings, conversationId).also {
                if (codexConversation != null) attachLegacyCodexKeys(request, it, codexConversation, codexThreadSuffix)
            }
        }
        val transportProvider = if (codexSettings != null) RemoteProvider.CODEX else provider
        val deviceTimeSharing = settingsPreferences.strataDeviceTimeSharingFlow(baseUrl)
        val deviceTimeTool = if (transportProvider == RemoteProvider.STRATA &&
            userTextForDeviceTime?.let(::isExplicitDeviceTimeQuestion) == true && deviceTimeSharing.first()
        ) DeviceTimeTool() else null
        deviceTimeTool?.advertise(request)
        val textBuilder = StringBuilder()
        val codexSpeech = codexSettings?.let { CodexSpeechTranscript() }
        var finishReason: String
        var finalUsage: OpenAiCompatibleStreamUsage? = null
        var codexReport: String? = null
        var codexHtmlManifest: String? = null
        var responseModel: String? = null
        var timeToFirstTokenMs: Long? = null
        var assistantUpdateCount = 0
        var latestFlushedText: String? = null
        var lastUiUpdateAtMs = 0L
        val streamingUiUpdateIntervalMs = 80L
        val priorityFlushChars = setOf('。', '、', '！', '？', '\n')
        var deviceTimeSent = false

        while (true) {
            finishReason = withOpenAiCompatibleChatResponse(
                transportProvider, config, request, base64Mp4 != null, requestGeneration, liveAttempt,
            ) { responseStream ->
                var streamFinishReason: String? = null
                responseStream.bufferedReader().use { reader ->
                    while (true) {
                        ensureRemoteRequestGenerationActive(requestGeneration)
                        val rawLine = reader.readLine() ?: break
                        ensureRemoteRequestGenerationActive(requestGeneration)
                        val chunk = parseOpenAiCompatibleStreamingLine(rawLine) ?: continue
                        if (!chunk.text.isNullOrEmpty() || !chunk.reasoningText.isNullOrEmpty()) {
                            if (liveAttempt?.reportProgress() == false) throw CancellationException("live answer stopped")
                        }
                        chunk.usage?.let { usage ->
                            usage.decodeRate?.takeIf { it > 0.0 }?.let { progress.backendTokensPerSecond = it }
                        }
                        if (!deviceTimeSent && deviceTimeTool != null) {
                            chunk.toolCalls?.let(deviceTimeTool::collect)
                        }
                        responseModel = responseModel ?: chunk.model
                        val chunkText = chunk.text
                        if (!chunkText.isNullOrEmpty()) {
                            if (timeToFirstTokenMs == null) {
                                timeToFirstTokenMs = progress.elapsedMs(SystemClock.elapsedRealtime())
                            }
                            // JSON has decoded the transport escapes. Keep source literals intact
                            // in both direct-chat and Codex execution modes.
                            textBuilder.append(chunkText)
                            val codexSpeechUpdated = codexSpeech?.append(chunkText) == true
                            val currentText = textBuilder.toString()
                            val nowMs = System.currentTimeMillis()
                            val isIntervalElapsed = nowMs - lastUiUpdateAtMs >= streamingUiUpdateIntervalMs
                            val endsWithPriorityChar =
                                chunkText.lastOrNull() in priorityFlushChars || currentText.lastOrNull() in priorityFlushChars
                            if ((isIntervalElapsed || endsWithPriorityChar || codexSpeechUpdated) && latestFlushedText != currentText) {
                                ensureRemoteRequestGenerationActive(requestGeneration)
                                publishStreamingText(requestProgress, currentText, codexSpeechText = codexSpeech?.text, liveAttempt = liveAttempt)
                                assistantUpdateCount += 1
                                latestFlushedText = currentText
                                lastUiUpdateAtMs = nowMs
                            }
                        }
                        if (chunk.done) {
                            finalUsage = chunk.usage
                            codexReport = chunk.codexReport
                            if (codexSettings != null) {
                                codexHtmlManifest = CodexHtmlMessage.encode(config.baseUrl, chunk.codexHtmlArtifacts)
                            }
                            streamFinishReason = chunk.finishReason ?: "stop"
                            break
                        }
                    }
                }
                streamFinishReason ?: throw RemoteResponseException(RemoteResponseException.Reason.INCOMPLETE_STREAM)
            }
            if (deviceTimeTool == null || finishReason != "tool_calls") break
            if (deviceTimeSent) throw IOException("端末時刻スキルが繰り返し呼び出されました。")
            if (!deviceTimeSharing.first()) break
            ensureRemoteRequestGenerationActive(requestGeneration)
            deviceTimeTool.complete(request, textBuilder.toString())
            deviceTimeSent = true
            progress.backendTokensPerSecond = null
            if (textBuilder.isNotBlank()) textBuilder.append("\n\n")
        }
        progress.complete(SystemClock.elapsedRealtime())
        val finalText = textBuilder.toString().trim()
        if (finalText.isEmpty()) {
            throw RemoteResponseException(RemoteResponseException.Reason.EMPTY_RESPONSE)
        }
        if (latestFlushedText != finalText) {
            ensureRemoteRequestGenerationActive(requestGeneration)
            publishStreamingText(requestProgress, finalText, codexSpeechText = codexSpeech?.text, liveAttempt = liveAttempt)
            assistantUpdateCount += 1
        }
        return StreamingResult(
            text = finalText,
            finalChunk = StreamChunk(
                text = null,
                done = true,
                model = responseModel ?: model,
                doneReason = finishReason,
                evalCount = finalUsage?.outputTokens,
                evalDurationNs = finalUsage?.decodeDurationNs,
                decodeTokensPerSecond = finalUsage?.decodeTokensPerSecond,
                promptEvalCount = finalUsage?.inputTokens,
                promptEvalDurationNs = finalUsage?.promptDurationNs,
            ),
            timeToFirstTokenMs = timeToFirstTokenMs,
            assistantUpdateCount = assistantUpdateCount,
            codexReport = codexReport,
            codexSpeechText = codexSpeech?.finish(codexReport),
            codexHtmlManifest = codexHtmlManifest,
        )
    }

    private fun publishStreamingText(
        requestProgress: RemoteInferenceProgress,
        text: String,
        codexSpeechText: String? = null,
        liveAttempt: LiveAnswerAttempt? = null,
    ) {
        if (liveAttempt != null && (text.isBlank() || !liveAttempt.publishText())) return
        if (requestProgress.requiresFinalValidation) return
        requestProgress.publishText(text, SystemClock.elapsedRealtime())
        onResponseReceived(text.length)
        _uiState.value = UiState.Streaming(text, isCodex = codexSpeechText != null, codexSpeechText = codexSpeechText)
    }

    private fun transcribeLemonadeVideoAudio(
        baseUrl: String,
        model: String,
        base64Wav: String,
        requestGeneration: Long,
        connection: StrataConnectionSettings,
    ): String {
        val request = buildLemonadeVideoAudioTranscriptionRequest(model, base64Wav)
        return withOpenAiCompatibleChatResponse(
            RemoteProvider.LEMONADE, RemoteProvider.LEMONADE.toOpenAiCompatibleConfig(baseUrl, connection),
            request, hasVideo = false, requestGeneration,
        ) { stream ->
            val response = parseRemoteResponseJson(stream.bufferedReader().readText())
            if (!response.isNull("error")) throw RemoteResponseException(RemoteResponseException.Reason.SERVER_ERROR)
            ensureRemoteRequestGenerationActive(requestGeneration)
            val choice = response.optJSONArray("choices")?.optJSONObject(0)
            val transcript = choice?.optJSONObject("message")?.opt("content") as? String
            transcript?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw RemoteResponseException(RemoteResponseException.Reason.EMPTY_TRANSCRIPT)
        }
    }

    private fun <T> withOpenAiCompatibleChatResponse(
        provider: RemoteProvider,
        config: OpenAiCompatibleConfig,
        request: JSONObject,
        hasVideo: Boolean,
        requestGeneration: Long,
        liveAttempt: LiveAnswerAttempt? = null,
        readResponse: (java.io.InputStream) -> T,
    ): T {
        ensureRemoteRequestGenerationActive(requestGeneration)
        val client = when {
            liveAttempt?.timeouts == LiveAnswerTimeouts.REMOTE_MEDIA -> longInferenceHttpClient
            liveAttempt != null -> liveInferenceHttpClient
            provider.usesConnectionApiKey() -> longInferenceHttpClient
            else -> inferenceHttpClient
        }
        val call = client.newCall(
            Request.Builder().url("${config.baseUrl}chat/completions").bearerToken(config.defaultApiKey)
                .post(request.toString().encodeToByteArray().toRequestBody(jsonMediaType)).build(),
        )
        activeOpenAiCompatibleCall = call
        try {
            ensureRemoteRequestGenerationActive(requestGeneration)
            if (liveAttempt?.isCurrent?.invoke() == false) throw CancellationException("live answer stopped")
            return call.execute().use { response ->
                ensureRemoteRequestGenerationActive(requestGeneration)
                if (response.isSuccessful) {
                    return@use readResponse(response.body?.byteStream() ?: throw RemoteResponseException(RemoteResponseException.Reason.EMPTY_RESPONSE))
                }
                val error = response.body?.string().orEmpty()
                if (hasVideo && response.code in 400..499 &&
                    (error.contains("video input is not supported", ignoreCase = true) ||
                        error.contains("unsupported content[].type", ignoreCase = true) ||
                        error.contains("video decoding is not supported", ignoreCase = true))
                ) {
                    throw RemoteResponseException(RemoteResponseException.Reason.VIDEO_UNSUPPORTED, response.code)
                }
                throw remoteHttpResponseException(response.code, error)
            }
        } catch (failure: IOException) {
            throw failure.toRemoteResponseException()
        } finally {
            if (activeOpenAiCompatibleCall === call) activeOpenAiCompatibleCall = null
        }
    }

    private fun cancelScheduledLemonadeUnload() {
        scheduledLemonadeUnload.getAndSet(null)?.job?.cancel()
    }

    private fun launchScheduledLemonadeUnload(
        target: LemonadeUnloadTarget,
        requestGeneration: Long,
        work: suspend (ScheduledLemonadeUnload) -> Unit,
    ) {
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val scheduled = scheduledLemonadeUnload.get()
                ?.takeIf { it.job === currentCoroutineContext()[Job] } ?: return@launch
            try {
                work(scheduled)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w("LemonadeUnload", "Auto-unload failed: ${failure.remoteFailureLogDetails()}")
            } finally {
                scheduledLemonadeUnload.compareAndSet(scheduled, null)
            }
        }
        val candidate = ScheduledLemonadeUnload(job, target, requestGeneration)
        while (isRemoteRequestGenerationActive(requestGeneration) && !hasActiveRemoteRequest()) {
            val previous = scheduledLemonadeUnload.get()
            if (previous != null && previous.requestGeneration >= requestGeneration) break
            if (scheduledLemonadeUnload.compareAndSet(previous, candidate)) {
                previous?.job?.cancel()
                if (!job.start()) scheduledLemonadeUnload.compareAndSet(candidate, null)
                return
            }
        }
        job.cancel()
    }

    private fun RemoteConnectionProfile.lemonadeUnloadTarget(selectedUrl: String): LemonadeUnloadTarget? {
        if (provider != RemoteProvider.LEMONADE || unloadMode.delayMs == null) return null
        // A registered endpoint includes its URL in the same profile as its provider
        // and mode. The legacy profile uses the already selected URL.
        val url = normalizeServerBaseUrl(
            connection.baseUrl.ifBlank { selectedUrl }, authenticated = connection.apiKey.isNotBlank(),
        ) ?: return null
        return LemonadeUnloadTarget(url, unloadMode)
    }

    private fun isLemonadeUnloadCurrent(scheduled: ScheduledLemonadeUnload): Boolean =
        scheduledLemonadeUnload.get() === scheduled && scheduled.job.isActive &&
            isRemoteRequestGenerationActive(scheduled.requestGeneration) && !hasActiveRemoteRequest() &&
            normalizeServerBaseUrl(baseUrl.value) == scheduled.target.baseUrl

    private suspend fun currentLemonadeUnloadProfile(
        scheduled: ScheduledLemonadeUnload,
        pending: PendingLemonadeAutoUnload? = null,
    ): RemoteConnectionProfile? {
        if (!isLemonadeUnloadCurrent(scheduled)) return null
        if (pending != null && pending.mode.delayMs != 0L &&
            settingsPreferences.getPendingLemonadeAutoUnloadOrNull() != pending
        ) return null
        val profile = settingsPreferences.remoteConnectionProfileFlow.first()
        return profile.takeIf {
            it.lemonadeUnloadTarget(baseUrl.value) == scheduled.target && isLemonadeUnloadCurrent(scheduled)
        }
    }

    private suspend fun reconcileLemonadeAutoUnload() = lemonadePendingMutex.withLock {
        val pending = settingsPreferences.getPendingLemonadeAutoUnloadOrNull()
        val scheduled = scheduledLemonadeUnload.get()
        // Flow emissions are a trigger. Inspect the latest complete profile inside
        // the reservation lock, so delayed collectors cannot apply stale settings.
        val target = settingsPreferences.remoteConnectionProfileFlow.first().lemonadeUnloadTarget(baseUrl.value)
        if (scheduled != null && scheduled.target != target &&
            scheduledLemonadeUnload.compareAndSet(scheduled, null)
        ) {
            scheduled.job.cancel()
        }
        if (pending == null) return@withLock
        if (target == null || !target.matches(pending) || pending.expectedLastUse == null || pending.mode.delayMs == 0L) {
            settingsPreferences.clearPendingLemonadeAutoUnload(pending)
            return@withLock
        }
        // Only startup can restore a saved reservation. A request in this ViewModel
        // clears the previous reservation and owns any replacement it schedules.
        if (remoteRequestGeneration == 0L) {
            launchScheduledLemonadeUnload(target, 0L) { restored ->
                delay((pending.deadlineEpochMs - System.currentTimeMillis()).coerceAtLeast(0))
                runLemonadeAutoUnload(pending, restored)
            }
        }
    }

    private fun scheduleLemonadeAutoUnloadIfNeeded(
        baseUrl: String,
        modelName: String?,
        requestGeneration: Long,
        mode: LemonadeAutoUnloadMode,
        connection: StrataConnectionSettings,
    ) {
        val delayMs = mode.delayMs ?: return
        val targetModel = modelName?.takeIf { it.isNotBlank() } ?: return
        val targetUrl = normalizeServerBaseUrl(baseUrl, authenticated = connection.apiKey.isNotBlank()) ?: return
        val target = LemonadeUnloadTarget(targetUrl, mode)
        launchScheduledLemonadeUnload(target, requestGeneration) { scheduled ->
            val profile = currentLemonadeUnloadProfile(scheduled) ?: return@launchScheduledLemonadeUnload
            if (profile.connection != connection) return@launchScheduledLemonadeUnload
            val lastUse = if (delayMs == 0L) null else try {
                RemoteModelRelease(RemoteProvider.LEMONADE, baseUrl, connection)
                    .models().firstOrNull { it.id == targetModel }?.lastUsed ?: return@launchScheduledLemonadeUnload
            } catch (error: IOException) {
                Log.w("LemonadeUnload", "Failed to capture model state: ${error.remoteFailureLogDetails()}")
                return@launchScheduledLemonadeUnload
            }
            if (!isLemonadeUnloadCurrent(scheduled)) return@launchScheduledLemonadeUnload
            val pending = PendingLemonadeAutoUnload(
                baseUrl = baseUrl, targetModel = targetModel, mode = mode,
                deadlineEpochMs = System.currentTimeMillis() + delayMs, expectedLastUse = lastUse,
                reservationId = UUID.randomUUID().toString(),
            )
            if (delayMs > 0L) {
                val saved = lemonadePendingMutex.withLock {
                    if (!isLemonadeUnloadCurrent(scheduled)) return@withLock false
                    // Let an in-progress transaction finish before releasing the mutex.
                    // A newer request or invalidation can then remove its actual result.
                    withContext(NonCancellable) {
                        settingsPreferences.savePendingLemonadeAutoUnload(pending) { stored, current ->
                            stored == null && current.lemonadeUnloadTarget(this@OllamaViewModel.baseUrl.value) == target &&
                                current.connection == connection && isLemonadeUnloadCurrent(scheduled)
                        }
                    }
                }
                if (!saved) return@launchScheduledLemonadeUnload
            }
            delay((pending.deadlineEpochMs - System.currentTimeMillis()).coerceAtLeast(0))
            runLemonadeAutoUnload(pending, scheduled)
        }
    }

    private suspend fun runLemonadeAutoUnload(
        pending: PendingLemonadeAutoUnload,
        scheduled: ScheduledLemonadeUnload,
    ) {
        var admitted = false
        var preserveReservation = false
        try {
            remoteTransportMutex.withLock transport@{
                val profile = lemonadePendingMutex.withLock {
                    currentLemonadeUnloadProfile(scheduled, pending)
                } ?: return@transport
                RemoteModelRelease(profile.provider, pending.baseUrl, profile.connection).release(
                    pending.targetModel, pending.expectedLastUse,
                    allowRelease = {
                        lemonadePendingMutex.withLock admission@{
                            if (!isLemonadeUnloadCurrent(scheduled)) return@admission false
                            fun admit(current: RemoteConnectionProfile): Boolean =
                                current.lemonadeUnloadTarget(baseUrl.value) == scheduled.target &&
                                    current.connection == profile.connection && isLemonadeUnloadCurrent(scheduled) &&
                                    scheduledLemonadeUnload.compareAndSet(scheduled, null)
                            // Consume a delayed reservation and admit the POST in the
                            // same DataStore transaction. A later inference still waits
                            // on the transport lock once admission succeeds.
                            admitted = if (pending.mode.delayMs == 0L) {
                                admit(settingsPreferences.remoteConnectionProfileFlow.first())
                            } else {
                                withContext(NonCancellable) {
                                    settingsPreferences.consumePendingLemonadeAutoUnload(pending, ::admit)
                                }
                            }
                            admitted
                        }
                    },
                )
            }
        } catch (cancelled: CancellationException) {
            // A restart during a health check can resume a still-valid durable
            // reservation. New inference and settings changes invalidate it themselves.
            preserveReservation = !admitted
            throw cancelled
        } catch (error: IOException) {
            Log.w("LemonadeUnload", "Failed to auto-unload Lemonade model: ${error.remoteFailureLogDetails()}")
        } catch (error: IllegalStateException) {
            Log.i("LemonadeUnload", "Auto-unload skipped: ${error.remoteFailureLogDetails()}")
        } finally {
            if (pending.mode.delayMs != 0L && !preserveReservation) {
                withContext(NonCancellable) {
                    lemonadePendingMutex.withLock {
                        settingsPreferences.clearPendingLemonadeAutoUnload(pending)
                    }
                }
            }
        }
    }

    override fun onCleared() {
        cancelScheduledLemonadeUnload()
        cancelRemoteRequest()
        super.onCleared()
    }

    private class SafeMarkdownStreamAssembler(
        private val streamingCodePlaceholder: String = "コード生成中…",
    ) {
        companion object {
            private const val PY_REPAIR_LOG_TAG = "PY_REPAIR"
        }
        private val confirmedText = StringBuilder()
        private val pendingCodeBlock = StringBuilder()
        private val pendingLine = StringBuilder()
        private var insideCodeBlock = false

        fun appendChunk(rawChunk: String) {
            val normalizedChunk = normalizeChunk(rawChunk)
            if (normalizedChunk.isEmpty()) return
            pendingLine.append(normalizedChunk)
            drainCompleteLines()
            flushSafeInlineText()
        }

        fun buildDisplayText(): String {
            if (!insideCodeBlock) return confirmedText.toString()
            val base = confirmedText.toString().trimEnd('\n')
            return if (base.isEmpty()) streamingCodePlaceholder else "$base\n$streamingCodePlaceholder"
        }

        fun finalizeResult(): String {
            if (insideCodeBlock) {
                if (pendingLine.isNotEmpty()) {
                    pendingCodeBlock.append(pendingLine)
                    pendingLine.clear()
                }
                if (pendingCodeBlock.isNotEmpty() && !pendingCodeBlock.endsWith("\n")) {
                    pendingCodeBlock.append('\n')
                }
                pendingCodeBlock.append("```")
                confirmedText.append(pendingCodeBlock)
                pendingCodeBlock.clear()
                insideCodeBlock = false
            } else if (pendingLine.isNotEmpty()) {
                confirmedText.append(pendingLine)
                pendingLine.clear()
            }
            val preRepairText = confirmedText.toString()
            val repairedText = repairPythonCodeBlocks(preRepairText)
            Log.d(
                PY_REPAIR_LOG_TAG,
                "PY_REPAIR final: inputLength=${preRepairText.length}, outputLength=${repairedText.length}, " +
                    "changed=${repairedText != preRepairText}",
            )
            return repairedText
        }

        private fun repairPythonCodeBlocks(markdown: String): String {
            if (!markdown.contains("```")) return markdown
            val lines = markdown.split('\n')
            if (lines.isEmpty()) return markdown

            val rebuilt = StringBuilder(markdown.length + 32)
            var index = 0
            while (index < lines.size) {
                val pythonFenceMatch = resolvePythonFenceOpening(lines, index)
                if (pythonFenceMatch == null) {
                    val currentLine = lines[index]
                    rebuilt.append(currentLine)
                    if (index < lines.lastIndex) rebuilt.append('\n')
                    index += 1
                    continue
                }
                val currentLine = lines[index]
                val openingFenceLine = if (pythonFenceMatch.fromBareFencePattern) {
                    normalizeBarePythonFenceLine(currentLine)
                } else {
                    currentLine
                }
                rebuilt.append(openingFenceLine)
                if (index < lines.lastIndex) rebuilt.append('\n')
                index = pythonFenceMatch.bodyStartIndex

                val bodyBuilder = StringBuilder()
                while (index < lines.size && !isFenceLine(lines[index])) {
                    bodyBuilder.append(lines[index])
                    if (index < lines.lastIndex) bodyBuilder.append('\n')
                    index += 1
                }
                rebuilt.append(repairPythonBlockBody(bodyBuilder.toString()))

                if (index < lines.size) {
                    rebuilt.append(lines[index])
                    if (index < lines.lastIndex) rebuilt.append('\n')
                    index += 1
                }
            }
            return rebuilt.toString()
        }

        private data class PythonFenceMatch(
            val bodyStartIndex: Int,
            val fromBareFencePattern: Boolean,
        )

        private fun resolvePythonFenceOpening(lines: List<String>, index: Int): PythonFenceMatch? {
            val currentLine = lines[index]
            if (isPythonFenceOpeningLine(currentLine)) {
                return PythonFenceMatch(bodyStartIndex = index + 1, fromBareFencePattern = false)
            }
            if (!isBareFenceLine(currentLine)) return null
            val nextIndex = index + 1
            if (nextIndex >= lines.size) return null
            if (!isPythonLanguageOnlyLine(lines[nextIndex])) return null
            return PythonFenceMatch(bodyStartIndex = nextIndex + 1, fromBareFencePattern = true)
        }

        private fun isPythonFenceOpeningLine(line: String): Boolean {
            val withoutIndent = line.trimStart(' ', '\t')
            if (!withoutIndent.startsWith("```")) return false
            val rawSuffix = withoutIndent.removePrefix("```").trim()
            if (rawSuffix.isEmpty()) return false
            val languageToken = rawSuffix.substringBefore(' ').lowercase(Locale.ROOT)
            return languageToken == "python" || languageToken == "py"
        }

        private fun isBareFenceLine(line: String): Boolean {
            val withoutIndent = line.trimStart(' ', '\t')
            if (!withoutIndent.startsWith("```")) return false
            return withoutIndent.removePrefix("```").trim().isEmpty()
        }

        private fun isPythonLanguageOnlyLine(line: String): Boolean {
            val trimmed = line.trim().lowercase(Locale.ROOT)
            return trimmed == "python" || trimmed == "py"
        }

        private fun normalizeBarePythonFenceLine(line: String): String {
            val withoutIndent = line.trimStart(' ', '\t')
            val indentLength = line.length - withoutIndent.length
            val indent = line.substring(0, indentLength)
            return "${indent}```python"
        }

        private fun repairPythonBlockBody(body: String): String {
            if (body.isEmpty()) return body
            val lines = body.split('\n')
            if (lines.isEmpty()) return body
            val repairedLines = mutableListOf<String>()
            var index = 0
            while (index < lines.size) {
                var line = lines[index]
                val nextLine = lines.getOrNull(index + 1)
                val splitResult = splitCommentFragmentAndCode(line)
                line = splitResult.line
                if (splitResult.extractedComment != null) {
                    repairedLines.add(line)
                    repairedLines.add(splitResult.extractedComment)
                    index += 1
                    continue
                }
                if (line.trimStart().startsWith("#")) {
                    val merged = mergeCommentBlocks(lines, index)
                    repairedLines.addAll(normalizeCommentLines(merged.comments))
                    index = merged.nextIndex
                    continue
                }
                val repairedLine = repairPythonCodeLine(line, nextLine)
                repairedLines.add(repairedLine)
                index += 1
            }
            return repairedLines.joinToString("\n")
        }

        private fun repairPythonCodeLine(line: String, nextLine: String?): String {
            var repaired = line
            repaired = repaired.replace(
                Regex("^\\s*\\(([^)]{1,20})\\)([A-Za-z_][A-Za-z0-9_]*\\s*=.*)$"),
                "# （$1）\n$2",
            )
            if (repaired.trimStart().startsWith("---") && repaired.contains("pygame.")) {
                repaired = repaired.trimStart().removePrefix("---").trimStart()
            }
            repaired = repaired.replace(Regex("(?<!\\S)(import\\s+[\\w.]+)import\\s+"), "$1\nimport ")
            repaired = repaired.replace(
                Regex("(?<=[\\]\"'A-Za-z_0-9\\)])\\s*#\\s*(\\S.*)$"),
                "\n# $1",
            )
            repaired = repaired.replace(
                Regex("(\\b(?:True|False|None)\\b|\\d)([A-Za-z_][A-Za-z0-9_]*\\s*=)"),
                "$1\n$2",
            )
            repaired = repaired.replace(
                Regex("(?<=\\))(?=(?:[A-Za-z_][A-Za-z0-9_]*\\s*=|pygame\\.))"),
                "\n",
            )
            repaired = repaired.replace(
                Regex("(?<=\\])(for|if|while|with|return|pass|break|continue)\\b"),
                "\n$1",
            )
            repaired = repaired.replace(
                Regex("(?<=[^\\s=<>!])=(?=[^=\\s])"),
                " = ",
            )
            repaired = repaired.replace(Regex("(?<=\\d),(?=\\d)"), ", ")
            repaired = repaired.replace(Regex("(?<=\\S),(?=\\S)"), ", ")
            if (nextLine != null && isCommentFragment(nextLine.trim())) {
                repaired = repaired.replace(Regex("\\s+#\\s*$"), "")
            }
            return repaired
        }

        private data class MergedCommentResult(
            val comments: List<String>,
            val nextIndex: Int,
        )

        private data class SplitCommentCodeResult(
            val line: String,
            val extractedComment: String? = null,
        )

        private fun mergeCommentBlocks(lines: List<String>, startIndex: Int): MergedCommentResult {
            val comments = mutableListOf<String>()
            var index = startIndex
            while (index < lines.size) {
                val current = lines[index]
                val trimmed = current.trim()
                if (trimmed.isEmpty()) break
                if (trimmed.startsWith("#")) {
                    comments.add(current)
                    index += 1
                    continue
                }
                if (!isCommentFragment(trimmed)) break
                comments.add("# $trimmed")
                index += 1
            }
            return MergedCommentResult(comments = comments, nextIndex = index)
        }

        private fun splitCommentFragmentAndCode(line: String): SplitCommentCodeResult {
            val trimmed = line.trimStart()
            if (!trimmed.startsWith("#")) return SplitCommentCodeResult(line = line)
            val match = Regex("^(\\s*#\\s*[^=]+?)([A-Za-z_][A-Za-z0-9_]*\\s*=.*)$").find(line)
            if (match != null) {
                val commentLine = normalizePlainComment(match.groupValues[1])
                val codeLine = match.groupValues[2].trimStart()
                return SplitCommentCodeResult(line = commentLine, extractedComment = codeLine)
            }
            return SplitCommentCodeResult(line = line)
        }

        private fun normalizeCommentLines(lines: List<String>): List<String> {
            if (lines.isEmpty()) return lines
            val rebuilt = mutableListOf<String>()
            var index = 0
            while (index < lines.size) {
                val current = lines[index]
                val trimmed = current.trim()
                if (!trimmed.startsWith("#")) {
                    rebuilt.add(current)
                    index += 1
                    continue
                }
                val rawContent = trimmed.removePrefix("#").trim()
                if (rawContent.replace(" ", "").contains("パラメータ---パドル")) {
                    rebuilt.add("# --- ゲームオブジェクトのパラメータ ---")
                    rebuilt.add("# パドル（プレイヤー）")
                    index += 1
                    continue
                }
                if (!rawContent.contains("---") && isCommentFragment(rawContent)) {
                    val mergedContent = StringBuilder(rawContent)
                    var cursor = index + 1
                    while (cursor < lines.size) {
                        val nextContent = lines[cursor].trim().removePrefix("#").trim()
                        if (nextContent.isEmpty() || nextContent.contains("---") || !isCommentFragment(nextContent)) break
                        mergedContent.append(nextContent)
                        cursor += 1
                    }
                    rebuilt.add(normalizePlainComment("# ${mergedContent.toString()}"))
                    index = cursor
                    continue
                }
                val normalized = if (trimmed.contains("---")) normalizeDashComment(current) else normalizePlainComment(current)
                rebuilt.add(normalized)
                index += 1
            }
            return rebuilt
        }

        private fun normalizeDashComment(line: String): String {
            var normalized = line.replace(Regex("^(\\s*)#\\s*"), "$1# ")
            normalized = normalized.replace(Regex("\\s*---\\s*"), " --- ")
            normalized = normalized.replace(Regex("\\s{2,}"), " ").trimEnd()
            if (!normalized.trimStart().startsWith("#")) {
                normalized = "# ${normalized.trim()}"
            }
            return normalized
        }

        private fun normalizePlainComment(line: String): String {
            val trimmed = line.trim()
            val content = trimmed.removePrefix("#").trim()
            val merged = content
                .replace(Regex("\\s+"), " ")
                .replace(Regex("\\(\\s*"), "（")
                .replace(Regex("\\s*\\)"), "）")
            return "# $merged"
        }

        private fun isCommentFragment(text: String): Boolean {
            if (text.isEmpty()) return false
            if (looksLikeCodeLine(text)) return false
            if (text.length > 18) return false
            return containsJapanese(text) || text.all { it == '-' || it.isWhitespace() }
        }

        private fun containsJapanese(text: String): Boolean {
            return text.any {
                Character.UnicodeBlock.of(it) == Character.UnicodeBlock.HIRAGANA ||
                    Character.UnicodeBlock.of(it) == Character.UnicodeBlock.KATAKANA ||
                    Character.UnicodeBlock.of(it) == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS
            }
        }

        private fun looksLikeCodeLine(text: String): Boolean {
            if (text.contains(Regex("[=\\[\\]{}():]"))) return true
            if (text.startsWith("import ")) return true
            if (text.startsWith("from ")) return true
            if (text.startsWith("for ") || text.startsWith("if ") || text.startsWith("while ")) return true
            return false
        }

        private fun drainCompleteLines() {
            while (true) {
                val newlineIndex = pendingLine.indexOf("\n")
                if (newlineIndex < 0) break
                val line = pendingLine.substring(0, newlineIndex)
                pendingLine.delete(0, newlineIndex + 1)
                appendLine(line, hasTrailingNewline = true)
            }
        }

        private fun appendLine(line: String, hasTrailingNewline: Boolean) {
            val isFence = isFenceLine(line)
            if (!insideCodeBlock) {
                if (isFence) {
                    insideCodeBlock = true
                    pendingCodeBlock.clear()
                    pendingCodeBlock.append(normalizeOpeningFenceLine(line))
                    if (hasTrailingNewline) pendingCodeBlock.append('\n')
                    return
                }
                confirmedText.append(line)
                if (hasTrailingNewline) confirmedText.append('\n')
                return
            }
            pendingCodeBlock.append(line)
            if (hasTrailingNewline) pendingCodeBlock.append('\n')
            if (isFence) {
                insideCodeBlock = false
                confirmedText.append(pendingCodeBlock)
                pendingCodeBlock.clear()
            }
        }

        private fun flushSafeInlineText() {
            if (insideCodeBlock || pendingLine.isEmpty()) return
            val partialLine = pendingLine.toString()
            if (isPossibleFencePrefix(partialLine)) return
            confirmedText.append(partialLine)
            pendingLine.clear()
        }

        private fun isFenceLine(line: String): Boolean {
            val withoutIndent = line.trimStart(' ', '\t')
            return withoutIndent.startsWith("```")
        }

        private fun normalizeOpeningFenceLine(line: String): String {
            val withoutIndent = line.trimStart(' ', '\t')
            if (!withoutIndent.startsWith("```")) return line
            val indentLength = line.length - withoutIndent.length
            val indent = line.substring(0, indentLength)
            val rawSuffix = withoutIndent.removePrefix("```").trim()
            if (rawSuffix.isEmpty()) return "${indent}```"
            val languageToken = rawSuffix.substringBefore(' ')
            val suffixRemainder = rawSuffix.removePrefix(languageToken).trimStart()
            val normalizedLanguage = normalizeLanguageToken(languageToken)
            return if (suffixRemainder.isEmpty()) {
                "${indent}```$normalizedLanguage"
            } else {
                "${indent}```$normalizedLanguage $suffixRemainder"
            }
        }

        private fun normalizeLanguageToken(token: String): String {
            return when (token.lowercase(Locale.ROOT)) {
                "kt" -> "kotlin"
                "py" -> "python"
                "js" -> "javascript"
                "ts" -> "typescript"
                "sh" -> "bash"
                else -> token
            }
        }

        private fun isPossibleFencePrefix(text: String): Boolean {
            val trimmed = text.trimStart(' ', '\t')
            return "```".startsWith(trimmed)
        }

        private fun normalizeChunk(chunk: String): String {
            return chunk
                .replace("\r\n", "\n")
                .replace("\r", "\n")
        }
    }

    private fun parseStreamingChunk(line: String): StreamChunk {
        val json = parseRemoteResponseJson(line)
        if (!json.isNull("error")) throw RemoteResponseException(RemoteResponseException.Reason.SERVER_ERROR)
        val responseText = json.optString("response").takeIf { it.isNotEmpty() }
        val messageText = json.optJSONObject("message")
            ?.optString("content")
            ?.takeIf { it.isNotEmpty() }
        return StreamChunk(
            text = responseText ?: messageText,
            reasoningText = parseOllamaChatThinkingContent(json),
            done = json.optBoolean("done", false),
            model = json.optNullableString("model"),
            evalCount = json.optNullableInt("eval_count"),
            evalDurationNs = json.optNullableLong("eval_duration"),
            loadDurationNs = json.optNullableLong("load_duration"),
            promptEvalCount = json.optNullableInt("prompt_eval_count"),
            promptEvalDurationNs = json.optNullableLong("prompt_eval_duration"),
            totalDurationNs = json.optNullableLong("total_duration"),
            doneReason = json.optNullableString("done_reason") ?: json.optNullableString("finish_reason"),
        )
    }

    private fun JSONObject.optNullableString(name: String): String? =
        if (has(name) && !isNull(name)) optString(name).takeIf { it.isNotBlank() } else null

    private fun JSONObject.optNullableInt(name: String): Int? =
        if (has(name) && !isNull(name)) runCatching { getInt(name) }.getOrNull() else null

    private fun JSONObject.optNullableLong(name: String): Long? =
        if (has(name) && !isNull(name)) runCatching { getLong(name) }.getOrNull() else null


    private data class StreamingResult(
        val text: String,
        val originalResponse: String? = null,
        val finalChunk: StreamChunk? = null,
        val timeToFirstTokenMs: Long? = null,
        val assistantUpdateCount: Int = 0,
        val codexReport: String? = null,
        val codexSpeechText: String? = null,
        val codexHtmlManifest: String? = null,
    )

    private data class StreamChunk(
        val text: String?,
        val reasoningText: String? = null,
        val done: Boolean,
        val model: String? = null,
        val evalCount: Int? = null,
        val evalDurationNs: Long? = null,
        val decodeTokensPerSecond: Double? = null,
        val loadDurationNs: Long? = null,
        val promptEvalCount: Int? = null,
        val promptEvalDurationNs: Long? = null,
        val totalDurationNs: Long? = null,
        val doneReason: String? = null,
    ) {
        val decodeRate: Double?
            get() = measuredDecodeRate(evalCount, evalDurationNs, decodeTokensPerSecond)
    }

    private fun updateAvailableModelsSource(source: ModelSource) {
        if (availableModelsSource != source) {
            availableModelsSource = source
            _availableModels.value = emptyList()
            _selectedModel.value = null
        }
    }

    fun loadAvailableModels() {
        viewModelScope.launch {
            val generation = ++modelLoadGeneration
            val requestGeneration = remoteRequestGeneration
            val uiStateBeforeLoad = when (val state = _uiState.value) {
                UiState.Initial, is UiState.Error, is UiState.ModelsLoaded ->
                    state.takeUnless { hasActiveRemoteRequest() }
                else -> null
            }
            _isLoadingModels.value = true
            val source = currentModelSource()
            updateAvailableModelsSource(source)
            if (source.baseUrl.isBlank()) {
                _availableModels.value = emptyList()
                _isLoadingModels.value = false
                return@launch
            }
            try {
                val models = availableModelsFetcher(source.baseUrl, source.provider)
                if (!isCurrentModelLoad(generation, source)) return@launch
                _availableModels.value = models
                for (model in models) {
                    model.contextWindow?.takeIf { it > 0 }?.let { window ->
                        val key = ModelDetailsKey(source, model.name.trim())
                        val previous = modelDetailsCache[key]
                        modelDetailsCache[key] = RemoteModelDetails(window, previous?.capabilities)
                        updateModelContextWindowStats(key)
                    }
                }
                refreshSelectedModel(models, source, generation)
                if (isCurrentModelLoad(generation, source)) {
                    publishModelLoadUiState(requestGeneration, uiStateBeforeLoad, UiState.Initial)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                if (!isCurrentModelLoad(generation, source)) return@launch
                Log.e("OllamaError", "Error loading models: ${e.remoteFailureLogDetails()}")
                _availableModels.value = emptyList()
                val message = e.message ?: "Unknown error"
                publishModelLoadUiState(
                    requestGeneration, uiStateBeforeLoad, UiState.Error("Failed to load models: $message"),
                )
            } finally {
                if (generation == modelLoadGeneration) _isLoadingModels.value = false
            }
        }
    }

    private fun isCurrentModelLoad(generation: Long, source: ModelSource): Boolean =
        generation == modelLoadGeneration && source == currentModelSource()

    private fun publishModelLoadUiState(requestGeneration: Long, previousState: UiState?, result: UiState) {
        // A newer inference can complete and reset UiState while the model load is suspended.
        if (previousState == null || !isRemoteRequestGenerationActive(requestGeneration) || hasActiveRemoteRequest()) {
            return
        }
        if (_uiState.compareAndSet(previousState, result) && result is UiState.Error) {
            persistErrorCause(result.errorMessage)
        }
    }

    private suspend fun refreshSelectedModel(models: List<ModelInfo>, source: ModelSource, generation: Long) {
        val baseUrl = source.baseUrl
        val savedModel = withContext(Dispatchers.IO) {
            modelPreferenceRepository.getSelectedModel(baseUrl)
        }
        if (!isCurrentModelLoad(generation, source)) return
        val savedModelAvailable = savedModel?.takeIf { modelName -> models.any { it.name == modelName } }
        val currentSelection = _selectedModel.value?.takeIf { modelName -> models.any { it.name == modelName } }
        if (models.size == 1) {
            val singleModel = models.first().name
            _selectedModel.value = singleModel
            if (source.provider == RemoteProvider.OLLAMA) prefetchEffectiveContextWindow(singleModel)
            withContext(Dispatchers.IO) {
                modelPreferenceRepository.setSelectedModel(baseUrl, singleModel)
            }
            return
        }

        when {
            savedModelAvailable != null -> {
                _selectedModel.value = savedModelAvailable
                prefetchEffectiveContextWindow(savedModelAvailable)
                withContext(Dispatchers.IO) {
                    modelPreferenceRepository.setSelectedModel(baseUrl, savedModelAvailable)
                }
            }

            currentSelection != null -> {
                _selectedModel.value = currentSelection
                prefetchEffectiveContextWindow(currentSelection)
            }

            else -> {
                clearSelectedModelForBaseUrl(baseUrl)
            }
        }
    }

    private fun updateErrorState(message: String) {
        _uiState.value = UiState.Error(message)
        persistErrorCause(message)
    }

    private fun persistErrorCause(message: String?) {
        val cause = inferErrorCause(message)
        val storedCause = cause?.takeUnless { it == ErrorCause.UNKNOWN }
        viewModelScope.launch {
            settingsPreferences.saveErrorCause(storedCause)
        }
    }

    private suspend fun clearSelectedModelForBaseUrl(baseUrl: String) {
        _selectedModel.value = null
        withContext(Dispatchers.IO) {
            modelPreferenceRepository.clearSelectedModel(baseUrl)
        }
    }

    fun updateSelectedModel(modelName: String) {
        viewModelScope.launch {
            val baseUrl = currentModelSource().baseUrl
            _selectedModel.value = modelName
            prefetchEffectiveContextWindow(modelName)
            // 永続化はユーザーが明示的に updateSelectedModel を呼び出した場合のみ行う
            withContext(Dispatchers.IO) {
                modelPreferenceRepository.setSelectedModel(baseUrl, modelName)
            }
        }
    }

    private suspend fun resolveEffectiveContextWindowForRequest(
        cacheKey: ModelDetailsKey,
        connectionSettings: StrataConnectionSettings,
    ): Int? = withContext(Dispatchers.Main.immediate) {
        if (cacheKey.source.provider == RemoteProvider.OLLAMA) {
            getOrStartModelDetailsFetch(cacheKey, connectionSettings)?.await()
        }
        modelDetailsCache[cacheKey]?.contextWindow
    }

    private fun prefetchEffectiveContextWindow(modelName: String) {
        getOrStartModelDetailsFetch(buildContextWindowCacheKey(modelName))
    }

    private fun getOrStartModelDetailsFetch(
        cacheKey: ModelDetailsKey,
        connectionSettings: StrataConnectionSettings? = null,
    ): Deferred<Unit>? {
        if (cacheKey.modelName.isBlank() || cacheKey.source.baseUrl.isBlank() ||
            !cacheKey.source.provider.supportsOllamaModelDetails()
        ) return null
        modelDetailsCache[cacheKey]?.let { details ->
            applyOllamaModelCapabilities(cacheKey, details.capabilities)
            return null
        }
        modelDetailsRequests[cacheKey]?.takeUnless { it.isCompleted }?.let { return it }

        // Selection and inference share a ViewModel-owned fetch. Cancelling a waiting
        // inference must leave the lookup available to the next caller.
        val fetch = viewModelScope.async<Unit>(start = CoroutineStart.LAZY) {
            try {
                val details = withContext(Dispatchers.IO) { fetchRemoteModelDetails(cacheKey, connectionSettings) }
                val previous = modelDetailsCache[cacheKey]
                val resolved = RemoteModelDetails(
                    details.contextWindow ?: previous?.contextWindow,
                    details.capabilities ?: previous?.capabilities,
                )
                modelDetailsCache[cacheKey] = resolved
                applyOllamaModelCapabilities(cacheKey, resolved.capabilities)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.d("OllamaViewModel", "Failed to resolve model details: ${error.remoteFailureLogDetails()}")
            } finally {
                modelDetailsRequests.remove(cacheKey)
                updateModelContextWindowStats(cacheKey)
            }
        }
        modelDetailsRequests[cacheKey] = fetch
        if (!fetch.start()) modelDetailsRequests.remove(cacheKey)
        updateModelContextWindowStats(cacheKey)
        return fetch
    }

    private fun updateModelContextWindowStats(cacheKey: ModelDetailsKey) {
        if (latestInferenceStatsModelKey == cacheKey) {
            _latestInferenceStats.update { it?.withModelContextWindow(cacheKey) }
        }
    }

    private fun InferenceStats.withModelContextWindow(cacheKey: ModelDetailsKey): InferenceStats {
        val window = modelDetailsCache[cacheKey]?.contextWindow
        val state = when {
            window != null && window > 0 -> ContextWindowFetchState.AVAILABLE
            modelDetailsRequests[cacheKey]?.isCompleted == false -> ContextWindowFetchState.LOADING
            else -> ContextWindowFetchState.UNAVAILABLE
        }
        return copy(
            contextWindow = window,
            contextWindowFetchState = state,
            contextUsageRatio = if (window != null && window > 0 && totalTokens != null) {
                totalTokens.toDouble() / window.toDouble()
            } else null,
        )
    }

    private fun applyOllamaModelCapabilities(
        cacheKey: ModelDetailsKey,
        capabilities: ModelInputCapabilities?,
    ) {
        if (capabilities == null || cacheKey.source.provider != RemoteProvider.OLLAMA ||
            cacheKey.source != currentModelSource() || cacheKey.source != availableModelsSource
        ) return
        _availableModels.update { models ->
            models.map { model ->
                if (model.name == cacheKey.modelName) model.copy(capabilities = capabilities) else model
            }
        }
    }

    private suspend fun fetchRemoteModelDetails(
        cacheKey: ModelDetailsKey,
        connectionSettings: StrataConnectionSettings?,
    ): RemoteModelDetails {
        val settings = connectionSettings
            ?: settingsPreferences.remoteProfileFor(cacheKey.source.baseUrl, cacheKey.source.provider).connection
        val apiKey = settings.apiKeyFor(cacheKey.source.baseUrl)
        val requestBody = JSONObject().put("model", cacheKey.modelName).toString().encodeToByteArray()
        val request = Request.Builder().url("${cacheKey.source.baseUrl}/api/show").bearerToken(apiKey)
            .post(requestBody.toRequestBody(jsonMediaType)).build()
        return suspendCancellableCoroutine { continuation ->
            val call = modelHttpClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: OkHttpCall, e: IOException) {
                    continuation.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: OkHttpCall, response: Response) {
                    continuation.resumeWith(runCatching {
                        response.use {
                            if (!it.isSuccessful) {
                                throw RemoteResponseException(RemoteResponseException.Reason.HTTP_ERROR, it.code)
                            }
                            val body = it.body?.string()
                                ?: throw RemoteResponseException(RemoteResponseException.Reason.EMPTY_RESPONSE)
                            if (!parseRemoteResponseJson(body).isNull("error")) {
                                throw RemoteResponseException(RemoteResponseException.Reason.SERVER_ERROR)
                            }
                            val window = extractEffectiveContextWindowFromShowResponse(body)
                            val capabilities = if (cacheKey.source.provider == RemoteProvider.OLLAMA) {
                                parseOllamaModelCapabilities(body)
                            } else null
                            RemoteModelDetails(window, capabilities)
                        }
                    })
                }
            })
        }
    }

    companion object {
        private val PROCESS_STARTED_AT_EPOCH_MS = System.currentTimeMillis()
        private const val AUTO_DELETE_DELAY_MS = 10 * 60 * 1000L
    }

}
