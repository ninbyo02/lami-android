package io.github.ninbyo02.lami.ui.screens.task

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.ninbyo02.lami.task.AgentTask
import io.github.ninbyo02.lami.task.CommandCode
import io.github.ninbyo02.lami.task.CommandKind
import io.github.ninbyo02.lami.task.TaskApproval
import io.github.ninbyo02.lami.task.TaskCommand
import io.github.ninbyo02.lami.task.TaskPlan
import io.github.ninbyo02.lami.task.TaskRuntime
import io.github.ninbyo02.lami.task.TaskSnapshot
import io.github.ninbyo02.lami.task.newTaskId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal class TaskCenterViewModel(private val runtime: TaskRuntime) : ViewModel() {
    data class Detail(val snapshot: TaskSnapshot?)

    data class Interaction(
        val approvalId: String? = null,
        val pending: Boolean = false,
        val notice: String? = null,
        val loadFailed: Boolean = false,
    )

    private val _interaction = MutableStateFlow(Interaction())
    val interaction = _interaction.asStateFlow()
    val tasks = taskList(runtime.tasks)
    val history = taskList(runtime.history)

    private fun taskList(source: Flow<List<TaskSnapshot>>) = source.catch {
        onLoadFailure()
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, replayExpirationMillis = 0), null)

    fun detail(taskId: String) = runtime.observeTask(taskId).map(::Detail).catch {
        onLoadFailure()
        emit(Detail(null))
    }

    private fun onLoadFailure() {
        _interaction.update { it.copy(loadFailed = true, notice = "タスクを読み込めませんでした。") }
    }

    fun selectApproval(approvalId: String?) {
        _interaction.update { if (it.pending) it else it.copy(approvalId = approvalId, notice = null) }
    }

    fun create(chatId: Int?, plan: TaskPlan, projectTitle: String) = submit {
        runtime.submit(newTaskId(), chatId, plan, projectTitle)
        _interaction.update { it.copy(notice = null) }
    }

    fun command(
        task: AgentTask,
        kind: CommandKind,
        approval: TaskApproval? = null,
        deleteChatResult: Boolean = false,
        onAccepted: () -> Unit = {},
    ) = submit {
        val result = runtime.dispatch(TaskCommand(
            newTaskId(), task.id, task.version, kind, approval?.id, approval?.subjectHash, deleteChatResult,
        ))
        val notice = when (result.code) {
            CommandCode.ACCEPTED -> null
            CommandCode.APPROVAL_EXPIRED -> "承認期限が過ぎました。確認内容を更新してください。"
            CommandCode.POLICY_CHANGED -> "実行条件が変わりました。タスクの詳細を確認してください。"
            else -> "タスクの状態が変わりました。最新の表示を確認してください。"
        }
        _interaction.update { it.copy(approvalId = null, notice = notice) }
        if (result.accepted) onAccepted()
    }

    private fun submit(block: suspend () -> Unit) {
        if (_interaction.value.pending || _interaction.value.loadFailed) return
        _interaction.update { it.copy(pending = true, notice = null) }
        viewModelScope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _interaction.update { it.copy(approvalId = null, notice = "操作を保存できませんでした。") }
            } finally {
                _interaction.update { it.copy(pending = false) }
            }
        }
    }
}
