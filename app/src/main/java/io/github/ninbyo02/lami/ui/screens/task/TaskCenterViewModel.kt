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
import io.github.ninbyo02.lami.task.newTaskId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal class TaskCenterViewModel(private val runtime: TaskRuntime) : ViewModel() {
    data class Interaction(
        val approvalId: String? = null,
        val pending: Boolean = false,
        val notice: String? = null,
        val loadFailed: Boolean = false,
    )

    private val _interaction = MutableStateFlow(Interaction())
    val interaction = _interaction.asStateFlow()
    val tasks = runtime.tasks.catch {
        _interaction.update { it.copy(loadFailed = true, notice = "タスクを読み込めませんでした。") }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun selectApproval(approvalId: String?) {
        _interaction.update { if (it.pending) it else it.copy(approvalId = approvalId, notice = null) }
    }

    fun create(chatId: Int?, plan: TaskPlan) = submit {
        runtime.submit(newTaskId(), chatId, plan)
        _interaction.update { it.copy(notice = null) }
    }

    fun command(task: AgentTask, kind: CommandKind, approval: TaskApproval? = null) = submit {
        val result = runtime.dispatch(TaskCommand(newTaskId(), task.id, task.version, kind, approval?.id, approval?.subjectHash))
        val notice = when (result.code) {
            CommandCode.ACCEPTED -> null
            CommandCode.APPROVAL_EXPIRED -> "承認期限が過ぎました。確認内容を更新してください。"
            CommandCode.POLICY_CHANGED -> "実行条件が変わりました。タスクの詳細を確認してください。"
            else -> "タスクの状態が変わりました。最新の表示を確認してください。"
        }
        _interaction.update { it.copy(approvalId = null, notice = notice) }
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
