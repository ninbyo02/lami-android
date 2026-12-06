package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.infrared.*
import org.junit.Assert.*
import org.junit.Test

class LightingPercentTest {
    @Test fun minimumBrightnessMeansFivePercentWithoutTurningTheLightOff() {
        val light = percentLight()
        val policy = RemoteControlConversationPolicy()
        for (text in listOf("照明の明るさを最小にして", "照明を最小にして", "ライトを最低の明るさにして",
            "照明の明るさを最低にしてください。", "照明を一番暗くして", "照明をいちばん暗くして",
            "照明を１番暗くして", "照明の明るさを最も暗くして", "照明をもっとも暗くして")) {
            assertTrue(text, policy.canRouteWithoutChatModel(text, listOf(light)))
            val route = policy.route(text, listOf(light), nowMs = 1_000) as RemoteControlConversationRoute.Operation
            assertEquals(DirectLightingPercent(light.id, light.revision, 1, LightingPercentRequest(5)), route.directLightingPercent)
            assertEquals(text, route.originalCommand)
        }
        for (text in listOf("照明の明るさを最小にしないで", "照明を一番暗くしないで",
            "『照明の明るさを最小にして』を翻訳して", "照明は最小にできますか？",
            "照明を最小にしてから消して", "照明とテレビを最小にして", "照明の常夜灯の明るさを最小にして"))
            assertFalse(text, policy.route(text, listOf(light), nowMs = 1_000) is RemoteControlConversationRoute.Operation)
    }

    @Test fun percentagesRouteWithoutInferenceAndRejectAmbiguousOrUnsupportedSignals() {
        val light = percentLight()
        val policy = RemoteControlConversationPolicy()
        for ((text, value) in listOf("照明の明るさを70%にして" to 70, "ラミィ、照明を７０％にしてください。" to 70,
            "ライトを35パーセントにして" to 35, "照明を0%にして" to 0, "照明を100%にして" to 100)) {
            assertTrue(text, policy.canRouteWithoutChatModel(text, listOf(light)))
            val route = policy.route(text, listOf(light), nowMs = 1_000) as RemoteControlConversationRoute.Operation
            assertEquals(DirectLightingPercent(light.id, light.revision, 1, LightingPercentRequest(value)), route.directLightingPercent)
            assertEquals(text, route.originalCommand)
        }
        for (text in listOf("照明を101%にして", "照明を-1%にして")) {
            assertTrue(text, (policy.route(text, listOf(light), nowMs = 1_000) as RemoteControlConversationRoute.Reply).message.contains("0〜100％"))
        }
        for (text in listOf("照明を70%にしないで", "『照明を70%にして』を翻訳して", "照明は70%にできますか？",
            "照明を70%にしてから消して", "照明を70.5%にして", "照明を10%明るくして")) {
            val route = policy.route(text, listOf(light), nowMs = 1_000)
            assertFalse(text, route is RemoteControlConversationRoute.Operation)
        }
        for (devices in listOf(listOf(light, light.copy(id = "second", name = "寝室照明")),
            listOf(light.copy(actions = light.actions.map { it.copy(signalSource = IrSignalSource.LEARNED) })),
            listOf(light.copy(actions = light.actions + light.actions.first().copy(id = "duplicate"))),
            listOf(light.copy(actions = light.actions.map { if (it.name == PanasonicLightingOperation.DIMMER.label)
                it.copy(semantic = RemoteControlSemantic(RemoteControlSemanticKind.COMMAND, "暗い / CH2")) else it })))) {
            assertTrue(policy.route("照明を70%にして", devices, nowMs = 1_000) is RemoteControlConversationRoute.Reply)
        }
    }

    @Test fun setupCommandsAreExactAndUseTheSameVerifiedChannel() {
        val policy = RemoteControlConversationPolicy()
        for ((word, setup) in listOf("始めて" to LightingPercentSetup.START, "完了して" to LightingPercentSetup.FINISH, "中止して" to LightingPercentSetup.CANCEL)) {
            val route = policy.route("照明の％設定を$word", listOf(percentLight()), nowMs = 1_000) as RemoteControlConversationRoute.Operation
            assertEquals(setup, route.directLightingPercent!!.request.setup)
        }
        assertNull(parseLightingPercentBody("%設定を始めないで"))
        val light = percentLight().let { device -> device.copy(actions = device.actions + device.actions.first().copy(id = "bright",
            name = "明るい", semantic = RemoteControlSemantic(RemoteControlSemanticKind.COMMAND, "明るい / CH1"))) }
        for (text in listOf("照明の％設定を自動で始めて", "照明の明るさを自動登録してください。")) {
            val route = policy.route(text, listOf(light), nowMs = 1_000) as RemoteControlConversationRoute.Operation
            assertEquals(LightingPercentSetup.AUTO_START, route.directLightingPercent!!.request.setup)
        }
        assertTrue(policy.route("照明の％設定を自動で始めて", listOf(percentLight()), nowMs = 1_000) is RemoteControlConversationRoute.Reply)
        for (text in listOf("照明の％設定を自動で始めないで", "『照明の％設定を自動で始めて』を翻訳して"))
            assertEquals(RemoteControlConversationRoute.Chat, policy.route(text, listOf(light), nowMs = 1_000))
    }

    @Test fun mappingRequiresCalibrationAndClampsOnlyToTheLightsKnownMinimum() {
        // 19 is a fixture's measured step count, never a hardware default.
        assertEquals(6, lightingPercentDimCount(70, 19))
        assertEquals(0, lightingPercentDimCount(100, 19))
        assertEquals(19, lightingPercentDimCount(5, 19))
        assertEquals(19, lightingPercentDimCount(1, 19))
        for (steps in 1..MAX_LIGHTING_CALIBRATION_STEPS) {
            var last = steps
            for (percent in 1..100) {
                val count = lightingPercentDimCount(percent, steps)
                assertTrue(count in 0..last)
                last = count
            }
        }
        for ((percent, steps) in listOf(0 to 19, 70 to 0, 70 to MAX_LIGHTING_CALIBRATION_STEPS + 1, 101 to 19)) {
            assertThrows(IllegalArgumentException::class.java) { lightingPercentDimCount(percent, steps) }
        }
    }

    @Test fun unfinishedStepsCannotBeFinalizedOrCountedTwiceAndOtherCommandsInvalidateCalibration() {
        val device = percentLight()
        val store = MemoryLightingPercentStore()
        val profile = LightingPercentProfile(device.revision, 1, calibrationPresses = 0)
        assertTrue(store.compareAndSet(device.id, null, profile))
        val calibration = LightingPercentCalibration(store)
        val dimmer = checkNotNull(lightingPercentAction(device, PanasonicLightingOperation.DIMMER, 1))
        val step = checkNotNull(calibration.beforeDimming(device, dimmer))
        assertTrue(checkNotNull(store.read(device.id)).pending)
        assertThrows(IllegalStateException::class.java) { calibration.beforeDimming(device, dimmer) }
        assertEquals(1, calibration.completed(step))
        assertThrows(IllegalStateException::class.java) { calibration.completed(step) }
        calibration.beforeDimming(device, checkNotNull(lightingPercentAction(device, PanasonicLightingOperation.FULL_ON, 1)))
        assertNull(checkNotNull(store.read(device.id)).calibrationPresses)
    }

    private fun percentLight(): RemoteControlDeviceInfo {
        val operations = listOf(PanasonicLightingOperation.FULL_ON, PanasonicLightingOperation.DIMMER, PanasonicLightingOperation.OFF)
        return RemoteControlDeviceInfo("percent-light", "照明", "照明", RemoteModel.PANASONIC_HK9488.id, "revision", operations.map { operation ->
            RemoteControlActionInfo(operation.name, operation.label, operation.label, "revision", true, null,
                RemoteControlSemantic(RemoteControlSemanticKind.COMMAND, "${operation.label} / CH1"), false, IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)
        }, supportsAcState = false)
    }
}

internal class MemoryLightingPercentStore : LightingPercentStore {
    private val profiles = mutableMapOf<String, LightingPercentProfile>()
    @Synchronized override fun read(deviceId: String) = profiles[deviceId]
    @Synchronized override fun compareAndSet(deviceId: String, expected: LightingPercentProfile?, next: LightingPercentProfile?): Boolean {
        if (profiles[deviceId] != expected) return false
        if (next == null) profiles.remove(deviceId) else profiles[deviceId] = next
        return true
    }
}
