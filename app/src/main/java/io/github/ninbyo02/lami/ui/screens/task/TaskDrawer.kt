package io.github.ninbyo02.lami.ui.screens.task

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemGestures
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Card
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.ninbyo02.lami.BuildConfig
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.task.TaskProject
import io.github.ninbyo02.lami.task.TaskRuntime
import io.github.ninbyo02.lami.task.TaskSnapshot
import io.github.ninbyo02.lami.task.TaskState
import io.github.ninbyo02.lami.task.canResume
import io.github.ninbyo02.lami.task.canRetry
import kotlinx.coroutines.launch
import kotlin.math.abs

internal val DrawerState.isTaskDrawerVisible: Boolean
    get() = isOpen || targetValue == DrawerValue.Open

@Composable
internal fun TaskDrawerHost(
    state: DrawerState,
    available: Boolean,
    swipeEnabled: Boolean,
    onOpen: () -> Unit,
    drawerContent: @Composable () -> Unit,
    content: @Composable BoxScope.() -> Unit,
) {
    if (!available) {
        Box(Modifier.fillMaxSize(), content = content)
        return
    }
    val scope = rememberCoroutineScope()
    val visible = state.isTaskDrawerVisible
    val onOpenDrawer by rememberUpdatedState(onOpen)
    val contentDirection = LocalLayoutDirection.current
    val backGestureInset = WindowInsets.systemGestures.getRight(LocalDensity.current, LayoutDirection.Ltr)
    BackHandler(enabled = visible) { scope.launch { state.close() } }

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        ModalNavigationDrawer(
            drawerState = state,
            gesturesEnabled = visible,
            drawerContent = {
                CompositionLocalProvider(LocalLayoutDirection provides contentDirection) {
                    ModalDrawerSheet(Modifier.widthIn(max = 360.dp).fillMaxWidth(0.9f)) {
                        if (visible) drawerContent()
                    }
                }
            },
        ) {
            CompositionLocalProvider(LocalLayoutDirection provides contentDirection) {
                val swipe = if (swipeEnabled && !visible) {
                    Modifier.taskDrawerSwipe(backGestureInset) { onOpenDrawer() }
                } else {
                    Modifier
                }
                Box(Modifier.fillMaxSize().then(swipe), content = content)
            }
        }
    }
}

private fun Modifier.taskDrawerSwipe(backGestureInset: Int, open: () -> Unit): Modifier = pointerInput(backGestureInset) {
    val openDistance = 40.dp.toPx()
    val rightEdgeInset = maxOf(24.dp.toPx(), backGestureInset.toFloat())
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val width = size.width.toFloat()
        val fromChat = down.position.x in (width * 0.20f)..(width - rightEdgeInset)
        val fromRight = down.position.x in (width * 0.65f)..(width - backGestureInset)
        if (!fromChat && !fromRight) return@awaitEachGesture
        var direction = 0f
        while (true) {
            // The Main pass lets message controls handle gestures before the surrounding drawers.
            val event = awaitPointerEvent()
            val pointer = event.changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
            if (pointer.isConsumed || event.changes.count { it.pressed } > 1) return@awaitEachGesture
            val delta = pointer.position - down.position
            if (!pointer.pressed) {
                if (direction != 0f) {
                    pointer.consume()
                    if (delta.x * direction >= openDistance) open()
                }
                return@awaitEachGesture
            }
            if (direction == 0f) {
                val slop = viewConfiguration.touchSlop
                val horizontal = abs(delta.x)
                val vertical = abs(delta.y)
                if (horizontal <= slop && vertical <= slop) continue
                if (horizontal <= slop || horizontal <= vertical) return@awaitEachGesture
                direction = when {
                    delta.x > 0 && fromChat -> 1f
                    delta.x < 0 && fromRight -> -1f
                    else -> return@awaitEachGesture
                }
            }
            pointer.consume()
        }
    }
}

@Composable
internal fun TaskDrawerRoute(
    runtime: TaskRuntime,
    onClose: () -> Unit,
    onManage: () -> Unit,
    onOpenTask: (String) -> Unit,
) {
    val model: TaskCenterViewModel = viewModel { TaskCenterViewModel(runtime) }
    val tasks by model.tasks.collectAsStateWithLifecycle()
    val interaction by model.interaction.collectAsStateWithLifecycle()
    val context = LocalContext.current.applicationContext
    val previewPreferences = remember(context) {
        if (BuildConfig.DEBUG) context.getSharedPreferences("task_drawer_preview", Context.MODE_PRIVATE) else null
    }
    var previewVisible by remember(previewPreferences) {
        mutableStateOf(previewPreferences?.getBoolean(PREVIEW_VISIBLE_KEY, false) == true)
    }
    TaskDrawerPanel(
        tasks = tasks,
        loadFailed = interaction.loadFailed,
        onClose = onClose,
        onManage = onManage,
        onOpenTask = onOpenTask,
        previewVisible = previewVisible,
        onPreviewVisibilityChange = previewPreferences?.let { preferences ->
            { visible ->
                previewVisible = visible
                preferences.edit().putBoolean(PREVIEW_VISIBLE_KEY, visible).apply()
            }
        },
    )
}

@Composable
internal fun TaskDrawerPanel(
    tasks: List<TaskSnapshot>?,
    loadFailed: Boolean,
    onClose: () -> Unit,
    onManage: () -> Unit,
    onOpenTask: (String) -> Unit,
    previewVisible: Boolean = false,
    onPreviewVisibilityChange: ((Boolean) -> Unit)? = null,
) {
    val groups = remember(tasks) { groupDrawerTasks(tasks.orEmpty(), System.currentTimeMillis()) }
    Column(Modifier.fillMaxSize().testTag("task_drawer")) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.task_center_title),
                modifier = Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
            )
            TextButton(onClick = onManage) { Text(stringResource(R.string.task_drawer_manage)) }
            IconButton(onClick = onClose) {
                Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.task_drawer_close))
            }
        }
        onPreviewVisibilityChange?.let { changeVisibility ->
            TextButton(
                onClick = { changeVisibility(!previewVisible) },
                modifier = Modifier.padding(horizontal = 4.dp).testTag("task_drawer_preview_toggle"),
            ) {
                val label = if (previewVisible) R.string.task_drawer_preview_hide else R.string.task_drawer_preview_show
                Text(stringResource(label))
            }
        }
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f).testTag("task_drawer_list"),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (previewVisible) {
                item(key = "preview-heading") {
                    Text(
                        stringResource(R.string.task_drawer_preview_title),
                        modifier = Modifier.padding(top = 4.dp).semantics { heading() },
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
                items(count = PREVIEW_RUNNING_COUNT + PREVIEW_QUEUED_COUNT, key = { "preview:$it" }) { index ->
                    val number = index + 1
                    val running = index < PREVIEW_RUNNING_COUNT
                    val status = if (running) R.string.task_drawer_preview_running else R.string.task_drawer_preview_queued
                    val colors = MaterialTheme.colorScheme
                    Card(Modifier.fillMaxWidth().testTag("task_drawer_preview_$number")) {
                        TaskSummaryContent(
                            title = stringResource(R.string.task_drawer_preview_card, number),
                            status = stringResource(status),
                            statusColor = if (running) colors.primary else colors.onSurfaceVariant,
                        )
                    }
                }
            }
            val message = when {
                loadFailed -> R.string.task_drawer_load_failed
                tasks == null -> R.string.task_drawer_loading
                groups.isEmpty() && !previewVisible -> R.string.task_drawer_empty
                else -> null
            }
            message?.let { item { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium) } }
            groups.forEach { (project, snapshots) ->
                item(key = "project:${project?.id.orEmpty()}") {
                    Text(
                        project?.title ?: stringResource(R.string.task_drawer_inbox),
                        modifier = Modifier.padding(top = 4.dp).semantics { heading() },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
                items(snapshots, key = { "summary:${it.task.id}" }) { snapshot ->
                    TaskSummaryCard(snapshot) { onOpenTask(snapshot.task.id) }
                }
            }
        }
    }
}

@Composable
private fun TaskSummaryCard(snapshot: TaskSnapshot, onClick: () -> Unit) {
    val task = snapshot.task
    val currentStep = snapshot.currentStep?.step
    val statusColor = when (task.state) {
        TaskState.WAITING_APPROVAL -> MaterialTheme.colorScheme.primary
        TaskState.FAILED -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val nextAction = when {
        task.state == TaskState.WAITING_APPROVAL -> R.string.task_drawer_review
        task.canResume() -> R.string.task_drawer_resume
        task.canRetry(currentStep) -> R.string.task_drawer_retry
        task.state == TaskState.FAILED || task.state == TaskState.BLOCKED -> R.string.task_drawer_check_details
        else -> null
    }
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth().testTag("task_summary_${task.id}")) {
        TaskSummaryContent(task.title, task.statusLabel(), statusColor) {
            val phase = currentStep?.let(::stepTitle)
            val worker = stringResource(R.string.task_drawer_local_worker)
            Text(
                phase?.let { stringResource(R.string.task_drawer_phase_worker, it, worker) } ?: worker,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                stringResource(R.string.task_drawer_updated, formatTime(task.updatedAtEpochMs)),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
            nextAction?.let {
                Text(stringResource(it), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun TaskSummaryContent(
    title: String,
    status: String,
    statusColor: Color,
    details: @Composable ColumnScope.() -> Unit = {},
) {
    Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(status, color = statusColor, style = MaterialTheme.typography.labelMedium)
        details()
    }
}

private const val PREVIEW_VISIBLE_KEY = "visible"
private const val PREVIEW_RUNNING_COUNT = 2
private const val PREVIEW_QUEUED_COUNT = 12
private const val RECENT_TASK_AGE_MS = 24 * 60 * 60 * 1000L
private const val RECENT_TASK_LIMIT = 3

internal fun groupDrawerTasks(tasks: List<TaskSnapshot>, now: Long): Map<TaskProject?, List<TaskSnapshot>> {
    val ordered = tasks.sortedWith(
        compareBy<TaskSnapshot> { it.task.state.drawerOrder }.thenByDescending { it.task.updatedAtEpochMs }.thenBy { it.task.id },
    )
    val active = ordered.filter { it.task.state != TaskState.COMPLETED && it.task.state != TaskState.CANCELLED }
    val recent = ordered.filter {
        it.task.state == TaskState.COMPLETED && it.task.updatedAtEpochMs >= now - RECENT_TASK_AGE_MS
    }.take(RECENT_TASK_LIMIT)
    return (active + recent).groupBy { it.project }
}

private val TaskState.drawerOrder: Int
    get() = when (this) {
        TaskState.WAITING_APPROVAL -> 0
        TaskState.FAILED -> 1
        TaskState.RUNNING -> 2
        TaskState.BLOCKED -> 3
        TaskState.QUEUED -> 4
        TaskState.COMPLETED -> 5
        TaskState.CANCELLED -> 6
    }
