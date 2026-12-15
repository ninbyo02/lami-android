package io.github.ninbyo02.lami.task

import android.content.Context
import androidx.room.Room
import io.github.ninbyo02.lami.db.ChatDatabase
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.robolectric.RuntimeEnvironment

abstract class TaskRoomFixture {
    protected lateinit var context: Context
    internal val clock = MutableTaskClock()
    private val opened = mutableListOf<ChatDatabase>()
    private val filenames = mutableSetOf<String>()

    @Before fun taskSetUp() {
        context = RuntimeEnvironment.getApplication()
    }

    @After fun taskTearDown() {
        opened.forEach { it.close() }
        filenames.forEach { context.deleteDatabase(it) }
    }

    internal fun openDatabase(filename: String? = null): ChatDatabase {
        val builder = if (filename == null) Room.inMemoryDatabaseBuilder(context, ChatDatabase::class.java) else {
            filenames += filename
            Room.databaseBuilder(context, ChatDatabase::class.java, filename)
        }
        return builder.allowMainThreadQueries().build().also { opened += it }
    }

    internal fun closeDatabase(database: ChatDatabase) {
        database.close()
        opened.remove(database)
    }

    internal fun tasks(database: ChatDatabase = openDatabase(), session: String = "session-a") = Tasks(database, clock, session)
}

internal class MutableTaskClock : TaskClock {
    @Volatile var wall = 1_800_000_000_000L
    @Volatile var elapsed = 100_000L
    val onNextEpochRead = AtomicReference<(() -> Unit)?>(null)

    override fun epochMs(): Long {
        onNextEpochRead.getAndSet(null)?.invoke()
        return wall
    }

    override fun elapsedMs() = elapsed
}

internal class Tasks(val database: ChatDatabase, clock: TaskClock, session: String) {
    val dao = database.taskDao()
    @Volatile var rules = TaskPolicy()
    val repository = TaskRepository(database, clock, session) { rules }

    suspend fun create(plan: TaskPlan = TaskPlan.status, chatId: Int? = null, origin: String = newTaskId()): String =
        repository.create(origin, chatId, plan).taskId

    suspend fun task(id: String) = requireNotNull(dao.task(id))
    suspend fun steps(id: String) = dao.steps(id)
    suspend fun claim(id: String): Claim? = repository.claimNext(id, task(id).runVersion) { true }
    suspend fun dispatch(claim: Claim) = repository.markDispatched(claim) { true }

    suspend fun completeOne(id: String, output: String): Claim {
        val claim = requireNotNull(claim(id))
        requireNotNull(dispatch(claim))
        assertTrue(repository.finish(claim, StepOutcome.Success(output)))
        return claim
    }

    suspend fun requestApproval(id: String): TaskApproval {
        assertNull(claim(id))
        val step = steps(id).first { it.state == StepState.WAITING_APPROVAL }
        return requireNotNull(dao.openApproval(step.id))
    }

    suspend fun command(id: String, kind: CommandKind, approval: TaskApproval? = null): TaskCommand =
        TaskCommand(newTaskId(), id, task(id).version, kind, approval?.id, approval?.subjectHash)

    suspend fun send(id: String, kind: CommandKind, approval: TaskApproval? = null): CommandResult =
        repository.command(command(id, kind, approval)).result

    suspend fun awaitSnapshot(id: String, predicate: (TaskSnapshot) -> Boolean): TaskSnapshot = withTimeout(15_000) {
        repository.observe().first { list -> list.any { it.task.id == id && predicate(it) } }.single { it.task.id == id }
    }
}

internal val writeOnly = TaskPlan("模擬操作", listOf(TaskCapability.CONFIRMED_NOOP))

internal fun ChatDatabase.readCount(sql: String, vararg args: String): Int =
    openHelper.readableDatabase.query(sql, args).use {
        check(it.moveToFirst())
        it.getInt(0)
    }
