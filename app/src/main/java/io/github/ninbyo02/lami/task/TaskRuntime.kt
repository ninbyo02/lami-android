package io.github.ninbyo02.lami.task

import android.app.Application
import android.content.Context
import android.os.SystemClock
import android.util.Log
import io.github.ninbyo02.lami.db.ChatDatabase
import io.github.ninbyo02.lami.skills.calendar.AndroidGoogleCalendarStore
import io.github.ninbyo02.lami.skills.calendar.hasCalendarReadPermission
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch

internal object AndroidTaskClock : TaskClock {
    override fun epochMs() = System.currentTimeMillis()
    override fun elapsedMs() = SystemClock.elapsedRealtime()
}

internal data class TaskRuntimeStatus(
    val appVersion: String,
    val target: String,
    val preferredBackend: String,
    val localEngine: String,
    val hasLocalModelSelection: Boolean,
) {
    fun asText() = "LAMI $appVersion\n推論先：$target\n優先バックエンド：$preferredBackend\n" +
        "ローカルエンジン：$localEngine\nローカルモデル設定：${if (hasLocalModelSelection) "あり" else "なし"}"
}

internal class TaskRuntime(
    private val repository: TaskRepository,
    private val runner: TaskRunner,
    private val foreground: TaskForeground,
    private val scope: CoroutineScope,
) {
    private val recovery = scope.async { repository.recoverPreviousProcess() }

    init {
        scope.launch {
            reportFailure("Task recovery or projection lookup failed") {
                recovery.await()
                for (id in repository.unpublishedTaskIds()) publish(id)
            }
        }
    }

    val tasks = observeTasks(inHistory = false)
    val history = observeTasks(inHistory = true)

    private fun observeTasks(inHistory: Boolean) = flow {
        recovery.await()
        emitAll(repository.observe(inHistory))
    }

    fun observeTask(taskId: String) = flow {
        recovery.await()
        emitAll(repository.observeTask(taskId))
    }

    fun onVisible(owner: Any) = foreground.started(owner)
    fun onHidden(owner: Any) = foreground.stopped(owner)

    suspend fun submit(originKey: String, chatId: Int?, plan: TaskPlan, projectTitle: String? = null): String {
        currentCoroutineContext().ensureActive()
        val ticket = foreground.ticket()
        // Awaiting is optional for the caller. The commit and scheduling belong to app scope.
        return scope.async {
            recovery.await()
            val creation = repository.create(originKey, chatId, plan, projectTitle)
            if (creation.created) kick(creation.taskId, runVersion = 1, ticket = ticket)
            creation.taskId
        }.await()
    }

    suspend fun dispatch(command: TaskCommand): CommandResult {
        currentCoroutineContext().ensureActive()
        val ticket = foreground.ticket()
        return scope.async {
            recovery.await()
            val receipt = repository.command(command)
            if (receipt.shouldRun) kick(command.taskId, receipt.result.version, ticket)
            receipt.result
        }.await()
    }

    private fun kick(id: String, runVersion: Long, ticket: Long?) {
        scope.launch {
            reportFailure("Task execution could not settle") { runner.run(id, runVersion, ticket) }
            publish(id)
        }
    }

    private suspend fun publish(id: String) = reportFailure("Task chat projection pending") { repository.publishFinal(id) }

    private suspend fun reportFailure(message: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w("LamiTask", "$message (${failure.javaClass.simpleName})")
        }
    }

    companion object {
        private var instance: TaskRuntime? = null

        @Synchronized
        fun get(context: Context, database: ChatDatabase, readStatus: suspend () -> TaskRuntimeStatus): TaskRuntime {
            val app = context.applicationContext
            check(Application.getProcessName() == app.packageName) { "Task runtime requires the default app process" }
            instance?.let { return it }
            val foreground = TaskForeground()
            val repo = TaskRepository(database, AndroidTaskClock, newTaskId())
            val calendar = CalendarReadTask(AndroidGoogleCalendarStore(app)) { hasCalendarReadPermission(app) }
            val runner = TaskRunner(repo, foreground, Dispatchers.Main.immediate, execute = { executeLocal(it, readStatus, calendar) })
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            return TaskRuntime(repo, runner, foreground, scope).also { instance = it }
        }

        // The only production executor is private and reached after the runner's dispatch commit.
        private suspend fun executeLocal(
            step: TaskStep,
            readStatus: suspend () -> TaskRuntimeStatus,
            calendar: CalendarReadTask,
        ): StepOutcome =
            when (TaskCapability.fromId(step.descriptor.capabilityId)) {
                TaskCapability.RUNTIME_STATUS -> StepOutcome.Success(readStatus().asText())
                TaskCapability.CONFIRMED_NOOP -> StepOutcome.Success("承認付きの模擬操作が完了しました。", step.operationKey)
                TaskCapability.CALENDAR_WEEK -> calendar.execute(step)
                null -> StepOutcome.NotApplied(StepError.POLICY_CHANGED, retryable = false)
            }
    }
}
