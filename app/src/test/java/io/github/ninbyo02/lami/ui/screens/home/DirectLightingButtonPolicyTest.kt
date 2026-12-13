package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.infrared.*
import org.junit.Assert.*
import org.junit.Test

class DirectLightingButtonPolicyTest {
    private val device = RemoteControlDeviceInfo("living", "リビング照明", "照明", RemoteModel.PANASONIC_HK9488.id,
        "registered-revision", listOf(PanasonicLightingOperation.PREFERRED_ON, PanasonicLightingOperation.FULL_ON,
            PanasonicLightingOperation.OFF, PanasonicLightingOperation.NIGHT_LIGHT).map { operation ->
            RemoteControlActionInfo(operation.name, operation.label, operation.label, "registered-revision", true, null,
                RemoteControlSemantic(RemoteControlSemanticKind.COMMAND, "${operation.label} / CH1"), false,
                IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)
        }, false)

    @Test fun basicLightingCommandsSelectARegisteredIdWithoutAChatModel() {
        val policy = RemoteControlConversationPolicy()
        for ((text, operation) in listOf(
            "照明をオンにして。" to PanasonicLightingOperation.PREFERRED_ON,
            "照明をつけて" to PanasonicLightingOperation.PREFERRED_ON,
            "ラミィ、照明を点灯してください" to PanasonicLightingOperation.PREFERRED_ON,
            "照明をオンにしてくれますか？" to PanasonicLightingOperation.PREFERRED_ON,
            "照明を消灯して" to PanasonicLightingOperation.OFF,
            "ライトをオフにして" to PanasonicLightingOperation.OFF,
            "電気を全灯にして" to PanasonicLightingOperation.FULL_ON,
            "照明を常夜灯にして" to PanasonicLightingOperation.NIGHT_LIGHT,
        )) {
            assertTrue(text, policy.canRouteWithoutChatModel(text, listOf(device)))
            val route = policy.route(text, listOf(device), nowMs = 1_000) as RemoteControlConversationRoute.Operation
            assertEquals(text, DirectLightingButton(device.id, device.revision, operation.name), route.directLightingButton)
        }
    }

    @Test fun aGenericOnRequestFallsBackToFullOnOnlyWhenPreferredOnIsNotRegistered() {
        val fullOnly = device.copy(actions = device.actions.filter { it.id == PanasonicLightingOperation.FULL_ON.name })
        val route = RemoteControlConversationPolicy().route("照明をオンにして", listOf(fullOnly), nowMs = 1_000)
            as RemoteControlConversationRoute.Operation
        assertEquals(PanasonicLightingOperation.FULL_ON.name, route.directLightingButton?.actionId)
    }

    @Test fun multipleLightsRequireAnExplicitRegisteredTarget() {
        val bedroom = device.copy(id = "bedroom", name = "寝室照明")
        val policy = RemoteControlConversationPolicy()
        assertTrue(policy.route("照明をオンにして", listOf(device, bedroom), nowMs = 1_000) is RemoteControlConversationRoute.Reply)
        val route = policy.route("寝室照明をオンにして", listOf(device, bedroom), nowMs = 1_000) as RemoteControlConversationRoute.Operation
        assertEquals("bedroom", route.directLightingButton?.deviceId)
    }

    @Test fun duplicateOperationsAndUnusableSignalsNeverBecomeADirectPress() {
        val on = device.actions.first()
        val policy = RemoteControlConversationPolicy()
        for (actions in listOf(listOf(on, on.copy(id = "duplicate")), listOf(on.copy(canSend = false)),
            listOf(on.copy(deviceRevision = "stale")))) {
            val route = policy.route("照明をオンにして", listOf(device.copy(actions = actions)), nowMs = 1_000)
            assertNull((route as? RemoteControlConversationRoute.Operation)?.directLightingButton)
        }
    }

    @Test fun quotedNegativeCountedAndMultipleInstructionsCannotEnterTheSinglePressPath() {
        val policy = RemoteControlConversationPolicy()
        for (text in listOf("照明をオンにしないで", "「照明をオンにして」を翻訳して", "照明をオンにしてから消灯して",
            "照明を3回オンにして", "照明のメーカーを調べて", "照明はオンですか？", "照明を連続でオンにして")) {
            assertNull(text, (policy.route(text, listOf(device), nowMs = 1_000) as? RemoteControlConversationRoute.Operation)?.directLightingButton)
        }
    }

    @Test fun aSavedNameAloneDoesNotProveAnUnknownSignalsMeaning() {
        val legacy = device.copy(actions = listOf(device.actions.first().copy(
            semantic = RemoteControlSemantic(RemoteControlSemanticKind.UNKNOWN), signalSource = IrSignalSource.LEARNED)))
        val route = RemoteControlConversationPolicy().route("照明をオンにして", listOf(legacy), nowMs = 1_000)
        assertTrue(route is RemoteControlConversationRoute.Operation)
        assertNull((route as RemoteControlConversationRoute.Operation).directLightingButton)
    }
}
