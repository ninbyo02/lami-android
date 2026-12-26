package io.github.ninbyo02.lami.laya

import io.github.ninbyo02.lami.task.CodeModeRoutedSource
import io.github.ninbyo02.lami.ui.components.InferenceTarget
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import org.junit.Assert.*
import org.junit.Test

class AutoRoutingPolicyTest {
    @Test fun localFirstAndNoExternalFallbackOnUncertainty() {
        for (decision in listOf(LayaDecision.LOCAL_LLM, null)) {
            assertEquals(RoutingDestination.LOCAL, AutoRoutingPolicy.choose(RoutingPurpose.CHAT, decision, true, true))
            assertEquals(RoutingDestination.ASK_USER, AutoRoutingPolicy.choose(RoutingPurpose.CHAT, decision, false, true))
        }
        assertEquals(RoutingDestination.SERVER, AutoRoutingPolicy.choose(RoutingPurpose.CHAT, LayaDecision.SERVER_LLM, true, true))
        assertEquals(RoutingDestination.LOCAL, AutoRoutingPolicy.choose(RoutingPurpose.CHAT, LayaDecision.SERVER_LLM, true, false))
        assertEquals(RoutingDestination.ASK_USER, AutoRoutingPolicy.choose(RoutingPurpose.CHAT, LayaDecision.SERVER_LLM, false, false))
    }

    @Test fun nonChatIntentsDoNotFallThroughToServerOrDevelopment() {
        for (decision in listOf(LayaDecision.DEVICE_ACTION, LayaDecision.TOOL, LayaDecision.ASK_USER)) {
            assertEquals(RoutingDestination.ASK_USER, AutoRoutingPolicy.choose(RoutingPurpose.CHAT, decision, true, true))
        }
        for (decision in LayaDecision.entries) {
            assertEquals(RoutingDestination.ASK_USER, AutoRoutingPolicy.choose(RoutingPurpose.DEVELOPMENT, decision, true, true))
        }
    }

    @Test fun endpointPermissionIsExactAndCannotEnableCodex() {
        val identity = routingServerIdentity(RemoteProvider.OLLAMA, "http://192.168.1.10:11434")!!
        val settings = AutoRoutingSettings(enabled = true, allowedServer = identity)
        assertTrue(settings.allowsServer(identity, false))
        assertFalse(settings.copy(enabled = false).allowsServer(identity, false))
        assertFalse(settings.allowsServer(identity, true))
        assertFalse(settings.allowsServer(null, false))
        assertFalse(settings.allowsServer(routingServerIdentity(RemoteProvider.OLLAMA, "http://192.168.1.11:11434"), false))
        assertFalse(settings.allowsServer(routingServerIdentity(RemoteProvider.OPENAI_COMPATIBLE, "http://192.168.1.10:11434"), false))
        assertNull(routingServerIdentity(RemoteProvider.CODEX, "http://192.168.1.10:18081"))
    }

    @Test fun exactDraftTicketCannotBeReusedAcrossChatModelOrPolicy() {
        val identity = routingServerIdentity(RemoteProvider.OLLAMA, "http://192.168.1.10:11434")!!
        val settings = AutoRoutingSettings(true, identity)
        val input = AutoChatRouteInput(1, "質問", settings, InferenceTarget.LOCAL, true, identity, "model-a", false)
        val ticket = AutoChatRouteTicket(input, InferenceTarget.SERVER)
        val installed = input.copy(currentTarget = InferenceTarget.SERVER)
        assertFalse(ticket.matches(input))
        assertTrue(ticket.canConfirmServer(input))
        assertFalse(ticket.canConfirmServer(input.copy(serverModel = "model-b")))
        assertTrue(ticket.matches(installed))
        assertFalse(ticket.matches(installed.copy(draft = "別の質問")))
        assertFalse(ticket.matches(installed.copy(chatId = 2)))
        assertFalse(ticket.matches(installed.copy(serverModel = "model-b")))
        assertFalse(ticket.matches(installed.copy(serverIdentity = "new endpoint")))
        assertFalse(ticket.matches(installed.copy(settings = settings.copy(allowedServer = null))))
        assertFalse(ticket.matches(installed.copy(codexActive = true)))
    }

    @Test fun codexPreferenceAndEligibilityAreIndependent() {
        val defaults = AutoRoutingSettings(enabled = true)
        assertEquals(emptySet<DevelopmentProvider>(), AutoRoutingPolicy.developmentCandidates(defaults, false))
        val both = defaults.copy(includeCodexSubscription = true, includeCodexApi = true)
        assertEquals(setOf(DevelopmentProvider.REGISTERED_LOCAL), AutoRoutingPolicy.developmentCandidates(both, true))
        assertEquals(setOf(DevelopmentProvider.SUBSCRIPTION), AutoRoutingPolicy.developmentCandidates(
            both.copy(includeCodexApi = false), false, true, true,
        ))
        assertEquals(setOf(DevelopmentProvider.API_KEY), AutoRoutingPolicy.developmentCandidates(
            both.copy(includeCodexSubscription = false), false, true, true,
        ))
        assertTrue(AutoRoutingPolicy.developmentCandidates(both.copy(enabled = false), true, true, true).isEmpty())
    }

    @Test fun codeModeOnlyChoosesSourceInferenceNotDevelopment() {
        assertEquals(RoutingDestination.LOCAL, AutoRoutingPolicy.choose(RoutingPurpose.CODE_MODE, LayaDecision.TOOL, true, true))
        assertEquals(RoutingDestination.SERVER, AutoRoutingPolicy.choose(RoutingPurpose.CODE_MODE, LayaDecision.SERVER_LLM, true, true))
        assertEquals(RoutingDestination.ASK_USER, AutoRoutingPolicy.choose(RoutingPurpose.CODE_MODE, LayaDecision.LOCAL_LLM, false, true))
        val prompt = CodeModeRoutedSource.generationPrompt("端末診断")
        assertTrue(prompt.contains("lami.runtimeStatus()"))
        assertTrue(prompt.contains("lami.confirmedNoop()"))
        assertTrue(prompt.contains("No imports"))
        assertTrue(prompt.contains("端末診断"))
    }
}
