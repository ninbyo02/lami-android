package io.github.ninbyo02.lami.ui.screens.home

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal data class LocalSendModel(
    val composerPath: String?,
    val selectedPath: String?,
    val npuPath: String?,
    val fallbackPath: String?,
    val backend: PreferredBackendDryRunSetting,
    val npuRoute: NpuStandardRouteMode,
)

internal data class LocalSendDestination(val chatId: Int, val model: LocalSendModel)

internal data class LocalSendRequest(
    val id: Long,
    val destination: LocalSendDestination,
    val draft: String,
    val prompt: String,
    val history: List<LocalConversationTurn>,
    val imageUriStrings: List<String> = emptyList(),
    val audioUri: Uri? = null,
    val audioName: String? = null,
    val video: VideoDraft? = null,
) {
    val chatId: Int get() = destination.chatId
}

/** Main-thread owner of a send from acceptance through cancellation and cleanup. */
internal class LocalSendOwner {
    var request by mutableStateOf<LocalSendRequest?>(null)
        private set
    private var job: Job? = null

    fun reserve(next: LocalSendRequest): Boolean {
        if (request != null) return false
        request = next
        return true
    }

    fun createJob(
        scope: CoroutineScope,
        accepted: LocalSendRequest,
        onFinished: (Job) -> Unit,
        run: suspend CoroutineScope.() -> Unit,
    ): Job {
        check(request === accepted && job == null)
        val generation = scope.launch(start = CoroutineStart.LAZY, block = run)
        job = generation
        generation.invokeOnCompletion {
            scope.launch {
                if (request === accepted) {
                    job = null
                    request = null
                    onFinished(generation)
                }
            }
        }
        return generation
    }

    fun isCurrent(accepted: LocalSendRequest, destination: LocalSendDestination?): Boolean =
        request === accepted && accepted.destination == destination && job?.isActive == true

    fun requireCurrent(accepted: LocalSendRequest, destination: LocalSendDestination?) {
        if (!isCurrent(accepted, destination)) throw CancellationException("Local send lost ownership")
    }

    suspend fun awaitInferenceStart(
        accepted: LocalSendRequest,
        destination: () -> LocalSendDestination?,
        saveUserText: suspend () -> Unit,
    ) {
        requireCurrent(accepted, destination())
        saveUserText()
        // Give the composer and the pending user row a few frames before route setup.
        delay(50)
        requireCurrent(accepted, destination())
    }

    fun cancelUnless(destination: LocalSendDestination?): Job? {
        return job?.takeIf { request?.destination != destination }?.also { it.cancel() }
    }
}
