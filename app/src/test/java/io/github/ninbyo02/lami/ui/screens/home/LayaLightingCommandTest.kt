package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.infrared.RemoteControlDeviceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LayaLightingCommandTest {
    @Test fun onRequestsWithOrWithoutAParticleUseThePreferredOnButton() {
        for (text in listOf("照明オンにして。", "照明をオンにして。", "ライトをＯＮにしてください。", "電気onにして", "照明点灯にして")) {
            assertEquals(text, LightingCommand(SparkLightingOperation.PREFERRED_ON, null), lightingCommand(text, emptyList()))
        }
        for (text in listOf("照明オンにしないで", "照明オンにしてもいい？", "「照明オンにして」を翻訳して", "照明オンにしてから消して")) {
            assertNull(text, lightingCommand(text, emptyList()))
        }
    }

    @Test fun zentoHomophoneSelectsFullOnOnlyInAnExplicitLightingCommand() {
        val device = RemoteControlDeviceInfo("light", "書斎ランプ", "照明", null, "rev", emptyList(), false)
        assertEquals(LightingCommand(SparkLightingOperation.FULL_ON, null), lightingCommand("照明を全頭にして。", listOf(device)))
        assertEquals(LightingCommand(SparkLightingOperation.FULL_ON, device.name),
            lightingCommand("書斎ランプを全頭にしてください。", listOf(device)))
        for (text in listOf("馬を全頭検査して", "照明を全頭にしないで", "照明を全頭にしてもいい？",
            "「照明を全頭にして」を翻訳して", "照明を全頭にしてから消して")) {
            assertNull(text, lightingCommand(text, listOf(device)))
        }
    }

    @Test fun registeredLightingButtonsHaveExplicitCommands() {
        val requests = mapOf(
            "照明を全灯にして" to SparkLightingOperation.FULL_ON,
            "照明を点灯にして" to SparkLightingOperation.PREFERRED_ON,
            "照明を消灯にして" to SparkLightingOperation.OFF,
            "照明を常夜灯にして" to SparkLightingOperation.NIGHT_LIGHT,
            "照明の明るさを上げて" to SparkLightingOperation.BRIGHTER,
            "照明の明るさを下げて" to SparkLightingOperation.DIMMER,
            "照明のおやすみ30分ボタンを押して" to SparkLightingOperation.SLEEP_30,
            "照明のチャンネルをCH1に確定して" to SparkLightingOperation.CHANNEL_CONFIRM,
        )
        requests.forEach { (phrase, operation) ->
            val channel = if (operation == SparkLightingOperation.CHANNEL_CONFIRM) 1 else null
            assertEquals(LightingCommand(operation, null, channel), lightingCommand("ラミィ、${phrase}ください。", emptyList()))
        }
    }

    @Test fun exactRegisteredNameAndExplicitChannelArePreserved() {
        val device = RemoteControlDeviceInfo("light", "寝室の照明", "照明", null, "rev", emptyList(), false)
        assertEquals(LightingCommand(SparkLightingOperation.PREFERRED_ON, device.name),
            lightingCommand("寝室の照明を点けて", listOf(device)))
        assertEquals(LightingCommand(SparkLightingOperation.CHANNEL_CONFIRM, device.name, 2),
            lightingCommand("寝室の照明のチャンネルをＣＨ２に確定して", listOf(device)))
        assertEquals(LightingCommand(SparkLightingOperation.CHANNEL_CONFIRM, device.name),
            lightingCommand("寝室の照明のチャンネル確定ボタンを押して", listOf(device)))
        assertNull(lightingCommand("物置の照明を点けて", listOf(device)))
    }

    @Test fun offAliasesChooseOnlyTheOffOperation() {
        for (phrase in listOf("照明を消して。", "照明を消灯にして。", "照明を消灯して", "照明を切って",
            "照明をオフにしてください。", "ライトをOFFにして", "電気をｏｆｆにして")) {
            assertEquals(phrase, LightingCommand(SparkLightingOperation.OFF, null), lightingCommand(phrase, emptyList()))
        }
        for (phrase in listOf("照明をオフにしないで", "照明をオフにしてもいい？", "照明をオフにしてから点灯して")) {
            assertNull(phrase, lightingCommand(phrase, emptyList()))
        }
    }

    @Test fun questionsNegationsAndTimerStateRequestsAreOutsideButtonGrammar() {
        listOf(
            "照明を明るくしないで", "「照明を点灯にして」を翻訳して", "照明を点灯にしてもいい？",
            "照明を明るくしてから消して", "照明を30分後に消して", "照明のおやすみ30分を解除して",
            "照明のチャンネルをCH4に確定して",
        ).forEach { assertNull(it, lightingCommand(it, emptyList())) }
    }
}
