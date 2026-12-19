package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.geniex.GenieXClient
import io.github.ninbyo02.lami.geniex.GenieXRoute
import io.github.ninbyo02.lami.geniex.GenieXTurn
import io.github.ninbyo02.lami.geniex.GENIEX_STRUCTURED_MAX_OUTPUT_TOKENS
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal suspend fun generateRemoteControlGenieXPlan(
    client: GenieXClient,
    route: GenieXRoute,
    prompt: String,
    maxOutputTokens: Int = GENIEX_STRUCTURED_MAX_OUTPUT_TOKENS,
): String {
    val backend = "GENIEX_${route.compute.name}"
    return try {
        client.generateOnSelectedCompute(route, listOf(GenieXTurn(role = "user", text = prompt)), maxOutputTokens)
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        if (error.cause is TimeoutCancellationException) {
            throw RemoteControlPlannerException(
                RemoteControlPlannerFailureCategory.TIMEOUT, backend, "geniex_timeout", error,
            )
        }
        throw remoteControlPlannerBackendFailure(backend, error)
    }
}
