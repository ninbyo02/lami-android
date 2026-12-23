package io.github.ninbyo02.lami.ui.screens.home

import android.app.Activity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material.icons.outlined.CalendarToday
import androidx.compose.material.icons.outlined.MailOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.spaces.SPACE_INBOX_LIMIT
import io.github.ninbyo02.lami.spaces.SpaceConnectionFailure
import io.github.ninbyo02.lami.spaces.SpaceAccessGrant
import io.github.ninbyo02.lami.spaces.SpaceMailInbox
import io.github.ninbyo02.lami.spaces.SpaceConnectionIssue
import io.github.ninbyo02.lami.spaces.SpaceDriveRepository
import io.github.ninbyo02.lami.spaces.SpaceMailMessage
import io.github.ninbyo02.lami.spaces.SpaceMailProvider
import io.github.ninbyo02.lami.spaces.SpaceMailRepository
import io.github.ninbyo02.lami.spaces.SpaceNativePanel
import io.github.ninbyo02.lami.spaces.SpaceStore
import io.github.ninbyo02.lami.spaces.SpaceTasksRepository
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@Composable
private fun rememberMailRepository(provider: SpaceMailProvider, override: SpaceMailRepository?): SpaceMailRepository {
    val app = LocalContext.current.applicationContext
    return remember(app, provider, override) { override ?: SpaceMailRepository.get(app, provider) }
}

@Composable
private fun observeSpaceMail(repository: SpaceMailRepository, spaceId: String): SpaceMailInbox {
    val stream = remember(repository, spaceId) { repository.observe(spaceId) }
    val state by stream.collectAsStateWithLifecycle(initialValue = SpaceMailInbox())
    var loadFailed by remember(repository) { mutableStateOf(false) }
    LaunchedEffect(repository) {
        try {
            repository.load()
        } catch (_: SpaceConnectionFailure) {
            loadFailed = true
        }
    }
    return if (loadFailed && state.account == null) state.copy(issue = SpaceConnectionIssue.STORAGE) else state
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SpaceConnectionPanels(
    spaceId: String,
    enabled: Boolean,
    onManageMail: (SpaceMailProvider) -> Unit,
    onManageDrive: () -> Unit,
    onManageTasks: () -> Unit,
    gmailOverride: SpaceMailRepository? = null,
    hotmailOverride: SpaceMailRepository? = null,
    driveOverride: SpaceDriveRepository? = null,
    tasksOverride: SpaceTasksRepository? = null,
    weatherAction: (@Composable () -> Unit)? = null,
    requested: Set<SpaceNativePanel> = emptySet(),
) {
    val gmailProvider = SpaceMailProvider.GMAIL
    val hotmailProvider = SpaceMailProvider.HOTMAIL
    val gmail = rememberMailRepository(gmailProvider, gmailOverride)
    val hotmail = rememberMailRepository(hotmailProvider, hotmailOverride)
    val drive = rememberSpaceDriveRepository(driveOverride)
    val tasks = rememberSpaceTasksRepository(tasksOverride)
    val gmailState = observeSpaceMail(gmail, spaceId)
    val hotmailState = observeSpaceMail(hotmail, spaceId)
    val driveState = observeSpaceDrive(drive, spaceId)
    val tasksState = observeSpaceTasks(tasks, spaceId)
    val scope = rememberCoroutineScope()
    RefreshWhileViewing(gmailState.account?.id, gmail.foregroundIntervalMillis) { gmail.refresh(it) }
    RefreshWhileViewing(hotmailState.account?.id, hotmail.foregroundIntervalMillis) { hotmail.refresh(it) }
    RefreshWhileViewing(spaceId.takeIf { driveState.link != null }, drive.foregroundIntervalMillis) { drive.refresh(it) }
    RefreshWhileViewing(spaceId.takeIf { tasksState.link != null }, tasks.foregroundIntervalMillis) { tasks.refresh(it) }
    var selected by rememberSaveable(spaceId) { mutableStateOf<String?>(null) }
    var collapsed by rememberSaveable(spaceId) { mutableStateOf(false) }

    val linked = listOfNotNull(
        "tasks".takeIf { tasksState.link != null },
        "drive".takeIf { driveState.link != null },
        gmailProvider.tag.takeIf { gmailState.account != null },
        hotmailProvider.tag.takeIf { hotmailState.account != null },
    )
    val visible = requested.mapTo(mutableSetOf(), SpaceNativePanel::tag).apply { addAll(linked) }
    val expanded = if (collapsed) null else selected?.takeIf { it in linked } ?: linked.firstOrNull()
    fun toggle(provider: String) {
        collapsed = expanded == provider
        selected = provider
    }

    if (visible.isEmpty() && weatherAction == null) return
    if (linked.isEmpty()) {
        FlowRow {
            if (gmailProvider.tag in visible) MailConnectionButton(gmailProvider, enabled, onManage = { onManageMail(gmailProvider) })
            if (hotmailProvider.tag in visible) MailConnectionButton(hotmailProvider, enabled, onManage = { onManageMail(hotmailProvider) })
            if ("drive" in visible) SpaceDriveConnectButton(enabled, onManageDrive)
            if ("tasks" in visible) SpaceTasksConnectButton(enabled, onManageTasks)
            weatherAction?.invoke()
        }
    } else {
        Column {
            if (gmailProvider.tag in visible) {
                SpaceMailPanel(gmailProvider, gmail, gmailState, enabled, expanded == gmailProvider.tag,
                    onManage = { onManageMail(gmailProvider) }, onToggle = { toggle(gmailProvider.tag) })
            }
            if (hotmailProvider.tag in visible) {
                SpaceMailPanel(hotmailProvider, hotmail, hotmailState, enabled, expanded == hotmailProvider.tag,
                    onManage = { onManageMail(hotmailProvider) }, onToggle = { toggle(hotmailProvider.tag) })
            }
            if ("drive" in visible) {
                SpaceDrivePanel(driveState, enabled, expanded == "drive", onManageDrive,
                    onRefresh = { scope.launch { drive.refresh(spaceId, force = true) } }, onToggle = { toggle("drive") })
            }
            if ("tasks" in visible) {
                SpaceTasksPanel(tasksState, enabled, expanded == "tasks", onManageTasks,
                    onRefresh = { scope.launch { tasks.refresh(spaceId, force = true) } }, onToggle = { toggle("tasks") })
            }
            if (weatherAction != null) FlowRow { weatherAction() }
        }
    }
}

@Composable
internal fun SpaceConnectionSettingsDialog(
    store: SpaceStore,
    spaceId: String,
    enabled: Boolean,
    onManageMail: (SpaceMailProvider) -> Unit,
    onManageDrive: () -> Unit,
    onManageTasks: () -> Unit,
    onDismiss: () -> Unit,
) {
    var calendarOpen by rememberSaveable(spaceId) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.space_connection_settings)) },
        text = {
            Column(Modifier.fillMaxWidth()) {
                TextButton(onClick = { calendarOpen = true }, enabled = enabled,
                    modifier = Modifier.testTag("space-settings-calendar")) {
                    Icon(Icons.Outlined.CalendarToday, contentDescription = null)
                    Text(stringResource(R.string.space_calendar_connect), Modifier.padding(start = 8.dp))
                }
                MailConnectionButton(SpaceMailProvider.GMAIL, enabled) { onManageMail(SpaceMailProvider.GMAIL) }
                MailConnectionButton(SpaceMailProvider.HOTMAIL, enabled) { onManageMail(SpaceMailProvider.HOTMAIL) }
                SpaceDriveConnectButton(enabled, onManageDrive)
                SpaceTasksConnectButton(enabled, onManageTasks)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.space_close)) } },
    )
    if (calendarOpen) {
        val calendar = rememberSpaceCalendar(store, spaceId)
        SpaceCalendarLinkDialog(store, spaceId, calendar) { calendarOpen = false }
    }
}

@Composable
private fun RefreshWhileViewing(target: String?, intervalMillis: Long, refresh: suspend (String) -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestRefresh by rememberUpdatedState(refresh)
    LaunchedEffect(target, intervalMillis, lifecycle) {
        if (target == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) {
                latestRefresh(target)
                delay(intervalMillis)
            }
        }
    }
}

@Composable
private fun MailConnectionButton(provider: SpaceMailProvider, enabled: Boolean, onManage: () -> Unit) {
    TextButton(onClick = onManage, enabled = enabled, modifier = Modifier.testTag("space-${provider.tag}-open")) {
        Icon(Icons.Outlined.MailOutline, contentDescription = null)
        Text(stringResource(R.string.space_mail_connect, provider.displayName), Modifier.padding(start = 8.dp))
    }
}

@Composable
private fun SpaceMailPanel(
    provider: SpaceMailProvider,
    repository: SpaceMailRepository,
    state: SpaceMailInbox,
    enabled: Boolean,
    expanded: Boolean,
    onManage: () -> Unit,
    onToggle: () -> Unit,
) {
    val account = state.account
    if (account == null) {
        MailConnectionButton(provider, enabled, onManage)
        return
    }

    val scope = rememberCoroutineScope()
    val configuration = LocalConfiguration.current
    val locale = configuration.locales.get(0) ?: Locale.getDefault()
    val listHeight = (configuration.screenHeightDp / 4).coerceIn(64, 205).dp
    val date = remember(locale) { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale) }
    val checkedAt = state.inbox?.checkedAt?.let { date.format(Date(it)) }
    val prefix = "space-${provider.tag}"
    Surface(Modifier.fillMaxWidth().testTag("$prefix-panel"), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onManage, enabled = enabled, modifier = Modifier.testTag("$prefix-open")) {
                    Icon(Icons.Outlined.MailOutline, contentDescription = null)
                    Text(stringResource(R.string.space_mail_heading, provider.displayName), Modifier.padding(start = 8.dp))
                }
                Text(
                    checkedAt?.let { stringResource(R.string.space_mail_updated, it) }.orEmpty(),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                IconButton(
                    onClick = { scope.launch { repository.refresh(account.id, force = true) } },
                    enabled = !state.refreshing,
                    modifier = Modifier.testTag("$prefix-refresh"),
                ) {
                    Icon(Icons.Filled.Refresh, stringResource(R.string.space_mail_refresh, provider.displayName))
                }
                IconButton(onClick = onToggle, modifier = Modifier.testTag("$prefix-toggle")) {
                    Icon(
                        if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                        stringResource(if (expanded) R.string.space_mail_collapse else R.string.space_mail_expand, provider.displayName),
                    )
                }
            }
            if (expanded) {
                val messages = state.inbox?.messages
                val issue = state.issue
                if (issue != null) {
                    Text(mailIssueText(provider, issue), Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp))
                }
                when {
                    messages == null && issue == null -> Text(
                        stringResource(R.string.space_mail_loading, provider.displayName),
                        Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                    )
                    messages?.isEmpty() == true -> Text(
                        stringResource(R.string.space_mail_empty, provider.displayName),
                        Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                    )
                    messages != null -> LazyColumn(Modifier.fillMaxWidth().heightIn(max = listHeight)) {
                        items(messages, key = SpaceMailMessage::id) { mail -> MailInboxRow(mail, date) }
                    }
                }
            }
        }
    }
}

@Composable
private fun MailInboxRow(mail: SpaceMailMessage, date: DateFormat) {
    val unread = if (mail.unread) stringResource(R.string.space_mail_unread) else null
    Column(
        Modifier.fillMaxWidth().semantics { if (unread != null) stateDescription = unread }
            .padding(horizontal = 16.dp, vertical = 7.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                mail.sender.ifBlank { stringResource(R.string.space_mail_no_sender) },
                Modifier.weight(1f),
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(date.format(Date(mail.receivedAt)), style = MaterialTheme.typography.labelSmall)
        }
        Text(
            mail.subject.ifBlank { stringResource(R.string.space_mail_no_subject) },
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (mail.unread) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun SpaceMailDialog(
    spaceId: String,
    provider: SpaceMailProvider,
    onClose: () -> Unit,
    repositoryOverride: SpaceMailRepository? = null,
) {
    val repository = rememberMailRepository(provider, repositoryOverride)
    val state = observeSpaceMail(repository, spaceId)
    val activity = LocalActivity.current
    val scope = rememberCoroutineScope()
    var working by remember(spaceId, provider) { mutableStateOf(false) }
    var awaitingConsent by rememberSaveable(spaceId, provider) { mutableStateOf(false) }
    var issue by remember(spaceId, provider) { mutableStateOf<SpaceConnectionIssue?>(null) }
    val busy = working || awaitingConsent
    val prefix = "space-${provider.tag}"

    fun runConnection(change: suspend () -> Unit) {
        if (working) return
        working = true
        issue = null
        scope.launch {
            try {
                change()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                issue = (failure as? SpaceConnectionFailure)?.issue ?: SpaceConnectionIssue.UNAVAILABLE
            } finally {
                working = false
            }
        }
    }

    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        awaitingConsent = false
        if (result.resultCode == Activity.RESULT_OK) {
            runConnection {
                repository.connect(spaceId, repository.authorization.complete(result.data))
                onClose()
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text(stringResource(R.string.space_mail_connect, provider.displayName)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.space_mail_explanation, SPACE_INBOX_LIMIT))
                state.account?.let { Text(it.label, style = MaterialTheme.typography.labelLarge) }
                (issue ?: state.issue)?.let { Text(mailIssueText(provider, it), color = MaterialTheme.colorScheme.error) }
                if (busy) Text(stringResource(R.string.space_mail_loading, provider.displayName))
                TextButton(
                    onClick = {
                        runConnection {
                            val host = activity ?: throw SpaceConnectionFailure(SpaceConnectionIssue.UNAVAILABLE)
                            when (val grant = repository.authorization.authorize(host)) {
                                is SpaceAccessGrant.Token -> {
                                    repository.connect(spaceId, grant)
                                    onClose()
                                }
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
                    modifier = Modifier.testTag("$prefix-authorize"),
                    enabled = !busy,
                ) {
                    Text(stringResource(when (provider) {
                        SpaceMailProvider.GMAIL -> R.string.space_gmail_choose_account
                        SpaceMailProvider.HOTMAIL -> R.string.space_hotmail_choose_account
                    }))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onClose, enabled = !busy) { Text(stringResource(R.string.space_close)) }
        },
        dismissButton = {
            if (state.account != null) {
                TextButton(
                    onClick = { runConnection { repository.disconnect(spaceId); onClose() } },
                    modifier = Modifier.testTag("$prefix-disconnect"),
                    enabled = !busy,
                ) { Text(stringResource(R.string.space_mail_disconnect)) }
            }
        },
    )
}

@Composable
private fun mailIssueText(provider: SpaceMailProvider, issue: SpaceConnectionIssue): String = when (issue) {
    SpaceConnectionIssue.SIGN_IN_REQUIRED -> stringResource(R.string.space_mail_reconnect, provider.displayName)
    SpaceConnectionIssue.PLAY_SERVICES_REQUIRED -> stringResource(R.string.space_gmail_play_services)
    SpaceConnectionIssue.GOOGLE_REST_BUILD_REQUIRED -> stringResource(R.string.space_google_separate_build)
    SpaceConnectionIssue.SETUP_REQUIRED -> stringResource(when (provider) {
        SpaceMailProvider.GMAIL -> R.string.space_gmail_setup_required
        SpaceMailProvider.HOTMAIL -> R.string.space_hotmail_setup_required
    })
    SpaceConnectionIssue.UNAVAILABLE, SpaceConnectionIssue.RESOURCE_UNAVAILABLE ->
        stringResource(R.string.space_mail_unavailable, provider.displayName)
    SpaceConnectionIssue.STORAGE -> stringResource(R.string.space_mail_storage_failed, provider.displayName)
}
