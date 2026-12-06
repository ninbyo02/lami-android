package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import io.github.ninbyo02.lami.ui.components.ModelCheckState
import io.github.ninbyo02.lami.ui.components.VideoCheckUi
import io.github.ninbyo02.lami.util.ChatAttachmentVideoPreparer
import io.github.ninbyo02.lami.viewmodels.ModelCapability
import io.github.ninbyo02.lami.viewmodels.ModelInfo
import io.github.ninbyo02.lami.viewmodels.ModelInputCapabilities
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import io.github.ninbyo02.lami.viewmodels.RemoteVideoProbeFailure
import io.github.ninbyo02.lami.viewmodels.RemoteVideoProbeResult
import io.github.ninbyo02.lami.viewmodels.RemoteVideoSupport
import io.github.ninbyo02.lami.viewmodels.VideoProbeSample
import io.github.ninbyo02.lami.viewmodels.canProbeRemoteVideo
import io.github.ninbyo02.lami.viewmodels.fetchIdleLemonadeVideoModel
import io.github.ninbyo02.lami.viewmodels.probeRemoteVideoAudioSupport
import io.github.ninbyo02.lami.viewmodels.probeRemoteVideoSupport
import io.github.ninbyo02.lami.viewmodels.remoteToolProbeUrl
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class RemoteVideoSelection(
    val provider: RemoteProvider,
    val baseUrl: String,
    val modelName: String,
    val configuration: String?,
    val audioTrack: Boolean = false,
) {
    private val key = "${provider.storageValue}\n${baseUrl.trim().trimEnd('/')}\n$modelName\n$configuration"
    private val failureKey = "$key\nlast_failure"

    fun forAudioTrack(transcribesSeparately: Boolean): RemoteVideoSelection =
        copy(configuration = configuration?.let { "$it:audio-v1:$transcribesSeparately" }, audioTrack = true)

    fun historySubject(): ModelCheckSubject? = remoteToolProbeUrl(provider, baseUrl)?.let { endpoint ->
        ModelCheckSubject.remote(provider, endpoint.toString(), modelName, configuration?.substringBefore(":audio-v1:"))
    }

    fun recordHistory(context: Context, result: RemoteVideoProbeResult, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (result.failure == RemoteVideoProbeFailure.DEFERRED) return true
        val subject = historySubject() ?: return true
        val audio = audioTrack || configuration?.contains(":audio-v1:") == true
        return ModelCheckHistoryStore(context).record(subject, ModelCheckHistoryEntry(
            feature = if (audio) ModelCheckFeature.VIDEO_AUDIO else ModelCheckFeature.VIDEO,
            outcome = when (result.support) {
                RemoteVideoSupport.SUPPORTED -> ModelCheckOutcome.PASSED
                RemoteVideoSupport.UNSUPPORTED -> ModelCheckOutcome.UNSUPPORTED
                RemoteVideoSupport.UNAVAILABLE -> ModelCheckOutcome.FAILED
            },
            checkedAtMs = nowMs,
            detail = result.failureMessage(audio) ?: if (result.support == RemoteVideoSupport.UNSUPPORTED) {
                if (audio) "この実行環境では動画の音声入力を利用できません。"
                else "この実行環境では動画の直接入力を利用できません。"
            } else null,
            resultCode = listOfNotNull(result.failure?.name ?: result.support.name, result.httpCode?.toString()).joinToString(":"),
        ))
    }

    fun loadVerification(context: Context, nowMs: Long = System.currentTimeMillis()): RemoteVideoSupport? {
        val (timestamp, status) = loadEntry(context, key) ?: return null
        return when (status) {
            "supported" -> RemoteVideoSupport.SUPPORTED
            "unsupported" -> RemoteVideoSupport.UNSUPPORTED.takeIf { isRecent(timestamp, nowMs) }
            else -> null
        }
    }

    fun loadFailure(context: Context, nowMs: Long = System.currentTimeMillis()): RemoteVideoProbeResult? {
        val (timestamp, result) = loadEntry(context, failureKey) ?: return null
        if (!isRecent(timestamp, nowMs)) return null
        val fields = result.split(':', limit = 2)
        val failure = RemoteVideoProbeFailure.entries.firstOrNull { it.name == fields[0] } ?: return null
        return RemoteVideoProbeResult(RemoteVideoSupport.UNAVAILABLE, failure, fields.getOrNull(1)?.toIntOrNull())
    }

    private data class CacheEntry(val timestamp: Long, val value: String)

    private fun loadEntry(context: Context, entryKey: String): CacheEntry? {
        if (configuration == null) return null
        val entry = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getString(entryKey, null)
            ?.split('\n', limit = 2) ?: return null
        val timestamp = entry.firstOrNull()?.toLongOrNull() ?: return null
        return entry.getOrNull(1)?.let { CacheEntry(timestamp, it) }
    }

    private fun isRecent(timestamp: Long, nowMs: Long): Boolean =
        nowMs - timestamp in 0 until TRANSIENT_VALIDITY_MS

    fun saveVerification(context: Context, result: RemoteVideoSupport, nowMs: Long = System.currentTimeMillis()) {
        val status = when (result) {
            RemoteVideoSupport.SUPPORTED -> "supported"
            RemoteVideoSupport.UNSUPPORTED -> "unsupported"
            RemoteVideoSupport.UNAVAILABLE -> return
        }
        recordHistory(context, RemoteVideoProbeResult(result), nowMs)
        if (configuration == null) return
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
            .putString(key, "$nowMs\n$status").remove(failureKey).commit()
    }

    fun saveFailure(context: Context, result: RemoteVideoProbeResult, nowMs: Long = System.currentTimeMillis()) {
        val failure = result.failure ?: return
        if (failure == RemoteVideoProbeFailure.DEFERRED) return
        recordHistory(context, result, nowMs)
        if (configuration == null) return
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
            .putString(failureKey, "$nowMs\n${failure.name}:${result.httpCode ?: ""}").commit()
    }

    private companion object {
        const val PREFERENCES = "remote_video_configuration_verification"
        const val TRANSIENT_VALIDITY_MS = 24 * 60 * 60 * 1000L
    }
}

private data class SavedVideoVerification(
    val selection: RemoteVideoSelection,
    val result: RemoteVideoSupport?,
    val failure: RemoteVideoProbeResult?,
)

internal fun RemoteVideoProbeResult.failureMessage(audioTrack: Boolean = false): String? = when (failure) {
    RemoteVideoProbeFailure.TIMEOUT -> "サーバーの応答が時間内に届きませんでした。モデルの読み込み後に再確認できます"
    RemoteVideoProbeFailure.NETWORK -> "動画確認中にサーバーとの通信が途切れました"
    RemoteVideoProbeFailure.SERVER_ERROR -> httpCode?.let { "サーバーがエラーを返しました（HTTP $it）" }
        ?: "サーバーが動画確認中にエラーを返しました"
    RemoteVideoProbeFailure.INVALID_RESPONSE -> "サーバーの応答から確認結果を読み取れませんでした"
    RemoteVideoProbeFailure.ANSWER_MISMATCH -> if (audioTrack) "サンプル動画の音声から確認用の言葉を聞き取れませんでした"
        else "サンプル動画から映像の順序を確認できませんでした"
    RemoteVideoProbeFailure.INVALID_TARGET -> "動画確認に使う接続先またはモデルを取得できませんでした"
    RemoteVideoProbeFailure.DEFERRED, null -> null
}

private class VideoCheckJobs {
    var automatic: Job? = null
    var active: Job? = null
    var checking by mutableStateOf(false)
    var checkingAudio by mutableStateOf(false)

    fun cancelAutomatic() {
        automatic?.cancel()
    }

    fun cancel() {
        cancelAutomatic()
        active?.cancel()
    }
}

internal data class VideoDraft(val uri: Uri, val name: String)

internal class RemoteVideoComposer(
    private val uriString: MutableState<String?>,
    private val name: MutableState<String?>,
    val capabilities: ModelInputCapabilities?,
    val checking: Boolean,
    val checkUi: VideoCheckUi?,
    val includesRemoteVideoAudio: Boolean,
    private val analyzesLocalFrames: Boolean,
    private val includesLocalVideoAudio: Boolean,
    val cancelAutomaticCheck: () -> Unit,
    private val onAttach: ((() -> Boolean) -> Unit)?,
) {
    val hasDraft: Boolean get() = uriString.value != null
    val canAttach: Boolean get() = analyzesLocalFrames || capabilities?.video == true
    val draft: VideoDraft?
        get() = uriString.value?.let { VideoDraft(Uri.parse(it), name.value ?: "動画ファイル") }

    fun clear() {
        uriString.value = null
        name.value = null
    }

    fun restoreIfEmpty(draft: VideoDraft?) {
        if (draft != null && !hasDraft) {
            uriString.value = draft.uri.toString()
            name.value = draft.name
        }
    }

    @Composable
    fun Preview() {
        val displayName = draft?.name ?: return
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "動画 • $displayName",
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall,
            )
            IconButton(onClick = ::clear) { Icon(Icons.Default.Close, contentDescription = "動画を取り除く") }
        }
    }

    @Composable
    fun AttachmentOption(onPickerOpening: () -> Boolean) {
        val attach = onAttach ?: return
        ListItem(
            modifier = Modifier.testTag("chat-video-attach").clickable(enabled = !checking) {
                attach(onPickerOpening)
            },
            headlineContent = { Text("動画ファイルを添付") },
            supportingContent = {
                Text(
                    when {
                        checking -> "動画対応を確認中…"
                        includesLocalVideoAudio -> "MP4 ／ 静止画と音声トラックを端末内で解析"
                        analyzesLocalFrames -> "MP4 ／ 端末内で静止画を抽出して解析（音声なし）"
                        canAttach && includesRemoteVideoAudio -> "MP4 ／ 映像と音声トラックを解析"
                        canAttach -> "MP4 ／ ${ChatAttachmentVideoPreparer.MAX_DURATION_SECONDS}秒・${ChatAttachmentVideoPreparer.MAX_BYTES / (1024 * 1024)}MBまで"
                        else -> "短いサンプル動画2本で対応を確認します"
                    },
                )
            },
        )
    }
}

@Composable
internal fun rememberRemoteVideoComposer(
    chatId: Int?,
    provider: RemoteProvider,
    baseUrl: String,
    modelName: String?,
    serverModel: ModelInfo?,
    analyzesLocalFrames: Boolean,
    includesLocalVideoAudio: Boolean,
    allowAutomaticCheck: Boolean,
    snackbarHostState: SnackbarHostState,
): RemoteVideoComposer {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val uriString = rememberSaveable(chatId) { mutableStateOf<String?>(null) }
    val name = rememberSaveable(chatId) { mutableStateOf<String?>(null) }
    val selection = serverModel?.takeIf { canProbeRemoteVideo(provider, baseUrl, it.name, it.capabilities) }
        ?.let { RemoteVideoSelection(provider, baseUrl, it.name, it.videoConfigurationKey) }
    val reported = serverModel?.capabilities ?: ModelInputCapabilities()
    val transcribesAudio = serverModel?.transcribesVideoAudioSeparately == true
    val audioSelection = selection?.takeIf { reported.audio == true }?.forAudioTrack(transcribesAudio)
    var saved by remember(selection) { mutableStateOf<SavedVideoVerification?>(null) }
    var savedAudio by remember(audioSelection) { mutableStateOf<SavedVideoVerification?>(null) }
    LaunchedEffect(selection) {
        val source = selection ?: return@LaunchedEffect
        saved = withContext(Dispatchers.IO) {
            SavedVideoVerification(source, source.loadVerification(context), source.loadFailure(context))
        }
    }
    LaunchedEffect(audioSelection) {
        val source = audioSelection ?: return@LaunchedEffect
        savedAudio = withContext(Dispatchers.IO) {
            SavedVideoVerification(source, source.loadVerification(context), source.loadFailure(context))
        }
    }
    val recent = remember(provider, baseUrl) { mutableStateMapOf<RemoteVideoSelection, SavedVideoVerification>() }
    val jobs = remember(selection, audioSelection, transcribesAudio) { VideoCheckJobs() }
    DisposableEffect(jobs) { onDispose(jobs::cancel) }
    val lastCheck = selection?.let { recent[it] ?: saved?.takeIf { entry -> entry.selection == it } }
    val result = lastCheck?.result
    val failureMessage = lastCheck?.failure?.failureMessage()
    val lastAudioCheck = audioSelection?.let { recent[it] ?: savedAudio?.takeIf { entry -> entry.selection == it } }
    val audioResult = lastAudioCheck?.result
    val audioFailure = lastAudioCheck?.failure?.failureMessage(audioTrack = true)
    val support = when {
        modelName == null -> false
        provider != RemoteProvider.LEMONADE -> false
        reported.video == false -> false
        result == RemoteVideoSupport.UNSUPPORTED -> false
        selection != null && (result == RemoteVideoSupport.SUPPORTED || reported.video == true) -> true
        else -> null
    }
    val reason = when {
        support == true -> "MP4を直接送信できます"
        result == RemoteVideoSupport.UNSUPPORTED -> "選択中のサーバーとモデルは動画入力を受け付けません"
        provider != RemoteProvider.LEMONADE -> "このプロバイダーへの動画送信には未対応です"
        reported.video == false -> reported.reasons[ModelCapability.VIDEO] ?: "選択中のモデルの登録情報では利用できません"
        failureMessage != null -> failureMessage
        selection != null -> "短いサンプル動画で映像の順序を確認します"
        else -> "サーバーのモデル情報を確認してください"
    }

    suspend fun saveCheck(source: RemoteVideoSelection, checked: RemoteVideoProbeResult) {
        if (checked.failure == RemoteVideoProbeFailure.DEFERRED) return
        val entry = withContext(Dispatchers.IO) {
            if (checked.support == RemoteVideoSupport.UNAVAILABLE) {
                source.saveFailure(context, checked)
                SavedVideoVerification(source, source.loadVerification(context), checked)
            } else {
                source.saveVerification(context, checked.support)
                SavedVideoVerification(source, checked.support, null)
            }
        }
        val previous = recent[source]?.result
        recent[source] = if (entry.result == null && previous != null) entry.copy(result = previous) else entry
    }

    suspend fun checkSupport(
        source: RemoteVideoSelection,
        automatic: Boolean,
        onSupported: (() -> Unit)? = null,
    ) {
        if (jobs.active?.isActive == true) return
        val job = currentCoroutineContext().job
        jobs.active = job
        jobs.checking = true
        val audioSource = audioSelection.takeIf { !automatic && onSupported == null }
        jobs.checkingAudio = audioSource != null
        try {
            val checked = probeRemoteVideoSupport(context, source.provider, source.baseUrl, source.modelName, manual = !automatic) { sample ->
                !automatic || sample == VideoProbeSample.BLUE_THEN_RED ||
                    fetchIdleLemonadeVideoModel(source.baseUrl, source.modelName) != null
            }
            saveCheck(source, checked)
            jobs.checking = false
            if (audioSource != null && checked.support != RemoteVideoSupport.UNSUPPORTED) {
                val audio = probeRemoteVideoAudioSupport(context, source.provider, source.baseUrl, source.modelName, transcribesAudio)
                saveCheck(audioSource, audio)
            }
            jobs.checkingAudio = false
            if (onSupported != null) {
                when (checked.support) {
                    RemoteVideoSupport.SUPPORTED -> onSupported()
                    RemoteVideoSupport.UNSUPPORTED -> snackbarHostState.showSnackbar("この接続先とモデルでは動画を送信できません")
                    RemoteVideoSupport.UNAVAILABLE -> snackbarHostState.showSnackbar(
                        checked.failureMessage() ?: "動画対応を確認できませんでした",
                    )
                }
            }
        } finally {
            if (jobs.active === job) {
                jobs.active = null
                jobs.checking = false
                jobs.checkingAudio = false
            }
        }
    }

    val mayCheckAutomatically = allowAutomaticCheck && lifecycleState.isAtLeast(Lifecycle.State.RESUMED) &&
        serverModel?.isVideoProbeCandidate == true && saved != null && support == null
    LaunchedEffect(selection, mayCheckAutomatically) {
        val source = selection ?: return@LaunchedEffect
        if (!mayCheckAutomatically) return@LaunchedEffect
        val job = currentCoroutineContext().job
        jobs.automatic = job
        try {
            delay(500)
            // An active model can become idle after a request from another client.
            repeat(4) { attempt ->
                if (jobs.active?.isActive == true || recent[source]?.result != null) return@LaunchedEffect
                if (fetchIdleLemonadeVideoModel(source.baseUrl, source.modelName) != null) {
                    checkSupport(source, automatic = true)
                    return@LaunchedEffect
                }
                if (attempt < 3) delay(3_000)
            }
        } finally {
            if (jobs.automatic === job) jobs.automatic = null
        }
    }

    fun checkManually(onSupported: (() -> Unit)? = null) {
        val source = selection ?: return
        if (jobs.active?.isActive == true || RemoteControlChatModelLease.busy.value) return
        jobs.cancelAutomatic()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            checkSupport(source, automatic = false, onSupported = onSupported)
        }
    }

    val checkUi = selection?.let {
        val state = when {
            jobs.checking -> ModelCheckState.CHECKING
            result == RemoteVideoSupport.UNSUPPORTED -> ModelCheckState.UNSUPPORTED
            result == RemoteVideoSupport.SUPPORTED -> ModelCheckState.VERIFIED
            failureMessage != null -> ModelCheckState.FAILED
            else -> ModelCheckState.IDLE
        }
        val audioState = when {
            support == false || reported.audio == false -> ModelCheckState.UNSUPPORTED
            jobs.checkingAudio -> ModelCheckState.CHECKING
            audioResult == RemoteVideoSupport.UNSUPPORTED -> ModelCheckState.UNSUPPORTED
            audioResult == RemoteVideoSupport.SUPPORTED -> ModelCheckState.VERIFIED
            audioFailure != null -> ModelCheckState.FAILED
            else -> ModelCheckState.IDLE
        }
        VideoCheckUi(
            state = state,
            reason = when (state) {
                ModelCheckState.FAILED -> failureMessage
                ModelCheckState.UNSUPPORTED -> reason
                ModelCheckState.VERIFIED -> failureMessage?.let { "今回の再確認はできませんでした。$it" }
                else -> null
            },
            onCheck = if (jobs.checking || jobs.checkingAudio) null else ({ checkManually() }),
            audioState = audioState,
            audioReason = when (audioState) {
                ModelCheckState.UNSUPPORTED -> when {
                    support == false -> "この接続先とモデルでは動画を送信できません"
                    audioResult == RemoteVideoSupport.UNSUPPORTED -> "サーバーが動画の音声入力を受け付けませんでした"
                    else -> "選択中のモデルでは動画の音声トラックを使用できません"
                }
                ModelCheckState.FAILED -> audioFailure
                ModelCheckState.VERIFIED -> audioFailure?.let { "今回の再確認はできませんでした。$it" }
                else -> null
            },
            audioAvailable = when {
                support == false || reported.audio == false -> false
                support == true && audioSelection != null -> true
                else -> null
            },
        )
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && (analyzesLocalFrames || support == true)) {
            val pickedUri = uri.toString()
            uriString.value = pickedUri
            name.value = "動画ファイル"
            scope.launch {
                val displayName = withContext(Dispatchers.IO) { ChatAttachmentVideoPreparer.displayName(context, uri) }
                if (uriString.value == pickedUri) name.value = displayName
            }
        }
    }
    return RemoteVideoComposer(
        uriString = uriString,
        name = name,
        capabilities = modelName?.let { reported.copy(video = support, reasons = reported.reasons + (ModelCapability.VIDEO to reason)) },
        checking = jobs.checking || jobs.checkingAudio,
        checkUi = checkUi,
        includesRemoteVideoAudio = audioSelection != null && audioResult != RemoteVideoSupport.UNSUPPORTED,
        analyzesLocalFrames = analyzesLocalFrames,
        includesLocalVideoAudio = includesLocalVideoAudio,
        cancelAutomaticCheck = jobs::cancelAutomatic,
        onAttach = if (analyzesLocalFrames || support == true || (selection != null && support == null)) {
            { onPickerOpening ->
                val open: () -> Unit = { if (onPickerOpening()) picker.launch(arrayOf("video/mp4")) }
                if (analyzesLocalFrames || support == true) open() else checkManually(open)
            }
        } else {
            null
        },
    )
}
