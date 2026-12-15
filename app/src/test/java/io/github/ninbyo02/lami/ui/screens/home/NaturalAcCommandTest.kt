package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.infrared.NatureCloudAcFixedButton
import io.github.ninbyo02.lami.infrared.ToshibaAcFan
import io.github.ninbyo02.lami.infrared.ToshibaAcMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class NaturalAcCommandTest {
    @Test fun distinguishesHalfDegreesFromWholeDegreesAndRemoteSteps() {
        val cases = mapOf("温度を0.5度上げて" to 1, "半度だけ下げて" to -1,
            "温度を1℃上げて" to 2, "温度を2度下げて" to -4,
            "温度を1段下げて" to -1, "温度を2段階上げて" to 2,
            "温度をもう少し上げて" to 1)
        for ((text, expected) in cases)
            assertEquals(text, expected, parseNaturalAcCommand(text)?.settings?.temperatureStepHalfDegrees)
        assertEquals(2, parseNaturalAcCommand("温度を上げて", defaultTemperatureStepHalfDegrees = 2)?.settings?.temperatureStepHalfDegrees)
        assertEquals(17.0, parseNaturalAcCommand("温度を最低にして", minimumTemperatureC = 17.0)?.settings?.temperatureC)
        for (text in listOf("温度を0.1度上げて", "温度を0.5段下げて", "温度を15度上げて"))
            assertNotNull(text, parseNaturalAcCommand(text)?.reply)
    }

    @Test fun aModeBeforeARelativeTemperatureQualifiesTheChangeWithoutStartingTheAc() {
        val cases = mapOf(
            "暖房1度上げて" to DirectRemoteAcSettings(temperatureStepHalfDegrees = 2, expectedMode = ToshibaAcMode.HEAT),
            "暖房の温度を半度下げて" to DirectRemoteAcSettings(temperatureStepHalfDegrees = -1, expectedMode = ToshibaAcMode.HEAT),
            "冷房を一度上げて" to DirectRemoteAcSettings(temperatureStepHalfDegrees = 2, expectedMode = ToshibaAcMode.COOL),
        )
        for ((text, settings) in cases) assertEquals(text, NaturalAcCommand(settings = settings), parseNaturalAcCommand(text))
        assertNull(parseNaturalAcCommand("暖房1度上げて、切って"))
    }

    @Test fun parsesPowerAndExplicitModes() {
        for (command in listOf("電源off", "運転を終了して", "止めてね", "オフでお願いします", "停止ボタンを押して")) {
            assertEquals(command, NaturalAcCommand(), parseNaturalAcCommand(command))
        }
        for (command in listOf("電源を入れて", "動かして", "稼働を再開してください")) {
            assertEquals(command, DirectRemoteAcSettings(start = true), parseNaturalAcCommand(command)?.settings)
        }
        assertEquals(ToshibaAcMode.COOL, parseNaturalAcCommand("冷房つけて")?.mode)
        assertEquals(ToshibaAcMode.HEAT, parseNaturalAcCommand("暖房をかけて")?.mode)
        assertEquals(NaturalAcCommand(mode = ToshibaAcMode.HEAT), parseNaturalAcCommand("暖房をオンにして"))
        assertEquals(NaturalAcCommand(mode = ToshibaAcMode.COOL), parseNaturalAcCommand("冷房onに設定して"))
        assertEquals(ToshibaAcMode.AUTO, parseNaturalAcCommand("自動で")?.mode)
        assertEquals(ToshibaAcMode.AUTO, parseNaturalAcCommand("オートで運転お願いします")?.mode)
        assertEquals(ToshibaAcMode.HEAT, parseNaturalAcCommand("暖房ボタンを押して")?.mode)
        assertEquals(ToshibaAcMode.DRY, parseNaturalAcCommand("ドライ運転に切り替えて")?.mode)
        assertEquals(ToshibaAcMode.FAN, parseNaturalAcCommand("運転モードを送風にして")?.mode)
    }

    @Test fun parsesFanExtremesStagesAndChanges() {
        val cases = mapOf("風量を最強にして" to ToshibaAcFan.POWERFUL,
            "風は全開で" to ToshibaAcFan.POWERFUL, "今すぐ風量をマックスにしといて" to ToshibaAcFan.POWERFUL,
            "風量maxで" to ToshibaAcFan.POWERFUL, "風量を最低にして" to ToshibaAcFan.QUIET,
            "微風でお願い" to ToshibaAcFan.LOW, "風量は三段階目で" to ToshibaAcFan.MEDIUM,
            "風の強さを4に変更して" to ToshibaAcFan.HIGH, "風をオートに切り替えて" to ToshibaAcFan.AUTO)
        for ((command, fan) in cases) {
            assertEquals(command, DirectRemoteAcSettings(fan = fan), parseNaturalAcCommand(command)?.settings)
        }
        assertEquals(-2, parseNaturalAcCommand("風を二段弱くして")?.settings?.fanStep)
        assertEquals(1, parseNaturalAcCommand("もっと風量を強めて")?.settings?.fanStep)
        assertNotNull(parseNaturalAcCommand("風量を5段階上げて")?.reply)
        assertNotNull(parseNaturalAcCommand("風量を6にして")?.reply)
    }

    @Test fun parsesLargeMediumSmallAndTheReportedAsrHomophoneAsExplicitFanSettings() {
        val cases = mapOf("風量大にして" to ToshibaAcFan.HIGH, "風量を台にして" to ToshibaAcFan.HIGH,
            "風量を小にして" to ToshibaAcFan.LOW, "風量を中にして" to ToshibaAcFan.MEDIUM)
        for ((text, fan) in cases) assertEquals(text, DirectRemoteAcSettings(fan = fan), parseNaturalAcCommand(text)?.settings)
        assertEquals(1, parseNaturalAcCommand("風量を大きくして")?.settings?.fanStep)
        assertEquals(-1, parseNaturalAcCommand("風量を小さくして")?.settings?.fanStep)
        for (text in listOf("台にして", "風量を台にしないで", "風量台にしてもいい？", "「風量台にして」を翻訳して"))
            assertNull(text, parseNaturalAcCommand(text))
    }

    @Test fun asksForTheFanSettingRatherThanGuessingForAnUnspecifiedAdjustment() {
        for (text in listOf("風量を調整して", "風量を変えて", "風量を切り替えて")) {
            val request = parseNaturalAcCommand(text)
            assertNotNull(text, request?.reply)
            assertNull(text, request?.settings)
            assertNull(text, request?.mode)
        }
    }

    @Test fun parsesTemperatureAndCombinesSettingsInOneRequest() {
        val both = NaturalAcCommand(ToshibaAcMode.HEAT,
            DirectRemoteAcSettings(temperatureC = 27.0, fan = ToshibaAcFan.QUIET, start = true))
        assertEquals(both, parseNaturalAcCommand("暖房二十七度、風量は最弱でお願いします"))
        assertEquals(both, parseNaturalAcCommand("暖房27℃・風量1で運転お願いします"))
        assertEquals(both, parseNaturalAcCommand("風量最弱、温度を27に設定して、暖房にして"))
        assertEquals(both, parseNaturalAcCommand("暖房にして温度を27度にして、それから風量を最弱にして"))
        assertEquals(both, parseNaturalAcCommand("暖房で、27度に、風量は最弱でお願い"))
        assertEquals(both, parseNaturalAcCommand("つけて、暖房にして。温度は27度、風量は最弱にして"))
        assertEquals(DirectRemoteAcSettings(temperatureC = 27.0, fan = ToshibaAcFan.QUIET, start = true),
            parseNaturalAcCommand("電源を入れて、27度、風量は最弱にして")?.settings)
        assertEquals(16.0, parseNaturalAcCommand("温度を最低にして")?.settings?.temperatureC)
        assertEquals(30.0, parseNaturalAcCommand("設定温度を上限で")?.settings?.temperatureC)
        assertEquals(26.5, parseNaturalAcCommand("二十六度半にして")?.settings?.temperatureC)
        assertEquals(-4, parseNaturalAcCommand("温度を2度だけ下げて")?.settings?.temperatureStepHalfDegrees)
        assertEquals(1, parseNaturalAcCommand("温度をもう少し上げて")?.settings?.temperatureStepHalfDegrees)
        assertEquals(-1, parseNaturalAcCommand("温度を0.5度下げて")?.settings?.temperatureStepHalfDegrees)
    }

    @Test fun distinguishesTogglesFromUnresolvedCommandsAndRejectsTrailingActions() {
        assertEquals(NatureCloudAcFixedButton.SWING, parseNaturalAcCommand("スイングを切り替えて")?.fixedButton)
        assertEquals(NatureCloudAcFixedButton.TILT, parseNaturalAcCommand("風向きを一段動かして")?.fixedButton)
        assertNotNull(parseNaturalAcCommand("スイングを止めて")?.reply)
        assertNotNull(parseNaturalAcCommand("風向きを上にして")?.reply)
        assertNotNull(parseNaturalAcCommand("弱めて")?.reply)
        assertNotNull(parseNaturalAcCommand("冷房、暖房にして")?.reply)
        assertNotNull(parseNaturalAcCommand("風量5、風量3で")?.reply)
        for (command in listOf("風量を最強にしないで", "風量は最強", "温度は27度", "最強を二回押して", "最強にして、切って",
            "暖房にしてから消して", "つけて、暖房にして、それから止めて", "風量を2回変えて")) {
            assertNull(command, parseNaturalAcCommand(command))
        }
    }
}
