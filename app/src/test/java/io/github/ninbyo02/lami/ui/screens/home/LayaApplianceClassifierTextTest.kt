package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.infrared.RemoteControlDeviceInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class LayaApplianceClassifierTextTest {
    private val devices = listOf(
        RemoteControlDeviceInfo("ac", "寝室エアコン", "エアコン", null, "r1", emptyList(), false),
        RemoteControlDeviceInfo("light", "書斎ランプ", "照明", null, "r2", emptyList(), false),
    )

    @Test fun completeFanAndLightingRequestsUseTheRoutersExistingSpeechCorrection() {
        mapOf(
            "エアコン風量台にして" to "エアコン風量大にして",
            "ラミィ、寝室エアコンの風量を台にしてください。" to "ラミィ、寝室エアコンの風量を大にしてください。",
            "照明を全頭にして" to "照明を全灯にして",
            "書斎ランプを全頭にしてください。" to "書斎ランプを全灯にしてください。",
        ).forEach { (text, expected) ->
            val actual = layaApplianceClassifierText(text, devices)
            assertEquals(text, expected, actual)
            assertEquals(text, actual, layaApplianceClassifierText(actual, devices))
        }
    }

    @Test fun normalizationDoesNotTurnNegationsQuestionsQuotationsOrUnknownTargetsIntoCommands() {
        listOf(
            "エアコン風量台にしないで", "エアコン風量台にしてもいい？",
            "『エアコン風量台にして』を翻訳して", "エアコン風量台にしてから消して",
            "物置エアコンの風量を台にして", "台という文字を説明して",
            "照明を全頭にしないで", "『照明を全頭にして』と言って",
            "エアコンを冷房26度にして、でも設定は変えないで",
        ).forEach { assertEquals(it, it, layaApplianceClassifierText(it, devices)) }
    }
}
