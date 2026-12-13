package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.infrared.RemoteControlDeviceInfo
import io.github.ninbyo02.lami.infrared.ToshibaAcMode
import org.junit.Assert.*
import org.junit.Test

class LiveConversationCorrectionTest {
    private val ac = RemoteControlDeviceInfo("ac", "寝室エアコン", "エアコン", null, "r1", emptyList(), true)

    @Test fun temperatureCorrectionRetainsTheExplicitTargetAndRequestedMode() {
        val resolved = resolveLiveConversationCorrection("違う、25度にして。", "寝室エアコンを暖房27度にして。", listOf(ac))
        assertEquals("寝室エアコンを暖房、25.0度で運転して", resolved)
        val parsed = parseNaturalAcCommand(resolved.removePrefix("寝室エアコンを"))!!
        assertEquals(ToshibaAcMode.HEAT, parsed.mode)
        assertEquals(25.0, parsed.settings!!.temperatureC!!, 0.0)
    }

    @Test fun aBareCorrectionCanUseOnePreviouslyNamedDeviceButNeverAnAmbiguousCategory() {
        assertEquals("寝室エアコンを25.0度にして",
            resolveLiveConversationCorrection("25度", "エアコンを27度にして", listOf(ac)))
        val second = ac.copy(id = "ac2", name = "居間エアコン")
        assertEquals("25度", resolveLiveConversationCorrection("25度", "エアコンを27度にして", listOf(ac, second)))
    }

    @Test fun aNewExplicitRequestWinsAndRequiresNormalRouting() {
        assertEquals("寝室エアコンをオフにして", resolveLiveConversationCorrection("違う、寝室エアコンをオフにして",
            "寝室エアコンを暖房27度にして", listOf(ac)))
    }

    @Test fun backgroundSuffixesQuotesAndUnrelatedOrMissingContextAreNeverExpanded() {
        for (text in listOf("25度にして今日のニュースです", "『25度にして』", "25度ですか？", "テレビを消して", "25度と26度にして")) {
            assertEquals(text, resolveLiveConversationCorrection(text, "寝室エアコンを27度にして", listOf(ac)))
        }
        assertEquals("25度", resolveLiveConversationCorrection("25度", null, listOf(ac)))
        assertEquals("25度", resolveLiveConversationCorrection("25度", "照明をつけて", listOf(ac)))
        assertEquals("25度", resolveLiveConversationCorrection("25度", "エアコンを消して", listOf(ac)))
    }

    @Test fun ambiguousOrContaminatedAcCorrectionsAskForANamedCompleteRequest() {
        val before = "エアコンを暖房27度にして"
        for (text in listOf("25度にして今日のニュースです", "25度と26度にして", "違う、風を弱くして", "違う、オフにして")) {
            assertTrue(unresolvedLiveAcCorrectionReply(text, before, text, listOf(ac))!!.contains("まだ送信していません"))
        }
        val second = ac.copy(id = "ac2", name = "居間エアコン")
        assertNotNull(unresolvedLiveAcCorrectionReply("25度", before, "25度", listOf(ac, second)))
        assertNull(unresolvedLiveAcCorrectionReply("25度", before, "寝室エアコンを25度にして", listOf(ac)))
        assertNull(unresolvedLiveAcCorrectionReply("25度ですか？", before, "25度ですか？", listOf(ac)))
        assertNull(unresolvedLiveAcCorrectionReply("予算は五千円", before, "予算は五千円", listOf(ac)))
        assertNull(unresolvedLiveAcCorrectionReply("25度", "今日の天気は", "25度", listOf(ac)))
    }
}
