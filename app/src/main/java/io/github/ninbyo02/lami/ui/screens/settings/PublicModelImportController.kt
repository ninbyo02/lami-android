package io.github.ninbyo02.lami.ui.screens.settings

import android.content.Context
import android.net.Uri
import androidx.annotation.MainThread
import io.github.ninbyo02.lami.BuildConfig
import io.github.ninbyo02.lami.models.PublicModelBundle
import io.github.ninbyo02.lami.models.PublicModelImport
import io.github.ninbyo02.lami.models.PublicModelImportProgress
import io.github.ninbyo02.lami.models.PublicModelImportStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class PublicModelImportOption(
    val bundle: PublicModelBundle,
    val installed: Boolean? = null,
    val blockedReason: String? = null,
)

internal data class PublicModelImportUiState(
    val options: List<PublicModelImportOption>,
    val selected: PublicModelBundle = PublicModelBundle.LIGHT5,
    val checking: Boolean = true,
    val importing: Boolean = false,
    val cancelling: Boolean = false,
    val progress: PublicModelImportProgress? = null,
    val message: String? = null,
    val error: String? = null,
) {
    val busy: Boolean get() = checking || importing || cancelling
}

/** Kept by the settings screen so moving a lazy-list item off screen cannot stop an import. */
@MainThread
internal class PublicModelImportController(
    private val scope: CoroutineScope,
    private val readStatus: suspend (PublicModelBundle) -> PublicModelImportStatus,
    private val importModel: suspend (PublicModelBundle, Uri, Boolean, (PublicModelImportProgress) -> Unit) -> Unit,
    private val withModelImport: suspend (suspend () -> Unit) -> Unit,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    constructor(
        context: Context,
        scope: CoroutineScope,
        withModelImport: suspend (suspend () -> Unit) -> Unit,
    ) : this(
        scope = scope,
        readStatus = { PublicModelImport.status(context.applicationContext, it) },
        importModel = { bundle, uri, zip, onProgress ->
            if (zip) PublicModelImport.importZip(context.applicationContext, bundle, uri, onProgress)
            else PublicModelImport.importFolder(context.applicationContext, bundle, uri, onProgress)
            Unit
        },
        withModelImport = withModelImport,
    )

    private val bundles = PublicModelBundle.entries.filter {
        BuildConfig.DEBUG || it != PublicModelBundle.LAYA_SM8750
    }
    private val mutableState = MutableStateFlow(PublicModelImportUiState(bundles.map { PublicModelImportOption(it) }))
    val state = mutableState.asStateFlow()
    private var refreshJob: Job? = null
    private var importJob: Job? = null
    private var closed = false

    fun select(bundle: PublicModelBundle) {
        if (closed || state.value.busy || bundle !in bundles) return
        updateState { it.copy(selected = bundle, message = null, error = null) }
    }

    fun refresh() {
        if (closed || state.value.importing || importJob?.isCompleted == false) return
        refreshJob?.cancel()
        updateState { it.copy(checking = true, error = null) }
        refreshJob = scope.launch { refreshOptions() }
    }

    private suspend fun refreshOptions() {
        try {
            val options = readOptions()
            if (!closed) updateState { it.copy(options = options, checking = false) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (!closed) updateState { it.copy(checking = false, error = STATUS_ERROR) }
        }
    }

    fun importFolder(bundle: PublicModelBundle, uri: Uri) = startImport(bundle, uri, zip = false)

    fun importZip(bundle: PublicModelBundle, uri: Uri) = startImport(bundle, uri, zip = true)

    private fun startImport(bundle: PublicModelBundle, uri: Uri, zip: Boolean) {
        if (closed || state.value.importing || importJob?.isCompleted == false || bundle !in bundles) return
        updateState {
            it.copy(selected = bundle, checking = false, importing = true, cancelling = false,
                progress = null, message = null, error = null)
        }
        importJob = scope.launch(start = CoroutineStart.UNDISPATCHED) { runImport(bundle, uri, zip) }
    }

    private suspend fun runImport(bundle: PublicModelBundle, uri: Uri, zip: Boolean) {
        try {
            refreshJob?.cancelAndJoin()
            withModelImport { importModel(bundle, uri, zip, ::updateProgress) }
            currentCoroutineContext().ensureActive()
            if (!closed) updateState { it.copy(message = "${bundle.label}を取り込みました。") }
        } catch (cancelled: CancellationException) {
            if (!closed) updateState { it.copy(message = "取り込み処理を終了しました。保存状態をご確認ください。") }
            throw cancelled
        } catch (failure: Exception) {
            if (!closed) updateState {
                it.copy(error = failure.message?.take(240) ?: "取り込めませんでした。配布ファイルと空き容量を確認してください。")
            }
        } finally {
            refreshAfterImport(bundle)
        }
    }

    private fun updateProgress(progress: PublicModelImportProgress) {
        if (!closed) updateState { it.copy(progress = progress) }
    }

    private suspend fun refreshAfterImport(bundle: PublicModelBundle) {
        if (closed) return
        // Cancellation or a final fsync error can arrive after the atomic publication.
        // Only inspect storage here; a cancelled job must not leave a stale "not imported" label.
        withContext(NonCancellable) { reconcileImportStatus(bundle) }
    }

    private suspend fun reconcileImportStatus(bundle: PublicModelBundle) {
        try {
            val options = readOptions()
            if (!closed) updateState { it.copy(options = options) }
        } catch (_: Exception) {
            if (!closed) updateState { current ->
                current.copy(
                    options = current.options.map { if (it.bundle == bundle) it.copy(installed = null) else it },
                    error = current.error ?: STATUS_ERROR,
                )
            }
        } finally {
            if (!closed) updateState { it.copy(importing = false, cancelling = false, progress = null) }
        }
    }

    // Keep StateFlow's inline CAS loop out of the suspend state machines and their finally paths.
    private fun updateState(transform: (PublicModelImportUiState) -> PublicModelImportUiState) {
        mutableState.update(transform)
    }

    private suspend fun readOptions(): List<PublicModelImportOption> = withContext(ioDispatcher) {
        bundles.map { bundle ->
            val status = readStatus(bundle)
            PublicModelImportOption(bundle, status.installed, status.blockedReason)
        }
    }

    fun cancel() {
        if (!state.value.importing || state.value.cancelling) return
        updateState { it.copy(cancelling = true) }
        importJob?.cancel()
    }

    fun pickerFailed() {
        if (!closed && !state.value.busy) {
            updateState { it.copy(error = "ファイル選択を開けませんでした。端末のファイルアプリを確認してください。") }
        }
    }

    fun close() {
        closed = true
        refreshJob?.cancel()
        importJob?.cancel()
    }

    private companion object {
        const val STATUS_ERROR = "保存したモデルの状態を確認できませんでした。更新をお試しください。"
    }
}
