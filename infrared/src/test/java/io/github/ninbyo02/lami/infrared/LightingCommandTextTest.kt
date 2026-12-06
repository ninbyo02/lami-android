package io.github.ninbyo02.lami.infrared

import org.junit.Assert.assertEquals
import org.junit.Test

class LightingCommandTextTest {
    @Test fun aResolvedLightingOperationCorrectsOnlyOneCompleteFullOnRequest() {
        for (text in listOf("全頭", "全頭にして", "全頭して", "全頭にしておいて", "全頭しておいて", "全頭にしといて", "全頭を押して"))
            assertEquals(text, text.replace("全頭", "全灯"), correctLightingButtonHomophones(text))
        for (text in listOf("全頭にしないで", "全頭にしてもいい？", "全頭にしてから消して", "全頭検査", "「全頭にして」", "2分後に全頭にして"))
            assertEquals(text, text, correctLightingButtonHomophones(text))
    }

    @Test fun onlyTheOperationWordOfACompleteLightingCommandIsCorrected() {
        for (text in listOf("照明を全頭にして", "ラミィ、ライトを全頭にしてください。", "電気を全頭して！")) {
            assertEquals(text, text.replace("全頭", "全灯"), correctLightingCommandHomophones(text))
        }
        val name = "全頭ケア室の照明"
        assertEquals("${name}を全灯にしてください。",
            correctLightingCommandHomophones("${name}を全頭にしてください。", listOf(name)))
        assertEquals("物置ランプを全灯にして", correctLightingCommandHomophones("物置ランプを全頭にして", listOf("物置ランプ")))
        assertEquals("物置ランプを全頭にして", correctLightingCommandHomophones("物置ランプを全頭にして"))
    }

    @Test fun proseQuestionsNegationQuotesTimersAndMultipleOperationsArePreserved() {
        for (text in listOf("馬を全頭検査してください。", "全頭の意味を教えて", "照明を全頭にしないで",
            "照明を全頭にしてもいい？", "「照明を全頭にして」を翻訳して", "もし照明を全頭にしたら",
            "30分後に照明を全頭にして", "照明を全頭にしてから消して", "照明とテレビを全頭にして",
            "照明を全頭にして\n消して", "照明を全頭にして」")) {
            assertEquals(text, text, correctLightingCommandHomophones(text))
        }
        val text = "照明を全灯にして。"
        assertEquals(text, correctLightingCommandHomophones(text))
        assertEquals(text, correctLightingCommandHomophones(correctLightingCommandHomophones("照明を全頭にして。")))
    }
}
