package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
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
import io.github.ninbyo02.lami.ui.components.ModelToolCheckUi
import io.github.ninbyo02.lami.viewmodels.ToolProbeResult
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ModelToolCheckConfiguration(
    val identity: List<String>,
    val modelFile: File? = null,
    val liteRtBackend: LiteRtMediaBackend? = null,
) {
    fun storageKey(): String? {
        val modelStamp = modelFile?.let { file ->
            if (!file.isFile || !file.canRead()) return null
            val size = file.length().takeIf { it > 0 } ?: return null
            listOf(file.absolutePath, size.toString(), file.lastModified().toString())
        }.orEmpty()
        val value = (listOf("tool-check-v1") + identity + modelStamp + listOfNotNull(liteRtBackend?.name))
            .joinToString("\u0000")
        return MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}

private class ToolCheckState {
    var job: Job? = null
    var loaded by mutableStateOf(false)
    var checking by mutableStateOf(false)
    var result by mutableStateOf<ToolProbeResult?>(null)
    var saveError by mutableStateOf<String?>(null)
}

private suspend fun runToolCheckSafely(probe: suspend () -> ToolProbeResult): ToolProbeResult = try {
    RemoteControlChatModelLease.run { probe() }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    ToolProbeResult.ERROR
} catch (_: LinkageError) {
    ToolProbeResult.ERROR
}

@Composable
internal fun rememberModelToolCheckUi(
    configuration: ModelToolCheckConfiguration?,
    declared: Boolean?,
    canStart: Boolean,
    modelDisplayName: String? = null,
    runCheck: suspend () -> ToolProbeResult,
): ModelToolCheckUi? {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val state = remember(configuration) { ToolCheckState() }
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val foreground = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val ready by rememberUpdatedState(canStart && foreground)
    val probe by rememberUpdatedState(runCheck)
    DisposableEffect(state, foreground) {
        onDispose { state.job?.cancel() }
    }
    if (configuration == null) return null
    val store = remember(context) { context.getSharedPreferences("model_tool_checks", Context.MODE_PRIVATE) }
    LaunchedEffect(configuration) {
        state.result = withContext(Dispatchers.IO) {
            configuration.storageKey()?.let { key ->
                val stored = store.getString(key, null)
                val previous = ToolProbeResult.entries.firstOrNull { it.name == stored }
                val subject = configuration.historySubject(key, modelDisplayName)
                val history = ModelCheckHistoryStore(context)
                if (previous != null) history.seedLegacy(subject, ModelCheckFeature.TOOLS, previous.historyOutcome(),
                    key, previous.name, previous.failureMessage())
                history.read(subject).lastOrNull {
                    it.feature == ModelCheckFeature.TOOLS && it.configurationKey == subject.configurationKey
                }?.resultCode?.let { code -> ToolProbeResult.entries.firstOrNull { it.name == code } } ?: previous
            }
        }
        state.loaded = true
    }
    val result = state.result
    return ModelToolCheckUi(
        status = when {
            result == ToolProbeResult.VERIFIED -> "対応"
            result == ToolProbeResult.NOT_SUPPORTED -> "利用不可"
            declared == true -> "対応情報あり"
            else -> "未確認"
        },
        state = when {
            state.checking -> ModelCheckState.CHECKING
            result == ToolProbeResult.VERIFIED -> ModelCheckState.VERIFIED
            result == ToolProbeResult.NOT_SUPPORTED -> ModelCheckState.UNSUPPORTED
            result != null -> ModelCheckState.FAILED
            else -> ModelCheckState.IDLE
        },
        reason = when {
            state.checking -> null
            state.saveError != null -> state.saveError
            else -> result?.failureMessage()
        },
        showBadge = result == ToolProbeResult.VERIFIED || (declared == true && result != ToolProbeResult.NOT_SUPPORTED),
        onCheck = if (state.loaded && ready && !state.checking) {
            {
                if (ready && state.job?.isActive != true && !RemoteControlChatModelLease.busy.value &&
                    !RemoteControlChatModelLease.normalDraining.value
                ) {
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        val job = currentCoroutineContext().job
                        state.job = job
                        state.checking = true
                        state.saveError = null
                        try {
                            val key = withContext(Dispatchers.IO) { configuration.storageKey() }
                            val checked = runToolCheckSafely { probe() }
                            currentCoroutineContext().ensureActive()
                            state.result = checked
                            if (key != null) withContext(Dispatchers.IO) {
                                if (key == configuration.storageKey()) {
                                    val saved = ModelCheckHistoryStore(context).record(configuration.historySubject(key, modelDisplayName),
                                        ModelCheckHistoryEntry(feature = ModelCheckFeature.TOOLS, outcome = checked.historyOutcome(),
                                            detail = checked.failureMessage(), resultCode = checked.name))
                                    if (!store.edit().putString(key, checked.name).commit() || !saved) {
                                        state.saveError = "テスト結果を保存できませんでした。"
                                    }
                                }
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            state.result = ToolProbeResult.ERROR
                        } catch (_: LinkageError) {
                            state.result = ToolProbeResult.ERROR
                        } finally {
                            if (state.job === job) {
                                state.job = null
                                state.checking = false
                            }
                        }
                    }
                }
            }
        } else {
            null
        },
    )
}
