package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.entity.MessageStatus
import io.github.ninbyo02.lami.spaces.SavedSpace
import io.github.ninbyo02.lami.spaces.SPACE_IMAGE_LIMIT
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
import io.github.ninbyo02.lami.viewmodels.OllamaViewModel
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class SpaceDraft(
    val selection: SpaceDraftSelection,
    val saved: SavedSpace?,
    val repairCode: SavedSpace? = null,
    val addedImages: List<SpaceImage> = emptyList(),
) {
    val id: String get() = selection.id
    val images: List<SpaceImage> = ((repairCode ?: saved)?.images.orEmpty() + addedImages).distinctBy(SpaceImage::id)

    fun prepare(instruction: String, status: SpaceStatus?): SpaceSubmission {
        val request = SpaceRequest(id, saved?.version?.number ?: 0, instruction, selection.repair, images.map(SpaceImage::id))
        val previousError = (status as? SpaceStatus.Error)
            ?.takeIf { it.request.id == id && it.request.repairSource == selection.repair }?.message
        val source = (repairCode ?: saved)?.source
        return SpaceSubmission(request.historyText(), request.modelPrompt(source, previousError))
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

    suspend fun retry(request: SpaceRequest): Boolean =
        selectDraft(SpaceDraftSelection(request.id, request.repairSource, request.imageIds))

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
        val selection = draft?.selection ?: return
        if (imageId in selection.addedImageIds) {
            selectDraft(selection.copy(addedImageIds = selection.addedImageIds - imageId))
        }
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
        val statusSpaceId = when (current) {
            is SpaceStatus.Saved -> current.version.id
            is SpaceStatus.Error -> current.request.id
            else -> null
        }
        if (current != SpaceStatus.Checking && (draft?.id == restored.id || statusSpaceId == restored.id)) {
            status = SpaceStatus.Saved(restored)
        }
        return restored
    }

    private suspend fun loadDraft(selection: SpaceDraftSelection): SpaceDraft {
        val saved = store.read(selection.id)
        val repairCode = selection.repair?.let { repair ->
            saved?.takeIf { it.version.number == repair.version } ?: store.read(selection.id, repair.version)
                ?: throw IOException("The version being repaired could not be read")
        }
        return SpaceDraft(selection, saved, repairCode, selection.addedImageIds.map { store.image(selection.id, it) })
    }

    private suspend fun selectDraft(selection: SpaceDraftSelection?, requiresSavedVersion: Boolean = false): Boolean {
        val currentChatId = chatId ?: return false
        if (!draftReady) return false
        updatingDraft = true
        draftError = false
        imageError = null
        try {
            val next = selection?.let { loadDraft(it) }
            if (requiresSavedVersion && next?.saved == null) {
                draftError = true
                return false
            }
            store.setDraftSelection(currentChatId, selection)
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

        suspend fun showFailure(message: String) {
            workspace.status = SpaceStatus.Error(request, message, workspace.store.read(request.id)?.version)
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
            workspace.status = SpaceStatus.Saved(version)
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
    if (!workspace.libraryOpen && opened == null && placement == null && mailConnectionId == null &&
        driveConnectionId == null && tasksConnectionId == null
    ) return
    val scope = rememberCoroutineScope()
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
    var record by remember(opened) { mutableStateOf<SavedSpace?>(null) }
    var versions by remember(opened.id) { mutableStateOf<List<SpaceVersion>>(emptyList()) }
    var loading by remember(opened) { mutableStateOf(true) }
    var viewerError by remember(opened) { mutableStateOf(false) }
    var runtimeError by remember(opened) { mutableStateOf<SpaceRuntimeError?>(null) }
    var versionsOpen by remember(opened.id) { mutableStateOf(false) }
    var restoring by remember(opened) { mutableStateOf(false) }
    var restoreError by remember(opened) { mutableStateOf<Int?>(null) }
    val calendar = rememberSpaceCalendar(workspace.store, opened.id)
    LaunchedEffect(workspace, opened) {
        record = workspace.store.read(opened.id, opened.number)
        loading = false
    }
    LaunchedEffect(workspace, opened.id, latestSaved?.number) {
        versions = workspace.store.versions(opened.id)
    }
    val latest = latestSaved ?: versions.firstOrNull()
    val isHistorical = latest != null && opened.number < latest.number
    val versionActionsEnabled = !restoring && workspace.draftReady
    val content: @Composable () -> Unit = {
        Surface(Modifier.fillMaxSize().testTag("space-viewer")) {
            Column {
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
                    SpaceCalendarButton(workspace.store, opened.id, calendar, enabled = record != null && !restoring)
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
                    SpaceConnectionPanels(
                        spaceId = opened.id,
                        enabled = versionActionsEnabled,
                        onManageMail = { navigation.manageMail(opened.id, it) },
                        onManageDrive = { navigation.driveConnectionId = opened.id },
                        onManageTasks = { navigation.tasksConnectionId = opened.id },
                    )
                    key(opened.id, opened.number, calendar.link) {
                        AndroidView(
                            factory = {
                                createSpacePlayer(
                                    it,
                                    space,
                                    onFailure = { viewerError = true },
                                    onRuntimeError = { runtimeError = it },
                                    calendarConnected = calendar.link != null,
                                )
                            },
                            update = { it.showCalendar(calendar.message) },
                            modifier = Modifier.fillMaxWidth().weight(1f).testTag("space-web-view"),
                            onRelease = { it.destroy() },
                        )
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
        Dialog(
            onDismissRequest = { if (versionActionsEnabled) onClose() },
            properties = DialogProperties(usePlatformDefaultWidth = false),
            content = content,
        )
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
