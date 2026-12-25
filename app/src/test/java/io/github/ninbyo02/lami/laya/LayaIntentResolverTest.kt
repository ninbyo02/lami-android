package io.github.ninbyo02.lami.laya

import org.junit.Assert.*
import org.junit.Test

class LayaIntentResolverTest {
    private val light = LayaIntentTarget("light", "書斎照明", "照明", "r1")
    private val tv = LayaIntentTarget("tv", "居間テレビ", "テレビ", "r2")
    private val catalog = listOf(light, tv)

    @Test fun wholeUtteranceRecoveryReturnsEvidenceAndNeverChangesTargetOrDirection() {
        val cases = mapOf(
            "照明を転倒して" to Triple("照明を点灯して", light, LayaIntentRule.LIGHT_ON_HOMOPHONE),
            "ラミィ、書斎照明を点灯させてください。" to Triple("書斎照明を点灯して", light, LayaIntentRule.LIGHT_ON_PARAPHRASE),
            "書斎照明のスイッチを切って" to Triple("書斎照明を消灯して", light, LayaIntentRule.LIGHT_OFF_PARAPHRASE),
            "テレビの電源を入れといて" to Triple("テレビをオンにして", tv, LayaIntentRule.TV_ON_PARAPHRASE),
            "居間テレビのスイッチを切って" to Triple("居間テレビをオフにして", tv, LayaIntentRule.TV_OFF_PARAPHRASE),
        )
        cases.forEach { (raw, value) ->
            val proposal = LayaIntentResolver.appliance(raw, catalog) as LayaApplianceIntent.Proposed
            assertEquals(raw, proposal.original)
            assertEquals(value.first, proposal.canonical)
            assertEquals(value.second, proposal.target)
            assertEquals(value.third, proposal.rule)
            assertNull(LayaIntentResolver.appliance(proposal.canonical, catalog))
        }
    }

    @Test fun neverRecoversNegationQuestionsQuotesCompoundScheduledOrUnscopedCommands() {
        listOf("照明を転倒しないで", "照明を転倒して？", "『照明を転倒して』",
            "照明を転倒して、テレビを消して", "明日照明を転倒して", "照明を転倒してから寝る",
            "照明を転倒してという意味", "照明を転倒して\n", "スマホのライトを転倒して",
            "ライトを転倒して", "玄関をスイッチを切って", "照明を転倒させて",
            "未登録照明を点灯させて", "スイッチを切って", "照明とテレビのスイッチを切って",
        ).forEach { assertNull(it, LayaIntentResolver.appliance(it, catalog)) }
    }

    @Test fun rejectsMissingDuplicateAndCrossCategoryTargets() {
        listOf(emptyList(), listOf(light, light.copy(id = "other", name = "寝室照明")),
            listOf(light, tv.copy(name = "照明")), listOf(light, tv.copy(id = light.id)),
            listOf(light.copy(revision = ""))).forEach {
            assertEquals(LayaApplianceIntent.NeedsTarget, LayaIntentResolver.appliance("照明を転倒して", it))
        }
    }

    @Test fun aRegisteredNameCannotOverrideAGenericCategoryOrResolveAnUnqualifiedLight() {
        assertEquals(LayaApplianceIntent.NeedsTarget,
            LayaIntentResolver.appliance("照明のスイッチを切って", listOf(tv.copy(name = "照明"))))
        assertEquals(LayaApplianceIntent.NeedsTarget,
            LayaIntentResolver.appliance("テレビのスイッチを切って", listOf(light.copy(name = "テレビ"))))
        assertEquals(LayaApplianceIntent.NeedsTarget,
            LayaIntentResolver.appliance("ライトのスイッチを切って", listOf(light.copy(name = "ライト"))))
    }

    @Test fun calendarRecoversOnlyExplicitCurrentWeekRead() {
        listOf("今週の予程を確認して", "今週の予定を各人して", "今週のスケジュールをチェックして")
            .forEach { assertEquals(it, "今週の予定を確認して", LayaIntentResolver.calendarReadText(it)) }
        listOf("来週の予定を各人して", "今週の予定を確認しないで", "今週の予定を削除して",
            "今週の予定を各人して、来週も", "『今週の予定を各人して』", "予定を各人して",
            "今週の予定を各人して？").forEach { assertEquals(it, it, LayaIntentResolver.calendarReadText(it)) }
    }
}
