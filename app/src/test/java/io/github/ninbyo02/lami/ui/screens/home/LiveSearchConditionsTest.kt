package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.*
import org.junit.Test

class LiveSearchConditionsTest {
    @Test fun aTextSearchKeepsAnExplicitOriginInItsReplaceableConditions() {
        val (subject, conditions) = initialLiveTextSearchSubject("日本製の空気清浄機")
        assertFalse(subject.contains("日本製"))
        assertEquals(listOf(LiveSearchCondition(LiveSearchConditionKind.ORIGIN, "日本製")), conditions)
        assertTrue(initialLiveTextSearchSubject("日本製でない空気清浄機").second.isEmpty())
    }

    @Test fun naturalPriceAndOriginFiltersKeepOnlyTheLatestValueOfEachKind() {
        val initial = liveSearchConditionUpdates("予算は1万円まで、日本製を優先")!!
        assertEquals(listOf("1万円以下", "日本製"), initial.map { it.text })
        val revised = mergeLiveSearchConditions(initial, liveSearchConditionUpdates("いや、予算は２万円にして")!!)
        assertEquals(listOf("2万円以下", "日本製"), revised.map { it.text })
        assertEquals("10000円以下", liveSearchConditionUpdates("予算は10,000円までで")!!.single().text)
        assertEquals("五千円以下", liveSearchConditionUpdates("うん、予算は五千円で探して")!!.single().text)
        assertEquals("1.5万円程度", liveSearchConditionUpdates("予算は1.5万円くらい")!!.single().text)
        assertEquals("2万円以下", liveSearchConditionUpdates("予算は1万円、予算は2万円")!!.single().text)
    }

    @Test fun brandColorSizeFeatureAndOrderUseSeparateConditions() {
        val filters = liveSearchConditionUpdates("メーカーはパナソニックでお願い、白いものがいい、小型、静音を優先、安い順")!!
        assertEquals(listOf("パナソニック", "白", "小型", "静音", "価格の安い順"), filters.map { it.text })
        assertEquals("国産", liveSearchConditionUpdates("国産を優先して下さい")!!.single().text)
        assertEquals("調光対応", liveSearchConditionUpdates("追加で、調光対応のものを優先")!!.single().text)
    }

    @Test fun conditionsCanBeRemovedWithoutReintroducingEarlierValues() {
        val initial = liveSearchConditionUpdates("予算は1万円、日本製を優先、メーカーはパナソニック")!!
        val revised = mergeLiveSearchConditions(initial, liveSearchConditionUpdates("予算は指定しない、国産にはこだわらない")!!)
        assertEquals(listOf("パナソニック"), revised.map { it.text })
        assertTrue(mergeLiveSearchConditions(revised, liveSearchConditionUpdates("メーカーは指定しない")!!).isEmpty())
    }

    @Test fun otherRequestsQuestionsAndMixedInstructionsAreNeverSwallowedAsFilters() {
        for (text in listOf("エアコンを25度にして", "照明を消して", "今日の天気を教えて", "日本製ですか", "予算はいくら？",
            "予算は1万円、エアコンをオンにして", "日本製を優先、今日のニュースです", "検索をやめて", "これを購入して",
            "メーカーはどこ", "予算は1万円\n設定を変更して", "条件はhttps://example.org", "「日本製」って何？", "予算は" + "9".repeat(150) + "円")) {
            assertNull(text, liveSearchConditionUpdates(text))
        }
    }

    @Test fun initialRequestSeedsExplicitFiltersAndAvoidsExcludedOrigins() {
        val filters = initialLiveSearchConditions("予算1万円以下で、この写真に似た日本製のものを探して")
        assertEquals(listOf("1万円以下", "日本製"), filters.map { it.text })
        assertEquals(listOf("中国製"), initialLiveSearchConditions("日本製ではなく中国製の候補を探して").map { it.text })
        assertTrue(initialLiveSearchConditions("国産にはこだわらないので似た物を探して").isEmpty())
    }
}
