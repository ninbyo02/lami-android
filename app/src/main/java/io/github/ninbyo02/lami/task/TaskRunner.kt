package io.github.ninbyo02.lami.task

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class TaskForeground {
    private val visibleOwners = mutableSetOf<Any>()
    private var generation = 0L

    @Synchronized fun started(owner: Any) {
        visibleOwners += owner
    }

    @Synchronized fun stopped(owner: Any) {
        if (visibleOwners.remove(owner) && visibleOwners.isEmpty()) generation++
    }

    @Synchronized fun ticket(): Long? = generation.takeIf { visibleOwners.isNotEmpty() }

    @Synchronized fun allows(ticket: Long?) = ticket == generation && visibleOwners.isNotEmpty()
}

internal class TaskRunner(
    private val repository: TaskRepository,
    private val foreground: TaskForeground,
    private val providerDispatcher: CoroutineDispatcher,
    private val execute: suspend (TaskStep) -> StepOutcome,
    private val providerLock: Mutex = Mutex(),
) {
    suspend fun run(taskId: String, runVersion: Long, foregroundTicket: Long?) {
        fun visible() = foreground.allows(foregroundTicket)
        while (true) {
            currentCoroutineContext().ensureActive()
            var ownedClaim: Claim? = null
            try {
                // Room can commit before a suspended caller receives the result. Capture ownership
                // inside this short non-cancellable section so interruption can settle the attempt.
                withContext(NonCancellable) { ownedClaim = repository.claimNext(taskId, runVersion, ::visible) }
                val claim = ownedClaim ?: return
                currentCoroutineContext().ensureActive()
                val finished = providerLock.withLock {
                    val permit = repository.markDispatched(claim, ::visible) ?: return@withLock false
                    // Production runs provider entry on Main, where the last visibility check is
                    // ordered with Activity.onStop. An entered provider may finish after onStop.
                    withContext(providerDispatcher) {
                        val call = invokeProvider(permit, ::visible)
                        withContext(NonCancellable) {
                            when (call) {
                                is ProviderCall.NotEntered -> {
                                    repository.declineBeforeProvider(claim, call.reason)
                                    false
                                }
                                is ProviderCall.Entered -> repository.finish(claim, call.outcome)
                            }
                        }
                    }
                }
                if (!finished) return
            } catch (failure: Exception) {
                ownedClaim?.let { claim ->
                    withContext(NonCancellable) {
                        try {
                            repository.interrupt(claim)
                        } catch (cleanupFailure: Exception) {
                            failure.addSuppressed(cleanupFailure)
                        }
                    }
                }
                throw failure
            }
        }
    }

    private sealed interface ProviderCall {
        data class NotEntered(val reason: EntryBlock) : ProviderCall
        data class Entered(val outcome: StepOutcome) : ProviderCall
    }

    private suspend fun invokeProvider(permit: DispatchPermit, visible: () -> Boolean): ProviderCall = try {
        withTimeoutOrNull(permit.step.descriptor.timeoutMs) {
            currentCoroutineContext().ensureActive()
            val block = if (!visible()) EntryBlock.FOREGROUND_LOST else repository.entryBlock(permit)
            if (block != null) ProviderCall.NotEntered(block) else ProviderCall.Entered(execute(permit.step))
        } ?: ProviderCall.Entered(StepOutcome.Uncertain(StepError.TIMEOUT))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        ProviderCall.Entered(StepOutcome.Uncertain(StepError.PROVIDER_ERROR))
    }
}
