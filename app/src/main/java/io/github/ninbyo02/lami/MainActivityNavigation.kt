package io.github.ninbyo02.lami

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.lifecycle.Lifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import io.github.ninbyo02.lami.assistant.IntegratedAssistantRequest
import io.github.ninbyo02.lami.assistant.IntegratedAssistantRequests
import io.github.ninbyo02.lami.navigation.Routes
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** Owns navigation requests for one Activity, including those received before NavHost exists. */
internal class MainActivityNavigation(
    initialRoutePending: Boolean,
    launcherChatPending: Boolean = false,
) {
    var initialRoutePending = initialRoutePending
        private set
    private val launcherRequestId = MutableStateFlow(if (launcherChatPending) 1L else 0L)
    private var handledLauncherRequestId = 0L
    private var settledAssistantRequestId = 0L
    val launcherChatPending: Boolean get() = launcherRequestId.value != handledLauncherRequestId

    fun requestLauncherChat() {
        launcherRequestId.value++
    }

    suspend fun collectRequests(navController: NavController, loadLastRoute: suspend () -> String?) {
        // Crossfade may still be installing the graph after the splash finishes.
        navController.currentBackStackEntryFlow.first()
        combine(
            launcherRequestId,
            IntegratedAssistantRequests.state.map { it.latestId }.distinctUntilChanged(),
        ) { _, _ -> Unit }.collectLatest {
            val canRestore = initialRoutePending && !launcherChatPending &&
                !IntegratedAssistantRequests.state.value.isBusy
            val restoredRoute = if (canRestore) {
                resolveStartRoute(loadLastRoute(), startupRoutes)
            } else Routes.CHAT_ROOT

            // Loading preferences can suspend. Recheck both request sources before navigating.
            val assistant = IntegratedAssistantRequests.state.value
            val pendingAssistant = assistant.pending
            val launcherId = launcherRequestId.value
            val launcherPending = launcherId != handledLauncherRequestId

            // Explicit requests consume the one-time restoration, and assistant capture
            // consumes competing launcher requests so neither can replay after it finishes.
            initialRoutePending = false
            handledLauncherRequestId = launcherId
            when {
                pendingAssistant != null && pendingAssistant.id != settledAssistantRequestId -> {
                    navController.deliverAssistantRequest(pendingAssistant)
                    settledAssistantRequestId = pendingAssistant.id
                }
                assistant.isBusy -> Unit
                launcherPending -> navController.returnToChat()
                restoredRoute != Routes.CHAT_ROOT -> navController.navigate(restoredRoute) {
                    launchSingleTop = true
                    popUpTo(Routes.CHAT_ROOT) { inclusive = false }
                }
                else -> Unit
            }
        }
    }
}

private val startupRoutes = setOf(Routes.HOME, Routes.CHAT_ROOT)
private val chatDestinationRoutes = setOf(Routes.HOME, Routes.CHAT_ROOT, Routes.CHAT_WITH_ID_ROUTE)

private fun NavController.returnToChat() {
    // A chat below Settings already owns the conversation and draft.
    while (currentDestination?.route !in chatDestinationRoutes) {
        if (!popBackStack()) {
            navigate(Routes.CHAT_ROOT) { launchSingleTop = true }
            return
        }
    }
}

private suspend fun NavController.deliverAssistantRequest(request: IntegratedAssistantRequest) {
    returnToChat()
    val destination = currentBackStackEntry
    if (destination == null) {
        IntegratedAssistantRequests.cancelIfInFlight(request.id)
        return
    }
    val settled = combine(destination.lifecycle.currentStateFlow, currentBackStackEntryFlow) { state, top ->
        when {
            top.id != destination.id || state == Lifecycle.State.DESTROYED -> false
            state == Lifecycle.State.RESUMED -> true
            else -> null
        }
    }.first { it != null }
    if (settled == true) IntegratedAssistantRequests.markDestinationReady(request.id, destination.id)
    else IntegratedAssistantRequests.cancelIfInFlight(request.id)
}

internal fun AnimatedContentTransitionScope<NavBackStackEntry>.isChatSwitch(): Boolean =
    initialState.destination.route in chatDestinationRoutes &&
        targetState.destination.route in chatDestinationRoutes

internal fun resolveStartRoute(
    restored: String?,
    allowed: Set<String>,
): String {
    if (restored == null) return Routes.CHAT_ROOT
    val chatId = restored.takeIf { it.startsWith("${Routes.CHAT}/") }
        ?.removePrefix("${Routes.CHAT}/")?.toIntOrNull()?.takeIf { it > 0 }
    val isChat = restored == Routes.HOME || restored == Routes.CHAT_ROOT || chatId != null
    return if (isChat && (restored in allowed || chatId != null)) restored else Routes.CHAT_ROOT
}
