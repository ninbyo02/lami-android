package io.github.ninbyo02.lami.ui.screens.home

import android.app.Activity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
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
import io.github.ninbyo02.lami.spaces.SPACE_TASKS_DAILY_LIMIT
import io.github.ninbyo02.lami.spaces.SpaceAccessGrant
import io.github.ninbyo02.lami.spaces.SpaceConnectionFailure
import io.github.ninbyo02.lami.spaces.SpaceConnectionIssue
import io.github.ninbyo02.lami.spaces.SpaceGoogleSession
import io.github.ninbyo02.lami.spaces.SpaceTaskList
import io.github.ninbyo02.lami.spaces.SpaceTasksLists
import io.github.ninbyo02.lami.spaces.SpaceTasksRepository
import io.github.ninbyo02.lami.spaces.SpaceTasksState
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun rememberSpaceTasksRepository(override: SpaceTasksRepository?): SpaceTasksRepository {
    val app = LocalContext.current.applicationContext
    return remember(app, override) { override ?: SpaceTasksRepository.get(app) }
}

@Composable
internal fun observeSpaceTasks(repository: SpaceTasksRepository, spaceId: String): SpaceTasksState {
    val stream = remember(repository, spaceId) { repository.observe(spaceId) }
    val state by stream.collectAsStateWithLifecycle(initialValue = SpaceTasksState())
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
internal fun SpaceTasksConnectButton(enabled: Boolean, onManage: () -> Unit) {
    TextButton(onClick = onManage, enabled = enabled, modifier = Modifier.testTag("space-tasks-open")) {
        Icon(Icons.Outlined.Checklist, contentDescription = null)
        Text(stringResource(R.string.space_tasks_connect), Modifier.padding(start = 8.dp))
    }
}

@Composable
internal fun SpaceTasksPanel(
    state: SpaceTasksState,
    enabled: Boolean,
    expanded: Boolean,
    onManage: () -> Unit,
    onRefresh: () -> Unit,
    onToggle: () -> Unit,
) {
    val link = state.link
    if (link == null) {
        SpaceTasksConnectButton(enabled, onManage)
        return
    }
    val configuration = LocalConfiguration.current
    val locale = configuration.locales.get(0) ?: Locale.getDefault()
    val date = remember(locale) { DateTimeFormatter.ofLocalizedDate(FormatStyle.SHORT).withLocale(locale) }
    val today = LocalDate.now()
    val (todayTasks, overdueTasks) = state.listing?.tasks.orEmpty().filter { it.due <= today }.partition { it.due == today }
    Surface(Modifier.fillMaxWidth().testTag("space-tasks-panel"), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onManage, enabled = enabled, modifier = Modifier.weight(1f).testTag("space-tasks-open")) {
                    Icon(Icons.Outlined.Checklist, contentDescription = null)
                    Text(
                        stringResource(R.string.space_tasks_list_title, taskTitle(link.list.title)),
                        Modifier.padding(start = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = onRefresh, enabled = !state.refreshing, modifier = Modifier.testTag("space-tasks-refresh")) {
                    Icon(Icons.Filled.Refresh, stringResource(R.string.space_tasks_refresh))
                }
                IconButton(onClick = onToggle, modifier = Modifier.testTag("space-tasks-toggle")) {
                    Icon(
                        if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                        stringResource(if (expanded) R.string.space_tasks_collapse else R.string.space_tasks_expand),
                    )
                }
            }
            if (expanded) {
                val issue = state.issue
                if (issue != null) Text(tasksIssueText(issue), Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                when {
                    state.listing == null && issue == null -> Text(
                        stringResource(R.string.space_tasks_loading), Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                    state.listing != null && todayTasks.isEmpty() && overdueTasks.isEmpty() -> Text(
                        stringResource(R.string.space_tasks_empty), Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                    state.listing != null -> LazyColumn(Modifier.fillMaxWidth().heightIn(max = (configuration.screenHeightDp / 4).coerceIn(64, 205).dp)) {
                        if (todayTasks.isNotEmpty()) {
                            item { TasksSectionTitle(R.string.space_tasks_today) }
                            items(todayTasks, key = { it.id }) { task ->
                                ListItem(headlineContent = { Text(taskTitle(task.title), maxLines = 2, overflow = TextOverflow.Ellipsis) })
                            }
                        }
                        if (overdueTasks.isNotEmpty()) {
                            item { TasksSectionTitle(R.string.space_tasks_overdue) }
                            items(overdueTasks, key = { it.id }) { task ->
                                ListItem(
                                    headlineContent = { Text(taskTitle(task.title), maxLines = 2, overflow = TextOverflow.Ellipsis) },
                                    supportingContent = { Text(stringResource(R.string.space_tasks_due_date, date.format(task.due))) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TasksSectionTitle(label: Int) {
    Text(stringResource(label), Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium)
}

private data class TaskListPicker(val session: SpaceGoogleSession, val page: SpaceTasksLists)

@Composable
internal fun SpaceTasksDialog(spaceId: String, onClose: () -> Unit, repositoryOverride: SpaceTasksRepository? = null) {
    val repo = rememberSpaceTasksRepository(repositoryOverride)
    val state = observeSpaceTasks(repo, spaceId)
    val activity = LocalActivity.current
    val scope = rememberCoroutineScope()
    var picker by remember(spaceId) { mutableStateOf<TaskListPicker?>(null) }
    var working by remember(spaceId) { mutableStateOf(false) }
    var awaitingConsent by rememberSaveable(spaceId) { mutableStateOf(false) }
    var issue by remember(spaceId) { mutableStateOf<SpaceConnectionIssue?>(null) }
    val busy = working || awaitingConsent
    val listPicker = picker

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

    suspend fun openLists(session: SpaceGoogleSession) {
        picker = TaskListPicker(session, repo.lists(session))
    }

    fun closePicker() {
        if (listPicker == null) onClose()
        else {
            picker = null
            issue = null
        }
    }

    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        awaitingConsent = false
        if (result.resultCode == Activity.RESULT_OK) {
            runAction { openLists(repo.session(repo.authorization.complete(result.data))) }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) closePicker() },
        title = { Text(stringResource(if (listPicker == null) R.string.space_tasks_connect else R.string.space_tasks_choose_list)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val activeIssue = issue ?: state.issue?.takeIf { listPicker == null }
                if (activeIssue != null) Text(tasksIssueText(activeIssue), color = MaterialTheme.colorScheme.error)
                if (busy) Text(stringResource(R.string.space_tasks_loading))
                if (listPicker == null) {
                    Text(stringResource(R.string.space_tasks_explanation, SPACE_TASKS_DAILY_LIMIT))
                    state.link?.let { link ->
                        Text(link.account.label, style = MaterialTheme.typography.labelLarge)
                        Text(taskTitle(link.list.title), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        TextButton(onClick = { runAction { openLists(repo.session(link.account)) } }, enabled = !busy) {
                            Text(stringResource(R.string.space_tasks_change_list))
                        }
                    }
                    TextButton(
                        onClick = {
                            runAction {
                                val host = activity ?: throw SpaceConnectionFailure(SpaceConnectionIssue.UNAVAILABLE)
                                when (val grant = repo.authorization.authorize(host)) {
                                    is SpaceAccessGrant.Token -> openLists(repo.session(grant))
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
                        modifier = Modifier.testTag("space-tasks-authorize"),
                    ) { Text(stringResource(R.string.space_gmail_choose_account)) }
                } else {
                    if (listPicker.page.lists.isEmpty() && listPicker.page.nextPageToken == null) {
                        Text(stringResource(R.string.space_tasks_no_lists))
                    }
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 240.dp)) {
                        items(listPicker.page.lists, key = SpaceTaskList::id) { list ->
                            TextButton(
                                onClick = {
                                    runAction {
                                        repo.connect(spaceId, listPicker.session, list.id)
                                        onClose()
                                    }
                                },
                                modifier = Modifier.fillMaxWidth().testTag("space-tasks-list-" + list.id),
                                enabled = !busy,
                            ) { Text(taskTitle(list.title), Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis) }
                        }
                        val pageToken = listPicker.page.nextPageToken
                        if (pageToken != null) item {
                            TextButton(
                                onClick = {
                                    runAction {
                                        val more = repo.lists(listPicker.session, pageToken)
                                        picker = listPicker.copy(page = more.copy(
                                            lists = (listPicker.page.lists + more.lists).distinctBy(SpaceTaskList::id),
                                            nextPageToken = more.nextPageToken?.takeUnless { it == pageToken },
                                        ))
                                    }
                                },
                                enabled = !busy,
                            ) { Text(stringResource(R.string.space_tasks_more_lists)) }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = ::closePicker, enabled = !busy) {
                Text(stringResource(if (listPicker == null) R.string.space_close else R.string.space_drive_back))
            }
        },
        dismissButton = {
            if (listPicker == null && state.link != null) {
                TextButton(
                    onClick = { runAction { repo.disconnect(spaceId); onClose() } },
                    enabled = !busy, modifier = Modifier.testTag("space-tasks-disconnect"),
                ) { Text(stringResource(R.string.space_mail_disconnect)) }
            }
        },
    )
}

@Composable
private fun taskTitle(title: String) = title.ifBlank { stringResource(R.string.space_tasks_untitled) }

@Composable
private fun tasksIssueText(issue: SpaceConnectionIssue) = stringResource(when (issue) {
    SpaceConnectionIssue.SIGN_IN_REQUIRED -> R.string.space_tasks_reconnect
    SpaceConnectionIssue.PLAY_SERVICES_REQUIRED -> R.string.space_tasks_play_services
    SpaceConnectionIssue.GOOGLE_REST_BUILD_REQUIRED -> R.string.space_google_separate_build
    SpaceConnectionIssue.SETUP_REQUIRED -> R.string.space_tasks_setup_required
    SpaceConnectionIssue.UNAVAILABLE -> R.string.space_tasks_unavailable
    SpaceConnectionIssue.STORAGE -> R.string.space_tasks_storage_failed
    SpaceConnectionIssue.RESOURCE_UNAVAILABLE -> R.string.space_tasks_list_unavailable
})
