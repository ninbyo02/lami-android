package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.net.Uri
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogWindowProvider
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.entity.MessageStatus
import io.github.ninbyo02.lami.spaces.SavedSpace
import io.github.ninbyo02.lami.spaces.SPACE_IMAGE_LIMIT
import io.github.ninbyo02.lami.spaces.SpaceContentOptions
import io.github.ninbyo02.lami.spaces.SpaceDocument
import io.github.ninbyo02.lami.spaces.SpaceDraftSelection
import io.github.ninbyo02.lami.spaces.SpaceException
import io.github.ninbyo02.lami.spaces.SpaceImage
import io.github.ninbyo02.lami.spaces.SpaceRepairSource
import io.github.ninbyo02.lami.spaces.SpaceRequest
import io.github.ninbyo02.lami.spaces.SpaceRuntimeError
import io.github.ninbyo02.lami.spaces.SpaceRuntimeErrorKind
import io.github.ninbyo02.lami.spaces.SpaceStore
import io.github.ninbyo02.lami.spaces.SpaceVersion
import io.github.ninbyo02.lami.spaces.SpaceVersionChangedException
import io.github.ninbyo02.lami.spaces.compileSpaceTypeScript
import io.github.ninbyo02.lami.spaces.createSpacePlayer
import io.github.ninbyo02.lami.spaces.finishSpaceDeletion
import io.github.ninbyo02.lami.viewmodels.OllamaViewModel
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class SpaceDraft(
    val selection: SpaceDraftSelection,
    val saved: SavedSpace?,
    val repairCode: SavedSpace? = null,
    val addedImages: List<SpaceImage> = emptyList(),
) {
    val id: String get() = selection.id
    val inheritedImages: List<SpaceImage> get() = (repairCode ?: saved)?.images.orEmpty()
    val images: List<SpaceImage> = (inheritedImages + addedImages)
        .distinctBy(SpaceImage::id).filterNot { it.id in selection.removedImageIds }

    fun prepare(instruction: String, status: SpaceStatus?): SpaceSubmission {
        val request = SpaceRequest(id, saved?.version?.number ?: 0, instruction, selection.repair, images.map(SpaceImage::id))
        val previousError = (status as? SpaceStatus.Error)
            ?.takeIf { it.request.id == id && it.request.repairSource == selection.repair }?.message
        val source = (repairCode ?: saved)?.source
        return SpaceSubmission(request.historyText(), request.modelPrompt(source, previousError, selection.removedImageIds))
    }
}

internal data class SpaceSubmission(val historyText: String, val modelPrompt: String)

internal class SpaceWorkspace(val store: SpaceStore, private val chatId: Int?) {
    var draft by mutableStateOf<SpaceDraft?>(null)
        private set
    var draftRestored by mutableStateOf(chatId == null)
        private set
    var draftError by mutableStateOf(false)
        private set
    private var updatingDraft by mutableStateOf(false)
    var importingImages by mutableStateOf(false)
        private set
    var imageError by mutableStateOf<String?>(null)
        private set
    val draftReady: Boolean get() = draftRestored && !updatingDraft && !importingImages
    val imageLimitExceeded: Boolean get() = (draft?.images?.size ?: 0) > SPACE_IMAGE_LIMIT
    val canPickImages: Boolean get() = draftReady && status != SpaceStatus.Checking &&
        (draft?.images?.size ?: SPACE_IMAGE_LIMIT) < SPACE_IMAGE_LIMIT

    var libraryOpen by mutableStateOf(false)
    var opened by mutableStateOf<SpaceVersion?>(null)
    var status by mutableStateOf<SpaceStatus?>(null)

    suspend fun restoreDraft() {
        if (draftRestored) return
        try {
            val selection = chatId?.let { store.draftSelection(it) }
            draft = selection?.let { loadDraft(it) }
        } catch (_: IOException) {
            draftError = true
        } finally {
            draftRestored = true
        }
    }

    suspend fun create(): Boolean {
        if (!selectDraft(SpaceDraftSelection(UUID.randomUUID().toString()))) return false
        status = null
        libraryOpen = false
        return true
    }

    suspend fun edit(id: String): Boolean {
        if (!selectDraft(SpaceDraftSelection(id), requiresSavedVersion = true)) return false
        status = (status as? SpaceStatus.Error)?.takeIf { it.request.id == id && it.request.repairSource == null }
        libraryOpen = false
        opened = null
        return true
    }

    suspend fun editRuntimeError(version: SpaceVersion): Boolean {
        val repair = SpaceRepairSource(version.number, UUID.randomUUID().toString())
        if (!selectDraft(SpaceDraftSelection(version.id, repair), requiresSavedVersion = true)) return false
        status = null
        libraryOpen = false
        opened = null
        return true
    }

    suspend fun retry(request: SpaceRequest): Boolean {
        if (!draftReady) return false
        val current = draft?.selection
        if (current?.id == request.id && current.repair == request.repairSource) return true
        return selectDraft(SpaceDraftSelection(request.id, request.repairSource), retryImages = request.imageIds)
    }

    suspend fun exitEditing() {
        selectDraft(null)
    }

    suspend fun addImages(context: Context, expectedSpaceId: String, uris: List<Uri>) {
        val currentChatId = chatId ?: return
        if (uris.isEmpty()) return
        restoreDraft()
        val current = draft?.takeIf { it.id == expectedSpaceId } ?: return
        if (!draftReady || status == SpaceStatus.Checking) return
        val selected = uris.distinct()
        if (current.images.size + selected.size > SPACE_IMAGE_LIMIT) {
            imageError = context.getString(R.string.space_image_limit, SPACE_IMAGE_LIMIT)
            return
        }
        importingImages = true
        imageError = null
        try {
            val updated = store.importDraftImages(context, currentChatId, current.selection, selected)
            if (draft === current) {
                draft = current.copy(selection = updated, addedImages = updated.addedImageIds.map { store.image(current.id, it) })
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            imageError = context.getString(R.string.space_image_import_failed)
        } catch (_: RuntimeException) {
            imageError = context.getString(R.string.space_image_import_failed)
        } finally {
            importingImages = false
        }
    }

    suspend fun removeImage(imageId: String) {
        val current = draft ?: return
        if (imageId !in current.images.map(SpaceImage::id)) return
        val selection = current.selection
        val removed = if (current.inheritedImages.any { it.id == imageId }) {
            selection.removedImageIds + imageId
        } else selection.removedImageIds
        selectDraft(selection.copy(addedImageIds = selection.addedImageIds - imageId, removedImageIds = removed))
    }

    suspend fun finishReply(request: SpaceRequest) {
        if (chatId != null) {
            try {
                store.finishDraftReply(chatId, request)
            } catch (_: IOException) {
                draftError = true
            }
        }
        refreshDraft(request.id)
    }

    private suspend fun refreshDraft(id: String) {
        val current = draft?.takeIf { it.id == id } ?: return
        try {
            val selection = chatId?.let { store.draftSelection(it) }?.takeIf { it.id == id } ?: return
            val refreshed = loadDraft(selection)
            if (draft === current) draft = refreshed
        } catch (_: IOException) {
            draftError = true
        }
    }

    suspend fun restoreVersion(version: SpaceVersion, expectedLatest: Int): SpaceVersion {
        val restored = store.restore(version.id, version.number, expectedLatest)
        refreshDraft(restored.id)
        val current = status
        if (current != SpaceStatus.Checking && (draft?.id == restored.id || current.spaceId == restored.id)) {
            status = SpaceStatus.Saved(restored)
        }
        return restored
    }

    suspend fun delete(id: String): Boolean {
        val cleaned = store.delete(id)
        if (opened?.id == id) opened = null
        if (draft?.id == id) {
            draft = null
            draftError = false
            imageError = null
        }
        if (status.spaceId == id) status = null
        return cleaned
    }

    private suspend fun loadDraft(selection: SpaceDraftSelection): SpaceDraft {
        val saved = store.read(selection.id)
        val repairCode = selection.repair?.let { repair ->
            saved?.takeIf { it.version.number == repair.version } ?: store.read(selection.id, repair.version)
                ?: throw IOException("The version being repaired could not be read")
        }
        return SpaceDraft(selection, saved, repairCode, selection.addedImageIds.map { store.image(selection.id, it) })
    }

    private suspend fun selectDraft(
        selection: SpaceDraftSelection?,
        requiresSavedVersion: Boolean = false,
        retryImages: List<String>? = null,
    ): Boolean {
        val currentChatId = chatId ?: return false
        if (!draftReady) return false
        updatingDraft = true
        draftError = false
        imageError = null
        try {
            val next = selection?.let {
                val loaded = loadDraft(it)
                if (retryImages == null) {
                    loaded
                } else {
                    val inherited = loaded.inheritedImages.map(SpaceImage::id).toSet()
                    val updated = it.copy(
                        addedImageIds = retryImages - inherited,
                        removedImageIds = (inherited - retryImages.toSet()).toList(),
                    )
                    loaded.copy(selection = updated, addedImages = updated.addedImageIds.map { id -> store.image(it.id, id) })
                }
            }
            if (requiresSavedVersion && next?.saved == null) {
                draftError = true
                return false
            }
            store.setDraftSelection(currentChatId, next?.selection)
            draft = next
            return true
        } catch (_: IOException) {
            draftError = true
            return false
        } finally {
            updatingDraft = false
        }
    }
}

@Composable
internal fun SpaceDrawerButton(onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().testTag("open-spaces"),
    ) {
        Text(stringResource(R.string.space_library), Modifier.fillMaxWidth())
    }
}

internal sealed interface SpaceStatus {
    data object Checking : SpaceStatus
    data class Saved(val version: SpaceVersion) : SpaceStatus
    data class Error(
        val request: SpaceRequest,
        val message: String,
        val lastSaved: SpaceVersion?,
    ) : SpaceStatus
}

private val SpaceStatus?.spaceId: String?
    get() = when (this) {
        is SpaceStatus.Saved -> version.id
        is SpaceStatus.Error -> request.id
        else -> null
    }

internal data class SpaceTurn(val questionId: Int, val request: SpaceRequest, val answer: Message?)

internal fun latestSpaceTurn(rows: List<Message>): SpaceTurn? {
    val last = rows.lastOrNull()?.takeIf { it.messageID > 0 } ?: return null
    val answer = last.takeUnless { it.isSendbyMe }
    val question = if (answer == null) last else rows.getOrNull(rows.lastIndex - 1)
    if (question == null || !question.isSendbyMe || question.chatId != last.chatId) return null
    val request = SpaceRequest.decode(question.message) ?: return null
    return SpaceTurn(question.messageID, request, answer)
}

@Composable
internal fun ObserveSpaceReply(
    context: Context,
    workspace: SpaceWorkspace,
    viewModel: OllamaViewModel,
    rows: List<Message>?,
    generating: Boolean,
) {
    LaunchedEffect(workspace) { workspace.restoreDraft() }
    val turn = remember(rows) { latestSpaceTurn(rows.orEmpty()) }
    val answer = turn?.answer
    LaunchedEffect(workspace, workspace.draftRestored, turn?.questionId, answer?.messageID, answer?.status, generating) {
        if (!workspace.draftRestored) return@LaunchedEffect
        val request = turn?.request ?: run {
            workspace.status = null
            return@LaunchedEffect
        }
        if (generating || answer?.status in MessageStatus.IN_FLIGHT) {
            workspace.status = null
            return@LaunchedEffect
        }
        if (workspace.store.isDeleted(request.id)) {
            workspace.status = null
            return@LaunchedEffect
        }

        suspend fun showFailure(message: String) {
            val previous = workspace.store.read(request.id)?.version
            workspace.status = if (workspace.store.isDeleted(request.id)) null
            else SpaceStatus.Error(request, message, previous)
        }

        if (answer == null || answer.status != MessageStatus.COMPLETED) {
            showFailure(context.getString(R.string.space_incomplete))
            return@LaunchedEffect
        }
        val messageId = answer.messageID
        workspace.status = SpaceStatus.Checking
        try {
            val accepted = workspace.store.accepted(request.id, messageId)
            val version = if (accepted == null) {
                val body = viewModel.readHistoryBody(messageId)
                    ?: throw SpaceException(context.getString(R.string.space_incomplete))
                val document = withContext(Dispatchers.Default) { SpaceDocument.fromReply(body) }
                val javaScript = compileSpaceTypeScript(context, document.typeScript)
                workspace.store.save(request, messageId, document, javaScript)
            } else accepted
            workspace.finishReply(request)
            workspace.status = if (workspace.store.isDeleted(request.id)) null else SpaceStatus.Saved(version)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: SpaceException) {
            showFailure(failure.message.orEmpty())
        } catch (_: IOException) {
            showFailure(context.getString(R.string.space_save_failed))
        } catch (_: RuntimeException) {
            showFailure(context.getString(R.string.space_save_failed))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SpaceComposerBanner(
    workspace: SpaceWorkspace,
    canEdit: Boolean,
    onPickImages: () -> Unit,
    onRestoreInstruction: (String) -> Unit,
) {
    val draft = workspace.draft
    val status = workspace.status.takeUnless {
        it is SpaceStatus.Error && draft != null &&
            (it.request.id != draft.id || it.request.repairSource != draft.selection.repair)
    }
    if (draft == null && status == null && !workspace.draftError) return
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    fun openVersion(version: SpaceVersion) {
        focus.clearFocus()
        keyboard?.hide()
        workspace.opened = version
    }
    Column(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)
            .padding(horizontal = 12.dp, vertical = 3.dp),
    ) {
        if (draft != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    draft.repairCode?.version?.let {
                        stringResource(
                            R.string.space_repairing_version,
                            it.title,
                            stringResource(R.string.space_version, it.number),
                        )
                    } ?: draft.saved?.version?.let { stringResource(R.string.space_editing_title, it.title) }
                        ?: stringResource(R.string.space_creating),
                    Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(
                    onClick = { scope.launch { workspace.exitEditing() } },
                    enabled = workspace.draftReady,
                    modifier = Modifier.testTag("space-exit-editing"),
                ) {
                    Text(stringResource(R.string.space_exit_mode))
                }
            }
            SpaceComposerImages(workspace, draft, canEdit && status != SpaceStatus.Checking, onPickImages)
        }
        SpaceDraftError(workspace)
        when (status) {
            SpaceStatus.Checking -> Text(stringResource(R.string.space_checking))
            is SpaceStatus.Error -> {
                var diagnosticsOverflow by remember(status) { mutableStateOf(false) }
                var detailsOpen by remember(status) { mutableStateOf(false) }
                Text(
                    status.message,
                    Modifier.testTag("space-check-error"),
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    onTextLayout = { diagnosticsOverflow = it.hasVisualOverflow },
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        onClick = {
                            scope.launch {
                                if (workspace.retry(status.request)) onRestoreInstruction(status.request.instruction)
                            }
                        },
                        enabled = canEdit && workspace.draftReady,
                        modifier = Modifier.testTag("space-retry-request"),
                    ) {
                        Text(stringResource(R.string.space_retry))
                    }
                    status.lastSaved?.let { version ->
                        TextButton(
                            onClick = { openVersion(version) },
                            modifier = Modifier.testTag("open-last-passing-space"),
                        ) { Text(stringResource(R.string.space_open_last_passing)) }
                    }
                    if (diagnosticsOverflow) {
                        TextButton(
                            onClick = { detailsOpen = true },
                            modifier = Modifier.testTag("space-error-details"),
                        ) { Text(stringResource(R.string.space_error_details)) }
                    }
                }
                if (detailsOpen) {
                    AlertDialog(
                        onDismissRequest = { detailsOpen = false },
                        title = { Text(stringResource(R.string.space_error_details)) },
                        text = {
                            Text(
                                status.message,
                                Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())
                                    .testTag("space-diagnostic-details"),
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = { detailsOpen = false }) {
                                Text(stringResource(R.string.space_close))
                            }
                        },
                    )
                }
            }
            is SpaceStatus.Saved -> Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.space_saved, status.version.title, status.version.number),
                    Modifier.weight(1f).testTag("space-saved"),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(
                    onClick = { openVersion(status.version) },
                    modifier = Modifier.testTag("open-saved-space"),
                ) { Text(stringResource(R.string.space_open)) }
            }
            null -> Unit
        }
    }
}

@Composable
private fun SpaceDraftError(workspace: SpaceWorkspace) {
    if (workspace.draftError) {
        Text(
            stringResource(R.string.space_draft_failed),
            color = MaterialTheme.colorScheme.error,
        )
    }
}

@Composable
internal fun SpaceDialogs(
    workspace: SpaceWorkspace,
    navigation: SpaceNavigation,
    canAuthor: Boolean,
    onPrepareRepair: (String) -> Unit,
) {
    val opened = workspace.opened
    val placement = navigation.placementId?.let(navigation::space)
    val mailConnectionId = navigation.mailConnectionId
    val driveConnectionId = navigation.driveConnectionId
    val tasksConnectionId = navigation.tasksConnectionId
    var connectionSettings by remember(workspace) { mutableStateOf<SpaceVersion?>(null) }
    if (!workspace.libraryOpen && opened == null && placement == null && mailConnectionId == null &&
        driveConnectionId == null && tasksConnectionId == null && connectionSettings == null
    ) return
    val scope = rememberCoroutineScope()
    var deletion by remember(workspace) { mutableStateOf<SpaceVersion?>(null) }
    var cleanupFailed by remember(workspace) { mutableStateOf(false) }
    LaunchedEffect(workspace.store, workspace.libraryOpen) {
        if (workspace.libraryOpen) workspace.store.refresh()
    }
    val spaces = navigation.spaces
    if (workspace.libraryOpen) {
        AlertDialog(
            onDismissRequest = { workspace.libraryOpen = false },
            title = { Text(stringResource(R.string.space_library)) },
            text = {
                Column {
                    SpaceDraftError(workspace)
                    if (cleanupFailed) {
                        Text(stringResource(R.string.space_delete_cleanup_failed), color = MaterialTheme.colorScheme.error)
                    }
                    if (spaces.isEmpty()) {
                        Text(stringResource(R.string.space_empty))
                    } else {
                        LazyColumn(Modifier.heightIn(max = 360.dp).testTag("spaces-list")) {
                            items(spaces, key = SpaceVersion::id) { version ->
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    TextButton(
                                        onClick = { workspace.opened = version },
                                        modifier = Modifier.weight(1f).testTag("space-library-item"),
                                    ) {
                                        ListItem(
                                            headlineContent = { Text(version.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                                            supportingContent = { Text(stringResource(R.string.space_version, version.number)) },
                                        )
                                    }
                                    SpacePlacementButton(version, navigation)
                                    IconButton(
                                        onClick = { connectionSettings = version },
                                        modifier = Modifier.testTag("space-connections-${version.id}"),
                                    ) {
                                        Icon(Icons.Outlined.Settings, stringResource(R.string.space_connection_settings))
                                    }
                                    IconButton(
                                        onClick = { deletion = version },
                                        enabled = workspace.draftReady && workspace.status != SpaceStatus.Checking,
                                        modifier = Modifier.testTag("space-delete-${version.id}"),
                                    ) {
                                        Icon(Icons.Outlined.Delete, stringResource(R.string.space_delete_title, version.title))
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = { scope.launch { if (workspace.create()) navigation.selectTab(null) } },
                    enabled = canAuthor,
                    modifier = Modifier.testTag("create-space"),
                ) { Text(stringResource(R.string.space_create)) }
            },
            dismissButton = {
                TextButton(onClick = { workspace.libraryOpen = false }) {
                    Text(stringResource(R.string.space_close))
                }
            },
        )
    }
    deletion?.let { target ->
        SpaceDeleteDialog(
            workspace, target,
            onDismiss = { deletion = null },
            onDeleted = { cleaned ->
                cleanupFailed = !cleaned
                deletion = null
            },
        )
    }
    if (opened != null) {
        SpaceViewer(
            workspace = workspace,
            navigation = navigation,
            opened = opened,
            latestSaved = navigation.space(opened.id),
            canAuthor = canAuthor,
            onPrepareRepair = onPrepareRepair,
            onSelectVersion = { workspace.opened = it },
            onClose = { workspace.opened = null },
        )
    }
    if (placement != null) SpacePlacementDialog(navigation, workspace.store, placement)
    connectionSettings?.let { target ->
        SpaceConnectionSettingsDialog(
            store = workspace.store,
            spaceId = target.id,
            enabled = workspace.draftReady,
            onManageMail = { navigation.manageMail(target.id, it) },
            onManageDrive = { navigation.driveConnectionId = target.id },
            onManageTasks = { navigation.tasksConnectionId = target.id },
            onDismiss = { connectionSettings = null },
        )
    }
    if (mailConnectionId != null) {
        SpaceMailDialog(mailConnectionId, navigation.mailConnectionProvider, onClose = navigation::closeMailConnection)
    }
    if (driveConnectionId != null) {
        SpaceDriveDialog(driveConnectionId, onClose = { navigation.driveConnectionId = null })
    }
    if (tasksConnectionId != null) {
        SpaceTasksDialog(tasksConnectionId, onClose = { navigation.tasksConnectionId = null })
    }
}

@Composable
private fun SpaceDeleteDialog(
    workspace: SpaceWorkspace,
    target: SpaceVersion,
    onDismiss: () -> Unit,
    onDeleted: (cleaned: Boolean) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var deleting by remember(target.id) { mutableStateOf(false) }
    var failed by remember(target.id) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!deleting) onDismiss() },
        title = { Text(stringResource(R.string.space_delete_title, target.title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.space_delete_explanation))
                if (failed) {
                    Text(stringResource(R.string.space_delete_failed), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (deleting) return@TextButton
                    deleting = true
                    failed = false
                    scope.launch {
                        try {
                            withContext(NonCancellable) {
                                val filesCleaned = workspace.delete(target.id)
                                onDeleted(finishSpaceDeletion(context, workspace.store, target.id, filesCleaned))
                            }
                        } catch (_: IOException) {
                            failed = true
                        } finally {
                            deleting = false
                        }
                    }
                },
                enabled = !deleting && workspace.draftReady && workspace.status != SpaceStatus.Checking,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.testTag("space-confirm-delete"),
            ) { Text(stringResource(R.string.space_delete)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !deleting, modifier = Modifier.testTag("space-cancel-delete")) {
                Text(stringResource(R.string.space_close))
            }
        },
    )
}

@Composable
internal fun SpaceTabViewer(
    workspace: SpaceWorkspace,
    navigation: SpaceNavigation,
    latest: SpaceVersion,
    canAuthor: Boolean,
    onPrepareRepair: (String) -> Unit,
) {
    var historicalVersion by remember(latest.id) { mutableStateOf<SpaceVersion?>(null) }
    SpaceViewer(
        workspace = workspace,
        navigation = navigation,
        opened = historicalVersion ?: latest,
        latestSaved = latest,
        canAuthor = canAuthor,
        onPrepareRepair = onPrepareRepair,
        onSelectVersion = { historicalVersion = it.takeIf { it.number < latest.number } },
    )
}

private data class LoadedSpaceContent(
    val record: SavedSpace?,
    val options: SpaceContentOptions,
)

@Composable
private fun SpaceViewer(
    workspace: SpaceWorkspace,
    navigation: SpaceNavigation,
    opened: SpaceVersion,
    latestSaved: SpaceVersion?,
    canAuthor: Boolean,
    onPrepareRepair: (String) -> Unit,
    onSelectVersion: (SpaceVersion) -> Unit,
    onClose: (() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val dates = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    var loaded by remember(workspace.store, opened.id, opened.number) { mutableStateOf<LoadedSpaceContent?>(null) }
    val record = loaded?.record
    val contentOptions = loaded?.options ?: SpaceContentOptions()
    var versions by remember(opened.id) { mutableStateOf<List<SpaceVersion>>(emptyList()) }
    val loading = loaded == null
    var viewerError by remember(opened) { mutableStateOf(false) }
    var runtimeError by remember(opened) { mutableStateOf<SpaceRuntimeError?>(null) }
    var versionsOpen by remember(opened.id) { mutableStateOf(false) }
    var restoring by remember(opened) { mutableStateOf(false) }
    var restoreError by remember(opened) { mutableStateOf<Int?>(null) }
    val calendar = if (contentOptions.calendar) rememberSpaceCalendar(workspace.store, opened.id) else null
    LaunchedEffect(workspace.store, opened.id, opened.number) {
        // Read the record and its requested connections together. Publishing a single
        // result keeps the viewer and its loading state in sync across recompositions.
        loaded = try {
            withContext(Dispatchers.IO) {
                val saved = workspace.store.read(opened.id, opened.number)
                LoadedSpaceContent(saved, saved?.let { SpaceContentOptions.fromPage(it.page) } ?: SpaceContentOptions())
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w("LamiSpace", "Could not load a saved Space (${failure.javaClass.simpleName})")
            LoadedSpaceContent(null, SpaceContentOptions())
        }
    }
    LaunchedEffect(workspace, opened.id, latestSaved?.number) {
        versions = workspace.store.versions(opened.id)
    }
    val latest = latestSaved ?: versions.firstOrNull()
    val isHistorical = latest != null && opened.number < latest.number
    val versionActionsEnabled = !restoring && workspace.draftReady
    val content: @Composable () -> Unit = {
        Surface(Modifier.fillMaxSize().testTag("space-viewer")) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (onClose != null) {
                        TextButton(
                            onClick = onClose,
                            enabled = versionActionsEnabled,
                            modifier = Modifier.testTag("space-close-viewer"),
                        ) { Text(stringResource(R.string.space_close)) }
                    }
                    Text(
                        opened.title,
                        Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TextButton(
                        onClick = { versionsOpen = true },
                        enabled = versions.isNotEmpty() && versionActionsEnabled,
                        modifier = Modifier.testTag("space-versions"),
                    ) {
                        Text(stringResource(R.string.space_version, opened.number))
                    }
                    DropdownMenu(
                        expanded = versionsOpen,
                        onDismissRequest = { versionsOpen = false },
                        modifier = Modifier.widthIn(max = 300.dp),
                    ) {
                        versions.forEach { version ->
                            val label = stringResource(R.string.space_version, version.number)
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        Text(
                                            if (version.number == latest?.number) {
                                                stringResource(R.string.space_latest_version, label)
                                            } else label,
                                        )
                                        if (version.title != opened.title) {
                                            Text(version.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                        Text(
                                            dates.format(Date(version.savedAt)),
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                        version.restoredFrom?.let { restoredFrom ->
                                            Text(
                                                stringResource(
                                                    R.string.space_restored_from,
                                                    stringResource(R.string.space_version, restoredFrom),
                                                ),
                                                style = MaterialTheme.typography.bodySmall,
                                            )
                                        }
                                    }
                                },
                                modifier = Modifier.testTag("space-version-" + version.number),
                                onClick = {
                                    versionsOpen = false
                                    onSelectVersion(version)
                                },
                            )
                        }
                    }
                    TextButton(
                        onClick = { scope.launch { if (workspace.edit(opened.id)) navigation.selectTab(null) } },
                        enabled = canAuthor && !restoring,
                        modifier = Modifier.testTag("revise-space"),
                    ) {
                        Text(
                            stringResource(if (isHistorical) R.string.space_revise_latest else R.string.space_revise),
                        )
                    }
                    SpacePlacementButton(opened, navigation, enabled = versionActionsEnabled)
                    if (calendar != null) {
                        SpaceCalendarButton(workspace.store, opened.id, calendar, enabled = record != null && !restoring)
                    }
                }
                if (isHistorical && record != null) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(R.string.space_restore_uses_current_data),
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        TextButton(
                            onClick = {
                                if (restoring) return@TextButton
                                restoring = true
                                restoreError = null
                                scope.launch {
                                    try {
                                        onSelectVersion(workspace.restoreVersion(opened, latest.number))
                                    } catch (_: SpaceVersionChangedException) {
                                        restoreError = R.string.space_restore_latest_changed
                                        workspace.store.refresh()
                                    } catch (_: IOException) {
                                        restoreError = R.string.space_restore_failed
                                    } finally {
                                        restoring = false
                                    }
                                }
                            },
                            enabled = versionActionsEnabled,
                            modifier = Modifier.testTag("space-restore-version"),
                        ) {
                            Text(
                                stringResource(if (restoring) R.string.space_restoring else R.string.space_restore_version),
                            )
                        }
                    }
                } else if (opened.restoredFrom != null) {
                    Text(
                        stringResource(
                            R.string.space_restored_from,
                            stringResource(R.string.space_version, opened.restoredFrom),
                        ),
                        Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp).testTag("space-restore-origin"),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                restoreError?.let { error ->
                    Text(
                        stringResource(error),
                        Modifier.padding(horizontal = 16.dp),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                SpaceDraftError(workspace)
                runtimeError?.let { error ->
                    SpaceRuntimeErrorBanner(
                        error = error,
                        version = opened.number,
                        canRepair = canAuthor && !restoring,
                        onRepair = { instruction ->
                            scope.launch {
                                if (workspace.editRuntimeError(opened)) {
                                    navigation.selectTab(null)
                                    onPrepareRepair(instruction)
                                }
                            }
                        },
                        onDismiss = { runtimeError = null },
                    )
                }
                val space = record
                if (space != null && !viewerError) {
                    val weather = if (contentOptions.weather) rememberSpaceWeather(workspace.store, opened.id) else null
                    SpaceConnectionPanels(
                        spaceId = opened.id,
                        enabled = versionActionsEnabled,
                        onManageMail = { navigation.manageMail(opened.id, it) },
                        onManageDrive = { navigation.driveConnectionId = opened.id },
                        onManageTasks = { navigation.tasksConnectionId = opened.id },
                        weatherAction = if (weather == null) null else {
                            { SpaceWeatherSettings(workspace.store, opened.id, weather, versionActionsEnabled) }
                        },
                        requested = contentOptions.nativePanels,
                    )
                    Box(Modifier.fillMaxWidth().weight(1f)) {
                        key(opened.id, opened.number, calendar?.link) {
                            AndroidView(
                                factory = {
                                    createSpacePlayer(
                                        it,
                                        space,
                                        onFailure = { viewerError = true },
                                        onRuntimeError = { runtimeError = it },
                                        calendarConnected = calendar?.link != null,
                                    )
                                },
                                update = {
                                    it.showCalendar(calendar?.message)
                                    it.showWeather(weather?.message)
                                },
                                modifier = Modifier.fillMaxSize().testTag("space-web-view"),
                                onRelease = { it.destroy() },
                            )
                        }
                    }
                } else {
                    Text(
                        stringResource(if (loading) R.string.space_loading else R.string.space_open_failed),
                        Modifier.padding(16.dp),
                    )
                }
            }
        }
    }
    if (onClose == null) {
        content()
    } else {
        Dialog(onDismissRequest = { if (versionActionsEnabled) onClose() }) {
            // Keep the platform's window constraints. Compose 1.7 measures non-default-width
            // dialogs using the screen dimensions, which can extend below the navigation bar.
            val window = (LocalView.current.parent as DialogWindowProvider).window
            SideEffect {
                if (window.attributes.width != MATCH_PARENT || window.attributes.height != MATCH_PARENT) {
                    window.setLayout(MATCH_PARENT, MATCH_PARENT)
                }
            }
            content()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpaceRuntimeErrorBanner(
    error: SpaceRuntimeError,
    version: Int,
    canRepair: Boolean,
    onRepair: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val label = stringResource(when (error.kind) {
        SpaceRuntimeErrorKind.EXCEPTION -> R.string.space_runtime_exception
        SpaceRuntimeErrorKind.REJECTION -> R.string.space_runtime_rejection
        SpaceRuntimeErrorKind.MODULE_LOAD -> R.string.space_runtime_module
    })
    val location = error.line?.let { line ->
        error.column?.let { stringResource(R.string.space_runtime_location, line, it) }
            ?: stringResource(R.string.space_runtime_line, line)
    }
    val details = listOfNotNull(error.message, location).joinToString("\n")
    val instruction = stringResource(
        R.string.space_runtime_repair_request,
        stringResource(R.string.space_version, version),
        listOfNotNull(label, details.takeIf(String::isNotEmpty)).joinToString("\n"),
    )
    Surface(
        Modifier.fillMaxWidth().testTag("space-runtime-error"),
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
    ) {
        Column(Modifier.padding(start = 16.dp, top = 8.dp, end = 16.dp)) {
            Text(label, style = MaterialTheme.typography.titleSmall)
            if (details.isNotEmpty()) {
                Text(
                    details,
                    Modifier.testTag("space-runtime-details"),
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    onClick = { onRepair(instruction) },
                    enabled = canRepair,
                    modifier = Modifier.testTag("space-runtime-repair"),
                ) { Text(stringResource(R.string.space_runtime_repair)) }
                TextButton(onClick = onDismiss, modifier = Modifier.testTag("space-runtime-dismiss")) {
                    Text(stringResource(R.string.space_close))
                }
            }
        }
    }
}
