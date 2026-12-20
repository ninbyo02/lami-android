package io.github.ninbyo02.lami.ui.screens.home

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.spaces.SPACE_DRIVE_FILE_LIMIT
import io.github.ninbyo02.lami.spaces.SpaceAccessGrant
import io.github.ninbyo02.lami.spaces.SpaceConnectionFailure
import io.github.ninbyo02.lami.spaces.SpaceConnectionIssue
import io.github.ninbyo02.lami.spaces.SpaceDriveFile
import io.github.ninbyo02.lami.spaces.SpaceDriveFolder
import io.github.ninbyo02.lami.spaces.SpaceDriveFolders
import io.github.ninbyo02.lami.spaces.SpaceDriveRepository
import io.github.ninbyo02.lami.spaces.SpaceDriveState
import io.github.ninbyo02.lami.spaces.SpaceGoogleSession
import io.github.ninbyo02.lami.spaces.driveFolderRef
import io.github.ninbyo02.lami.spaces.isGoogleDriveLink
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Composable
internal fun rememberSpaceDriveRepository(override: SpaceDriveRepository?): SpaceDriveRepository {
    val app = LocalContext.current.applicationContext
    return remember(app, override) { override ?: SpaceDriveRepository.get(app) }
}

@Composable
internal fun observeSpaceDrive(repository: SpaceDriveRepository, spaceId: String): SpaceDriveState {
    val stream = remember(repository, spaceId) { repository.observe(spaceId) }
    val state by stream.collectAsStateWithLifecycle(initialValue = SpaceDriveState())
    var loadFailed by remember(repository) { mutableStateOf(false) }
    LaunchedEffect(repository) {
        try {
            repository.load()
        } catch (_: SpaceConnectionFailure) {
            loadFailed = true
        }
    }
    return if (loadFailed && state.link == null) state.copy(issue = SpaceConnectionIssue.STORAGE) else state
}

@Composable
internal fun SpaceDriveConnectButton(enabled: Boolean, onManage: () -> Unit) {
    TextButton(onClick = onManage, enabled = enabled, modifier = Modifier.testTag("space-drive-open")) {
        Icon(Icons.Outlined.Folder, contentDescription = null)
        Text(stringResource(R.string.space_drive_connect), Modifier.padding(start = 8.dp))
    }
}

@Composable
internal fun SpaceDrivePanel(
    state: SpaceDriveState,
    enabled: Boolean,
    expanded: Boolean,
    onManage: () -> Unit,
    onRefresh: () -> Unit,
    onToggle: () -> Unit,
) {
    val link = state.link
    if (link == null) {
        SpaceDriveConnectButton(enabled, onManage)
        return
    }
    val configuration = LocalConfiguration.current
    val locale = configuration.locales.get(0) ?: Locale.getDefault()
    val date = remember(locale) { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale) }
    Surface(Modifier.fillMaxWidth().testTag("space-drive-panel"), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onManage, enabled = enabled, modifier = Modifier.weight(1f).testTag("space-drive-open")) {
                    Icon(Icons.Outlined.Folder, contentDescription = null)
                    Text(
                        if (link.folder.name.isBlank()) stringResource(R.string.space_drive_name)
                        else stringResource(R.string.space_drive_folder_title, link.folder.name),
                        Modifier.padding(start = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = onRefresh, enabled = !state.refreshing, modifier = Modifier.testTag("space-drive-refresh")) {
                    Icon(Icons.Filled.Refresh, stringResource(R.string.space_drive_refresh))
                }
                IconButton(onClick = onToggle, modifier = Modifier.testTag("space-drive-toggle")) {
                    Icon(
                        if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                        stringResource(if (expanded) R.string.space_drive_collapse else R.string.space_drive_expand),
                    )
                }
            }
            if (expanded) {
                val listing = state.listing
                val issue = state.issue
                if (issue != null) {
                    Text(driveIssueText(issue), Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                }
                when {
                    listing == null && issue == null -> Text(
                        stringResource(R.string.space_drive_loading), Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                    listing?.files?.isEmpty() == true -> Text(
                        stringResource(R.string.space_drive_empty), Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                    listing != null -> LazyColumn(Modifier.fillMaxWidth().heightIn(max = (configuration.screenHeightDp / 4).coerceIn(64, 205).dp)) {
                        items(listing.files, key = SpaceDriveFile::id) { file -> DriveFileRow(file, date) }
                    }
                }
            }
        }
    }
}

@Composable
private fun DriveFileRow(file: SpaceDriveFile, date: DateFormat) {
    val context = LocalContext.current
    val url = remember(file.openUrl) { file.openUrl.toHttpUrlOrNull()?.takeIf { it.isGoogleDriveLink() } }
    val kind = driveFileKind(file.mimeType)
    val detail = file.modifiedAt?.let { stringResource(R.string.space_drive_file_detail, kind, date.format(Date(it))) } ?: kind
    ListItem(
        headlineContent = { Text(file.name.ifBlank { stringResource(R.string.space_drive_untitled) }, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        supportingContent = { Text(detail, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        modifier = Modifier.clickable(enabled = url != null) {
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(requireNotNull(url).toString())).addCategory(Intent.CATEGORY_BROWSABLE))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(context, R.string.space_drive_open_failed, Toast.LENGTH_SHORT).show()
            }
        },
    )
}

@Composable
private fun driveFileKind(mimeType: String) = stringResource(when {
    mimeType == "application/vnd.google-apps.document" -> R.string.space_drive_document
    mimeType == "application/vnd.google-apps.spreadsheet" -> R.string.space_drive_spreadsheet
    mimeType == "application/vnd.google-apps.presentation" -> R.string.space_drive_presentation
    mimeType == "application/pdf" -> R.string.space_drive_pdf
    mimeType.startsWith("image/") -> R.string.space_drive_image
    mimeType.startsWith("audio/") -> R.string.space_drive_audio
    mimeType.startsWith("video/") -> R.string.space_drive_video
    mimeType == "application/vnd.google-apps.shortcut" -> R.string.space_drive_shortcut
    else -> R.string.space_drive_file
})

private data class DrivePicker(
    val session: SpaceGoogleSession,
    val path: List<SpaceDriveFolder>,
    val children: SpaceDriveFolders,
) {
    val current get() = path.last()
}

@Composable
internal fun SpaceDriveDialog(spaceId: String, onClose: () -> Unit, repositoryOverride: SpaceDriveRepository? = null) {
    val repo = rememberSpaceDriveRepository(repositoryOverride)
    val state = observeSpaceDrive(repo, spaceId)
    val activity = LocalActivity.current
    val scope = rememberCoroutineScope()
    var picker by remember(spaceId) { mutableStateOf<DrivePicker?>(null) }
    var working by remember(spaceId) { mutableStateOf(false) }
    var awaitingConsent by rememberSaveable(spaceId) { mutableStateOf(false) }
    var issue by remember(spaceId) { mutableStateOf<SpaceConnectionIssue?>(null) }
    var enteringLink by remember(spaceId) { mutableStateOf(false) }
    var folderLink by remember(spaceId) { mutableStateOf("") }
    val busy = working || awaitingConsent
    val browser = picker

    fun runAction(action: suspend () -> Unit) {
        if (working) return
        working = true
        issue = null
        scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                issue = (failure as? SpaceConnectionFailure)?.issue ?: SpaceConnectionIssue.UNAVAILABLE
            } finally {
                working = false
            }
        }
    }

    suspend fun browse(session: SpaceGoogleSession, path: List<SpaceDriveFolder>) {
        picker = DrivePicker(session, path, repo.folders(session, path.last().ref))
        enteringLink = false
        folderLink = ""
    }

    suspend fun start(session: SpaceGoogleSession) = browse(session, listOf(repo.root(session)))

    fun closePicker() {
        if (browser == null) onClose()
        else {
            picker = null
            issue = null
            enteringLink = false
            folderLink = ""
        }
    }

    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        awaitingConsent = false
        if (result.resultCode == Activity.RESULT_OK) {
            runAction { start(repo.session(repo.authorization.complete(result.data))) }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) closePicker() },
        title = { Text(stringResource(if (browser == null) R.string.space_drive_connect else R.string.space_drive_select_folder)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val activeIssue = issue ?: state.issue?.takeIf { browser == null }
                if (activeIssue != null) Text(driveIssueText(activeIssue), color = MaterialTheme.colorScheme.error)
                if (busy) Text(stringResource(R.string.space_drive_loading))
                if (browser == null) {
                    Text(stringResource(R.string.space_drive_explanation, SPACE_DRIVE_FILE_LIMIT))
                    val link = state.link
                    if (link != null) {
                        Text(link.account.label, style = MaterialTheme.typography.labelLarge)
                        Text(link.folder.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        TextButton(onClick = { runAction { start(repo.session(link.account)) } }, enabled = !busy) {
                            Text(stringResource(R.string.space_drive_change_folder))
                        }
                    }
                    TextButton(
                        onClick = {
                            runAction {
                                val host = activity ?: throw SpaceConnectionFailure(SpaceConnectionIssue.UNAVAILABLE)
                                when (val grant = repo.authorization.authorize(host)) {
                                    is SpaceAccessGrant.Token -> start(repo.session(grant))
                                    is SpaceAccessGrant.Consent -> {
                                        awaitingConsent = true
                                        try {
                                            consent.launch(IntentSenderRequest.Builder(grant.intent.intentSender).build())
                                        } catch (failure: RuntimeException) {
                                            awaitingConsent = false
                                            throw failure
                                        }
                                    }
                                    null -> Unit
                                }
                            }
                        },
                        enabled = !busy,
                        modifier = Modifier.testTag("space-drive-authorize"),
                    ) { Text(stringResource(R.string.space_gmail_choose_account)) }
                } else {
                    Text(browser.current.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (browser.path.size > 1) {
                        TextButton(onClick = { runAction { browse(browser.session, browser.path.dropLast(1)) } }, enabled = !busy) {
                            Text(stringResource(R.string.space_drive_parent))
                        }
                    }
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 210.dp)) {
                        items(browser.children.folders, key = { it.ref.id }) { folder ->
                            TextButton(
                                onClick = { runAction { browse(browser.session, browser.path + folder) } },
                                modifier = Modifier.fillMaxWidth().testTag("space-drive-folder-" + folder.ref.id),
                                enabled = !busy,
                            ) {
                                Text(folder.name.ifBlank { stringResource(R.string.space_drive_untitled) }, maxLines = 2,
                                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            }
                        }
                        val page = browser.children.nextPageToken
                        if (page != null) item {
                            TextButton(
                                onClick = {
                                    runAction {
                                        val next = repo.folders(browser.session, browser.current.ref, page)
                                        picker = browser.copy(children = next.copy(
                                            folders = (browser.children.folders + next.folders).distinctBy { it.ref.id },
                                            nextPageToken = next.nextPageToken?.takeUnless { it == page },
                                        ))
                                    }
                                },
                                enabled = !busy,
                            ) { Text(stringResource(R.string.space_drive_more_folders)) }
                        }
                    }
                    if (enteringLink) {
                        OutlinedTextField(
                            value = folderLink, onValueChange = { folderLink = it }, singleLine = true, enabled = !busy,
                            label = { Text(stringResource(R.string.space_drive_folder_link)) },
                        )
                        TextButton(
                            onClick = {
                                runAction {
                                    val ref = driveFolderRef(folderLink) ?: throw SpaceConnectionFailure(SpaceConnectionIssue.RESOURCE_UNAVAILABLE)
                                    browse(browser.session, browser.path + repo.folder(browser.session, ref))
                                }
                            },
                            enabled = !busy && folderLink.isNotBlank(),
                        ) { Text(stringResource(R.string.space_drive_open_folder)) }
                    } else {
                        TextButton(onClick = { enteringLink = true }, enabled = !busy) {
                            Text(stringResource(R.string.space_drive_enter_link))
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (browser == null) {
                TextButton(onClick = onClose, enabled = !busy) { Text(stringResource(R.string.space_close)) }
            } else {
                TextButton(
                    onClick = {
                        runAction {
                            repo.connect(spaceId, browser.session, browser.current.ref)
                            onClose()
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.testTag("space-drive-select"),
                ) { Text(stringResource(R.string.space_drive_choose_folder)) }
            }
        },
        dismissButton = {
            if (browser != null) {
                TextButton(onClick = ::closePicker, enabled = !busy) { Text(stringResource(R.string.space_drive_back)) }
            } else if (state.link != null) {
                TextButton(
                    onClick = { runAction { repo.disconnect(spaceId); onClose() } },
                    enabled = !busy, modifier = Modifier.testTag("space-drive-disconnect"),
                ) { Text(stringResource(R.string.space_mail_disconnect)) }
            }
        },
    )
}

@Composable
private fun driveIssueText(issue: SpaceConnectionIssue) = stringResource(when (issue) {
    SpaceConnectionIssue.SIGN_IN_REQUIRED -> R.string.space_drive_reconnect
    SpaceConnectionIssue.PLAY_SERVICES_REQUIRED -> R.string.space_drive_play_services
    SpaceConnectionIssue.GOOGLE_REST_BUILD_REQUIRED -> R.string.space_google_separate_build
    SpaceConnectionIssue.SETUP_REQUIRED -> R.string.space_drive_setup_required
    SpaceConnectionIssue.UNAVAILABLE -> R.string.space_drive_unavailable
    SpaceConnectionIssue.STORAGE -> R.string.space_drive_storage_failed
    SpaceConnectionIssue.RESOURCE_UNAVAILABLE -> R.string.space_drive_folder_unavailable
})
