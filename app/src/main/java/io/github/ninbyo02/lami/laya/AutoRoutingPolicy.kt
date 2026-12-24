package io.github.ninbyo02.lami.laya

import io.github.ninbyo02.lami.ui.components.InferenceTarget
import io.github.ninbyo02.lami.util.validateUrlFormat
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import io.github.ninbyo02.lami.viewmodels.parseConnectionUrl

/** Stored preferences express inclusion only; they never grant credentials or execution authority. */
internal data class AutoRoutingSettings(
    val enabled: Boolean = false,
    val allowedServer: String? = null,
    val includeCodexSubscription: Boolean = false,
    val includeCodexApi: Boolean = false,
)

internal fun routingServerIdentity(provider: RemoteProvider, baseUrl: String): String? {
    if (provider == RemoteProvider.CODEX || !validateUrlFormat(baseUrl).isValid) return null
    val url = parseConnectionUrl(baseUrl) ?: return null
    if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
    return "${provider.storageValue}|${url.toString().trimEnd('/')}"
}

internal fun AutoRoutingSettings.allowsServer(identity: String?, codexActive: Boolean): Boolean =
    enabled && !codexActive && identity != null && allowedServer == identity

internal enum class RoutingPurpose { CHAT, CODE_MODE, DEVELOPMENT }
internal enum class RoutingDestination { LOCAL, SERVER, ASK_USER }
internal enum class DevelopmentProvider { REGISTERED_LOCAL, SUBSCRIPTION, API_KEY }

/** Separate from the classifier: only a permitted, ready backend can be selected. */
internal object AutoRoutingPolicy {
    fun choose(
        purpose: RoutingPurpose,
        decision: LayaDecision?,
        localReady: Boolean,
        serverReady: Boolean,
    ): RoutingDestination {
        if (purpose == RoutingPurpose.DEVELOPMENT) return RoutingDestination.ASK_USER
        if (decision == LayaDecision.ASK_USER) return RoutingDestination.ASK_USER
        if (purpose == RoutingPurpose.CHAT && decision in setOf(LayaDecision.DEVICE_ACTION, LayaDecision.TOOL)) {
            return RoutingDestination.ASK_USER
        }
        if (decision == LayaDecision.SERVER_LLM && serverReady) return RoutingDestination.SERVER
        // No automatic external fallback for LOCAL_LLM, timeout, unavailable classifier or failed local inference.
        return if (localReady) RoutingDestination.LOCAL else RoutingDestination.ASK_USER
    }

    /** Account routes are eligible only after a dedicated worker attests readiness; v1 has no such worker. */
    fun developmentCandidates(
        settings: AutoRoutingSettings,
        registeredLocalReady: Boolean,
        subscriptionVerified: Boolean = false,
        apiVerifiedWithBudget: Boolean = false,
    ): Set<DevelopmentProvider> = buildSet {
        if (!settings.enabled) return@buildSet
        if (registeredLocalReady) add(DevelopmentProvider.REGISTERED_LOCAL)
        if (settings.includeCodexSubscription && subscriptionVerified) add(DevelopmentProvider.SUBSCRIPTION)
        if (settings.includeCodexApi && apiVerifiedWithBudget) add(DevelopmentProvider.API_KEY)
    }
}

internal data class AutoChatRouteInput(
    val chatId: Int,
    val draft: String,
    val settings: AutoRoutingSettings,
    val currentTarget: InferenceTarget,
    val localReady: Boolean,
    val serverIdentity: String?,
    val serverModel: String?,
    val codexActive: Boolean,
) {
    val serverReady: Boolean get() = settings.allowsServer(serverIdentity, codexActive) && !serverModel.isNullOrBlank()
}

/** Transient, exact-draft, one-use selection. No persisted or blanket approvals. */
internal data class AutoChatRouteTicket(val input: AutoChatRouteInput, val target: InferenceTarget) {
    private fun sameRequest(current: AutoChatRouteInput): Boolean =
        input.chatId == current.chatId && input.draft == current.draft && input.settings == current.settings

    fun canConfirmServer(current: AutoChatRouteInput): Boolean =
        target == InferenceTarget.SERVER && sameRequest(current) &&
            (current.currentTarget == input.currentTarget || current.currentTarget == target) &&
            current.serverReady && input.serverIdentity == current.serverIdentity && input.serverModel == current.serverModel

    fun matches(current: AutoChatRouteInput): Boolean =
        sameRequest(current) && target == current.currentTarget &&
            when (target) {
                InferenceTarget.LOCAL -> current.localReady
                InferenceTarget.SERVER -> canConfirmServer(current)
            }
}
