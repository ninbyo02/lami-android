package io.github.ninbyo02.lami.ui.screens.task

import android.Manifest
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.ninbyo02.lami.BuildConfig
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.skills.calendar.hasCalendarReadPermission
import io.github.ninbyo02.lami.task.AgentTask
import io.github.ninbyo02.lami.task.AndroidTaskClock
import io.github.ninbyo02.lami.task.ApprovalState
import io.github.ninbyo02.lami.task.CommandKind
import io.github.ninbyo02.lami.task.StepState
import io.github.ninbyo02.lami.task.TaskApproval
import io.github.ninbyo02.lami.task.TaskBlock
import io.github.ninbyo02.lami.task.TaskCapability
import io.github.ninbyo02.lami.task.TaskControl
import io.github.ninbyo02.lami.task.TaskPlan
import io.github.ninbyo02.lami.task.TaskRuntime
import io.github.ninbyo02.lami.task.TaskSnapshot
import io.github.ninbyo02.lami.task.TaskState
import io.github.ninbyo02.lami.task.TaskStep
import io.github.ninbyo02.lami.task.TaskStepSnapshot
import io.github.ninbyo02.lami.task.calendarTaskQuery
import io.github.ninbyo02.lami.task.canCancel
import io.github.ninbyo02.lami.task.canDelete
import io.github.ninbyo02.lami.task.canPause
import io.github.ninbyo02.lami.task.canResume
import io.github.ninbyo02.lami.task.canRetry
import io.github.ninbyo02.lami.task.isExpired
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun TaskCenterRoute(
    runtime: TaskRuntime,
    chatId: Int?,
    onBack: () -> Unit,
    onOpenChat: (Int) -> Unit,
    initialTaskId: String? = null,
) {
    val model: TaskCenterViewModel = viewModel { TaskCenterViewModel(runtime) }
    val interaction by model.interaction.collectAsStateWithLifecycle()
    var codeModeOpen by remember { mutableStateOf(false) }
    var mcpOpen by rememberSaveable { mutableStateOf(false) }
    if (mcpOpen) McpSessionDialog(onDismiss = { mcpOpen = false })
    var detailId by rememberSaveable { mutableStateOf(initialTaskId) }
    var projectTitle by rememberSaveable { mutableStateOf("") }
    var showHistory by rememberSaveable { mutableStateOf(false) }
    val selectedTaskId = detailId
    val tasks = if (selectedTaskId == null) key(showHistory) {
        val list by (if (showHistory) model.history else model.tasks).collectAsStateWithLifecycle()
        list
    } else null
    val detailState = selectedTaskId?.let { id ->
        key(id) {
            val source = remember { model.detail(id) }
            val state by source.collectAsStateWithLifecycle(initialValue = null)
            state
        }
    }
    val detail = detailState?.snapshot
    var deleteTarget by remember(selectedTaskId) { mutableStateOf<AgentTask?>(null) }
    val taskListScroll = rememberLazyListState()
    val historyScroll = rememberLazyListState()
    val listScroll = when {
        selectedTaskId != null -> key(selectedTaskId) { rememberLazyListState() }
        showHistory -> historyScroll
        else -> taskListScroll
    }
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var permissionTaskId by rememberSaveable { mutableStateOf<String?>(null) }
    val requestCalendarPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val taskId = permissionTaskId
        permissionTaskId = null
        if (granted && taskId != null) scope.launch {
            lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
            val task = model.detail(taskId).first().snapshot?.task
            if (task?.blockedReason == TaskBlock.CALENDAR_PERMISSION_REQUIRED && hasCalendarReadPermission(context)) {
                model.command(task, CommandKind.RESUME)
            }
        }
    }
    fun command(task: AgentTask, kind: CommandKind) {
        if (kind == CommandKind.RESUME && task.blockedReason == TaskBlock.CALENDAR_PERMISSION_REQUIRED &&
            !hasCalendarReadPermission(context)
        ) {
            permissionTaskId = task.id
            requestCalendarPermission.launch(Manifest.permission.READ_CALENDAR)
        } else model.command(task, kind)
    }
    val canSubmit = (tasks != null || detail != null) &&
        !interaction.pending && !interaction.loadFailed && permissionTaskId == null
    if (BuildConfig.DEBUG && codeModeOpen) {
        CodeModePlanDialog(
            canSubmit = canSubmit,
            onDismiss = { codeModeOpen = false },
            onCreate = { plan ->
                codeModeOpen = false
                model.create(chatId, plan, projectTitle)
            },
        )
    }
    val back = { if (detailId != null && initialTaskId == null) detailId = null else onBack() }
    BackHandler(enabled = detailId != null && initialTaskId == null, onBack = back)
    Scaffold(
        modifier = Modifier.testTag("task_center"),
        topBar = {
            Column {
                TopAppBar(
                    title = { Text(if (detailId != null) "タスクの詳細" else stringResource(R.string.task_center_title)) },
                    navigationIcon = {
                        IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "戻る") }
                    },
                )
                if (selectedTaskId == null) {
                    TabRow(selectedTabIndex = if (showHistory) 1 else 0) {
                        Tab(selected = !showHistory, onClick = { showHistory = false },
                            modifier = Modifier.testTag("task_list_tab"),
                            text = { Text(stringResource(R.string.task_center_list_tab)) })
                        Tab(selected = showHistory, onClick = { showHistory = true },
                            modifier = Modifier.testTag("task_history_tab"),
                            text = { Text(stringResource(R.string.task_center_history_tab)) })
                    }
                }
            }
        },
    ) { insets ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(insets),
            state = listScroll,
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            interaction.notice?.let { notice -> item { Text(notice, color = MaterialTheme.colorScheme.error) } }
            if (detailId != null && detail != null) {
                item {
                    TaskCard(detail, canSubmit, onCommand = { command(detail.task, it) },
                        onReview = model::selectApproval, onOpenChat = onOpenChat,
                        onDelete = if (detail.task.canDelete()) ({ deleteTarget = detail.task }) else null)
                }
                items(detail.steps.sortedBy { it.step.ordinal }, key = { it.step.id }) { StepDetails(it) }
            } else if (detailId == null) {
                if (!showHistory) item {
                    OutlinedTextField(
                        value = projectTitle,
                        onValueChange = { projectTitle = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.task_project_optional)) },
                        singleLine = true,
                        enabled = canSubmit,
                    )
                }
                if (!showHistory) item {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Button(onClick = { model.create(chatId, TaskPlan.status, projectTitle) }, enabled = canSubmit,
                            modifier = Modifier.testTag("task_create_status")) { Text("端末の状態を確認") }
                        OutlinedButton(onClick = { model.create(chatId, TaskPlan.demo, projectTitle) }, enabled = canSubmit,
                            modifier = Modifier.testTag("task_create_demo")) { Text("承認デモを作成") }
                        OutlinedButton(onClick = { mcpOpen = true }, modifier = Modifier.testTag("task_open_mcp")) {
                            Text("MCP 接続（試験）")
                        }
                        if (BuildConfig.DEBUG) {
                            OutlinedButton(onClick = { codeModeOpen = true }, enabled = canSubmit,
                                modifier = Modifier.testTag("task_open_code_mode")) { Text("Code Mode（試験）") }
                        }
                    }
                }
                when {
                    tasks == null && !interaction.loadFailed -> item { Text("タスクを読み込み中…") }
                    tasks?.isEmpty() == true -> item {
                        Text(if (showHistory) stringResource(R.string.task_center_history_empty) else "タスクはまだありません。")
                    }
                }
                items(tasks.orEmpty(), key = { it.task.id }) { snapshot ->
                    TaskCard(snapshot, canSubmit, onCommand = { command(snapshot.task, it) },
                        onReview = model::selectApproval, onOpenChat = onOpenChat, onDetails = { detailId = snapshot.task.id })
                }
            } else if (!interaction.loadFailed) {
                item { Text(if (detailState == null) "タスクを読み込み中…" else "タスクが見つかりません。") }
            }
        }
    }

    // All three rows come from one Room snapshot. Losing PENDING closes the dialog even
    // if the receipt has yet to be delivered to this screen.
    val selected = interaction.approvalId
    val reviewingTask = selected?.let { approvalId ->
        detail?.takeIf { it.pendingReview()?.id == approvalId }
            ?: tasks?.firstOrNull { it.pendingReview()?.id == approvalId }
    }
    val approval = reviewingTask?.pendingReview()
    val step = reviewingTask?.currentStep?.step
    if (reviewingTask != null && approval != null && step != null) {
        key(approval.id) {
            TaskApprovalDialog(
                step = step, approval = approval, pending = interaction.pending,
                onDecision = { model.command(reviewingTask.task, it, approval) },
                onRefresh = { model.command(reviewingTask.task, CommandKind.RESUME) },
                onDismiss = { model.selectApproval(null) },
            )
        }
    }

    deleteTarget?.let { target ->
        TaskDeleteDialog(
            task = target,
            onDismiss = { deleteTarget = null },
            onDelete = { deleteChatResult ->
                deleteTarget = null
                model.command(target, CommandKind.DELETE, deleteChatResult = deleteChatResult) {
                    if (detailId == target.id) detailId = null
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TaskCard(
    snapshot: TaskSnapshot,
    enabled: Boolean,
    onCommand: (CommandKind) -> Unit,
    onReview: (String) -> Unit,
    onOpenChat: (Int) -> Unit,
    onDetails: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
) {
    val task = snapshot.task
    val current = snapshot.currentStep?.step
    val finished = snapshot.steps.count { it.step.state == StepState.SUCCEEDED }
    Card(Modifier.fillMaxWidth().testTag("task_card_${task.id}")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(task.title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
            Text(task.statusLabel(), style = MaterialTheme.typography.bodyLarge)
            Text("$finished / ${snapshot.steps.size} 手順完了")
            current?.takeIf { it.state != StepState.CANCELLED }?.let {
                Text("${stepTitle(it)} · ${it.descriptor.destinationLabel}")
            }
            Text("更新 ${formatTime(task.updatedAtEpochMs)}", style = MaterialTheme.typography.bodySmall)
            if (task.blockedReason == TaskBlock.OUTCOME_UNKNOWN) {
                Text("処理が実行された可能性があります。結果の確認が必要です。")
                if (task.control == TaskControl.CANCEL) Text("残りの手順は中止しました。")
            }
            if (task.state == TaskState.CANCELLED && finished > 0) Text("完了済みの手順と結果は詳細で確認できます。")
            if (task.state == TaskState.COMPLETED && task.chatId != null && task.finalMessageId == null) {
                Text("会話への結果保存待ち")
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    task.state == TaskState.WAITING_APPROVAL -> {
                        val approval = snapshot.pendingReview()
                        if (approval != null) {
                            Button(onClick = { onReview(approval.id) }, enabled = enabled) { Text("内容を確認") }
                        } else {
                            Button(onClick = { onCommand(CommandKind.RESUME) }, enabled = enabled) { Text("確認内容を更新") }
                        }
                    }
                    task.canResume() -> Button(onClick = { onCommand(CommandKind.RESUME) }, enabled = enabled) {
                        Text(if (task.blockedReason == TaskBlock.CALENDAR_PERMISSION_REQUIRED) "権限を確認して再開" else "再開")
                    }
                    task.canRetry(current) -> Button(onClick = { onCommand(CommandKind.RETRY) }, enabled = enabled) { Text("再試行") }
                }
                if (task.canPause()) {
                    TextButton(onClick = { onCommand(CommandKind.PAUSE) }, enabled = enabled) { Text("一時停止") }
                }
                if (task.canCancel()) {
                    TextButton(onClick = { onCommand(CommandKind.CANCEL) }, enabled = enabled) {
                        Text(if (task.blockedReason == TaskBlock.OUTCOME_UNKNOWN) "残りの手順を中止" else "中止")
                    }
                }
                onDetails?.let { TextButton(onClick = it) { Text("詳細") } }
                task.chatId?.let { id -> TextButton(onClick = { onOpenChat(id) }) { Text("関連する会話") } }
                onDelete?.let {
                    TextButton(
                        onClick = it,
                        enabled = enabled,
                        modifier = Modifier.testTag("task_delete"),
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) {
                        Text(stringResource(R.string.task_center_delete))
                    }
                }
            }
        }
    }
}

@Composable
private fun TaskDeleteDialog(task: AgentTask, onDismiss: () -> Unit, onDelete: (Boolean) -> Unit) {
    val hasChatResult = task.chatId != null && task.finalMessageId != null
    var deleteChatResult by remember(task.id) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.task_center_delete)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.task_center_delete_body, task.title))
                if (hasChatResult) {
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("task_delete_chat_result")
                            .toggleable(value = deleteChatResult, role = Role.Checkbox, onValueChange = { deleteChatResult = it }),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Checkbox(checked = deleteChatResult, onCheckedChange = null)
                        Text(stringResource(R.string.task_center_delete_chat_result))
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.task_center_delete_dismiss)) } },
        confirmButton = {
            TextButton(onClick = { onDelete(hasChatResult && deleteChatResult) }, modifier = Modifier.testTag("task_delete_confirm")) {
                Text(stringResource(R.string.task_center_delete_confirm), color = MaterialTheme.colorScheme.error)
            }
        },
    )
}

@Composable
private fun StepDetails(snapshot: TaskStepSnapshot) {
    val step = snapshot.step
    val calendarQuery = remember(step.descriptor) {
        if (step.descriptor.capabilityId == TaskCapability.CALENDAR_WEEK.id) calendarTaskQuery(step.descriptor.inputJson)
        else null
    }
    Card(Modifier.fillMaxWidth().testTag("task_step_${step.id}")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("${step.ordinal + 1}. ${stepTitle(step)}", style = MaterialTheme.typography.titleMedium)
            Text(when (step.state) {
                StepState.READY -> "開始待ち"
                StepState.WAITING_APPROVAL -> "承認待ち"
                StepState.RUNNING -> "実行中"
                StepState.SUCCEEDED -> "完了"
                StepState.FAILED -> "失敗"
                StepState.UNKNOWN -> "結果不明"
                StepState.CANCELLED -> "中止"
            })
            Text("実行先 ${step.descriptor.destinationLabel}")
            calendarQuery?.let { Text("${it.start}〜${it.endExclusive.minusDays(1)}（${it.zone.id}）") }
            step.outputText?.let { Text(it) }
        }
    }
}

@Composable
private fun TaskApprovalDialog(
    step: TaskStep,
    approval: TaskApproval,
    pending: Boolean,
    onDecision: (CommandKind) -> Unit,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
) {
    val expired by produceState(approval.isExpired(AndroidTaskClock), approval.id) {
        while (!value) {
            delay(500)
            value = approval.isExpired(AndroidTaskClock)
        }
    }
    AlertDialog(
        modifier = Modifier.testTag("task_approval_dialog"),
        onDismissRequest = { if (!pending) onDismiss() },
        title = { Text("実行内容の確認") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(approval.reviewText)
                Text("実行先 ${step.descriptor.destinationLabel}")
                Text("承認期限 ${formatTime(approval.expiresAtEpochMs)}")
                if (expired && !pending) Text("承認期限が過ぎました。")
            }
        },
        confirmButton = {
            if (expired && !pending) {
                Button(onClick = onRefresh) { Text("確認内容を更新") }
            } else {
                Button(onClick = { onDecision(CommandKind.APPROVE) }, enabled = !pending) { Text("承認して実行") }
            }
        },
        dismissButton = {
            TextButton(
                onClick = { if (expired) onDismiss() else onDecision(CommandKind.REJECT) }, enabled = !pending,
            ) { Text(if (expired && !pending) "閉じる" else "拒否") }
        },
    )
}

private fun TaskSnapshot.pendingReview() = if (task.state == TaskState.WAITING_APPROVAL) {
    currentStep?.approvals?.singleOrNull { it.state == ApprovalState.PENDING }
} else null

internal fun stepTitle(step: TaskStep) = TaskCapability.fromId(step.descriptor.capabilityId)?.title ?: "手順 ${step.ordinal + 1}"

internal fun AgentTask.statusLabel(): String = when (state) {
    TaskState.QUEUED -> "開始待ち"
    TaskState.RUNNING -> when (control) {
        TaskControl.RUN -> "実行中"
        TaskControl.PAUSE -> "一時停止を要求済み"
        TaskControl.CANCEL -> "中止を要求済み"
    }
    TaskState.WAITING_APPROVAL -> "承認待ち"
    TaskState.BLOCKED -> when (blockedReason) {
        TaskBlock.USER_PAUSED -> "一時停止中"
        TaskBlock.FOREGROUND_REQUIRED -> "画面を閉じたため停止中"
        TaskBlock.RECOVERY_REQUIRED -> "中断したタスクを復元済み"
        TaskBlock.POLICY_CHANGED -> "実行条件が変更されました"
        TaskBlock.CALENDAR_PERMISSION_REQUIRED -> "カレンダーの読み取り権限が必要です"
        TaskBlock.OUTCOME_UNKNOWN -> "結果不明"
        null -> "停止中"
    }
    TaskState.FAILED -> "失敗"
    TaskState.COMPLETED -> "完了"
    TaskState.CANCELLED -> "中止"
}

internal fun formatTime(epochMs: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM, Locale.JAPAN).format(Date(epochMs))
