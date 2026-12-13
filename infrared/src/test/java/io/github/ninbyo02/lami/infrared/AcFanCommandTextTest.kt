package io.github.ninbyo02.lami.infrared

import org.junit.Assert.assertEquals
import org.junit.Test

class AcFanCommandTextTest {
    @Test fun correctsOnlyTheObservedLargeFanHomophoneInCompleteRequests() {
        for (text in listOf("エアコン風量台にして。", "エアコンの風量を台にしてください。",
            "ラミィ、エアコンの風を台に設定して！", "エアコン 風量 台にして", "エアコンのファンを台にしておいて")) {
            assertEquals(text, text.replace("台", "大"), correctAcFanCommandHomophones(text))
        }
        assertEquals("風量を大にして", correctAcFanClauseHomophones("風量を台にして"))
        assertEquals("台にして", correctAcFanClauseHomophones("台にして"))
    }

    @Test fun preservesTheRegisteredNameEvenWhenItContainsTheSameCharacter() {
        val text = "台所エアコンの風量を台にして。"
        assertEquals("台所エアコンの風量を大にして。", correctAcFanCommandHomophones(text, listOf("台所エアコン")))
        assertEquals(text, correctAcFanCommandHomophones(text))
        assertEquals("台所エアコンをオンにして", correctAcFanCommandHomophones("台所エアコンをオンにして", listOf("台所エアコン")))
    }

    @Test fun neverRepairsQuotesNegationsQuestionsSchedulesOrOtherAppliancesIntoCommands() {
        for (text in listOf("「エアコン風量台にして」を翻訳して", "エアコン風量台にしないで",
            "エアコン風量台にしてもいい？", "エアコンの台を大きくして", "扇風機風量台にして",
            "10分後にエアコン風量台にして", "エアコン風量台にしてから消して", "エアコン\n風量台にして",
            "エアコン風量台にしてと頼まれた", "エアコン風量台にして、テレビを消して")) {
            assertEquals(text, text, correctAcFanCommandHomophones(text))
        }
    }
}
