package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.laya.LayaDecision
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DeviceFlashlightTest {
    @Test fun explicitDeviceCommandsHaveTypedArguments() {
        listOf("スマホのライトをつけて", "ラミィ、端末のLEDライトを点灯してください。",
            "スマートフォンのフラッシュライトをオンにして", "懐中電灯をつけて", "turn on my phone's flashlight")
            .forEach { assertEquals(it, true, deviceFlashlightCommand(it)?.enabled) }
        listOf("スマホのライトを消して", "スマホ本体のLEDライトを消灯して下さい", "懐中電灯をオフにして",
            "please switch off the torch")
            .forEach { assertEquals(it, false, deviceFlashlightCommand(it)?.enabled) }
    }

    @Test fun ambiguousOrNonCommandsDoNotReachLayaOrHardware() {
        listOf("照明をつけて", "ライトを消して", "部屋のライトをつけて", "スマホのライトをつけないで",
            "スマホのライトをつけて？", "スマホのライトをつける方法を教えて",
            "「スマホのライトをつけて」", "スマホのライトをつけて、テレビを消して", "スマホのライトをつけてから消して",
            "don't turn on flashlight", "what is a flashlight?")
            .forEach { assertNull(it, deviceFlashlightCommand(it)) }
    }

    @Test fun onlyLayaDeviceActionReachesHardware() = runBlocking {
        val command = checkNotNull(deviceFlashlightCommand("スマホのライトをつけて"))
        val executed = mutableListOf<Boolean>()
        for (decision in LayaDecision.entries + listOf(null)) {
            val reply = runDeviceFlashlight(command, { input ->
                assertEquals("スマホのライトをつけて", input)
                decision
            }, { true }) { enabled -> executed += enabled; "OK" }
            assertNotNull(reply)
        }
        assertEquals(listOf(true), executed)
        assertEquals("OK", runDeviceFlashlight(
            checkNotNull(deviceFlashlightCommand("スマホのライトを消して")), { LayaDecision.DEVICE_ACTION }, { true },
        ) { enabled -> executed += enabled; "OK" })
        assertEquals(listOf(true, false), executed)
    }

    @Test fun failureAndStaleOwnerNeverExecute() = runBlocking {
        val command = checkNotNull(deviceFlashlightCommand("スマホのライトをつけて"))
        var current = true
        var executed = false
        val setLight: (Boolean) -> String = { executed = true; "OK" }
        assertNotNull(runDeviceFlashlight(command, { error("NPU failure") }, { current }, setLight))
        assertNull(runDeviceFlashlight(command, { current = false; LayaDecision.DEVICE_ACTION }, { current }, setLight))
        assertNull(runDeviceFlashlight(command, { error("must not classify") }, { current }, setLight))
        assertFalse(executed)
    }
}
