package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import io.github.ninbyo02.lami.ui.components.ModelCheckState
import io.github.ninbyo02.lami.ui.components.VideoCheckUi
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class LocalVideoCheckConfiguration(
    val runtime: String,
    val backend: String,
    val model: File,
    val projector: File? = null,
    val audioBackend: String? = null,
) {
    fun audioStorageKey(): String? = audioBackend?.let { audio -> storageKey()?.let { "$it:audio-v1:$audio" } }

    fun storageKey(): String? {
        fun stamp(file: File): List<String>? {
            if (!file.isFile || !file.canRead()) return null
            val size = file.length().takeIf { it > 0 } ?: return null
            return listOf(file.absolutePath, size.toString(), file.lastModified().toString())
        }
        val modelStamp = stamp(model) ?: return null
        val projectorStamp = if (projector == null) emptyList() else stamp(projector) ?: return null
        val identity = (listOf("local-video-v1", runtime, backend) + modelStamp + projectorStamp)
            .joinToString("\u0000")
        return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}

private class LocalVideoModalityState {
    var checking by mutableStateOf(false)
    var verified by mutableStateOf(false)
    var failure by mutableStateOf<String?>(null)

    val state: ModelCheckState get() = when {
        checking -> ModelCheckState.CHECKING
        verified -> ModelCheckState.VERIFIED
        failure != null -> ModelCheckState.FAILED
        else -> ModelCheckState.IDLE
    }

    val reason: String? get() = if (checking) null else failure?.let {
        if (verified) "今回の再確認はできませんでした。$it" else it
    }

    fun record(result: LocalVideoCheckResult) {
        when (result) {
            LocalVideoCheckResult.Passed -> {
                verified = true
                failure = null
            }
            is LocalVideoCheckResult.Failed -> failure = result.detail
        }
    }
}

private class LocalVideoCheckState {
    var job: Job? = null
    var loaded by mutableStateOf(false)
    val picture = LocalVideoModalityState()
    val audio = LocalVideoModalityState()
}

@Composable
internal fun rememberLocalVideoCheckUi(
    configuration: LocalVideoCheckConfiguration?,
    canStart: Boolean,
    runCheck: suspend (LocalVideoCheck, LocalVideoCheckConfiguration, includeAudio: Boolean) -> LocalVideoCheckResult,
): VideoCheckUi? {
    val context = LocalContext.current.applicationContext
    val checker = remember(context) { LocalVideoCheck(context) }
    val state = remember(configuration) { LocalVideoCheckState() }
    val scope = rememberCoroutineScope()
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val foreground = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val ready by rememberUpdatedState(canStart && foreground)
    DisposableEffect(state, foreground) {
        onDispose { state.job?.cancel() }
    }
    if (configuration == null) return null
    val hasAudio = configuration.audioBackend != null
    LaunchedEffect(configuration) {
        val (picture, audio) = withContext(Dispatchers.IO) {
            checker.hasPassed(configuration.storageKey()) to checker.hasPassed(configuration.audioStorageKey())
        }
        state.picture.verified = picture
        state.audio.verified = audio
        state.loaded = true
    }
    suspend fun runModality(modality: LocalVideoModalityState, includeAudio: Boolean) {
        try {
            modality.record(runCheck(checker, configuration, includeAudio))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            modality.failure = "ローカルモデルの動作を確認できませんでした"
        } catch (_: LinkageError) {
            modality.failure = "ローカル推論エンジンを起動できませんでした"
        } finally {
            modality.checking = false
        }
    }
    return VideoCheckUi(
        state = state.picture.state,
        reason = state.picture.reason,
        onCheck = if (ready && state.loaded && !state.picture.checking && !state.audio.checking) {
            {
                if (ready && state.job?.isActive != true && !RemoteControlChatModelLease.busy.value &&
                    !RemoteControlChatModelLease.normalDraining.value
                ) {
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        val job = currentCoroutineContext().job
                        state.job = job
                        state.picture.checking = true
                        state.audio.checking = hasAudio
                        try {
                            RemoteControlChatModelLease.run {
                                runModality(state.picture, includeAudio = false)
                                if (hasAudio) runModality(state.audio, includeAudio = true)
                            }
                        } finally {
                            if (state.job === job) {
                                state.job = null
                                state.picture.checking = false
                                state.audio.checking = false
                            }
                        }
                    }
                }
            }
        } else {
            null
        },
        audioState = if (hasAudio) state.audio.state else ModelCheckState.UNSUPPORTED,
        audioReason = state.audio.reason ?: "このローカルモデルでは動画の音声トラックを使用できません"
            .takeUnless { hasAudio },
        audioAvailable = hasAudio,
    )
}
