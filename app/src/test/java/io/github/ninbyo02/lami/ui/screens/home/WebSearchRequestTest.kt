package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.skills.web.WebSearchRequest
import io.github.ninbyo02.lami.skills.web.webSearchRequest
import io.github.ninbyo02.lami.skills.web.webSearchQueryProblem

import org.junit.Assert.*
import org.junit.Test

class WebSearchRequestTest {
    @Test fun explicitJapaneseRequestsPreserveTheActualSearchSubject() {
        mapOf(
            "光合成の仕組みをネットで調べて" to "光合成の仕組み",
            "インターネットで足立区の図書館を調べてください。" to "足立区の図書館",
            "Nature Remo 湿度を検索して下さい。" to "Nature Remo 湿度",
            "DuckDuckGoで最新の科学ニュースを検索して" to "最新の科学ニュース",
            "ウェブで調べて、照明の消し方" to "照明の消し方",
            "ネットで調べてください、光合成の仕組み" to "光合成の仕組み",
        ).forEach { (draft, query) -> assertEquals(draft, query, webSearchRequest(draft)?.query) }
    }

    @Test fun selectingSearchModeSendsOnlyTheTypedQueryAndDoesNotInterpretAnApplianceCommand() {
        val text = "30分後に照明を消して"
        assertNull(webSearchRequest(text))
        assertEquals(WebSearchRequest(text), webSearchRequest(text, selected = true))
        assertEquals("照明の操作方法", webSearchRequest("照明の操作方法", selected = true)?.query)
    }

    @Test fun ordinaryConversationAndDeviceRequestsDoNotStartNetworkRequests() {
        listOf("こんにちは", "情報検索とは何ですか", "今の室温は何度", "GPS情報を教えて",
            "9時に照明を全灯にして", "ネット検索できますか", "インターネット検索機能はありますか").forEach {
            assertNull(it, webSearchRequest(it))
        }
    }

    @Test fun emptyAndOversizedQueriesAreStoppedBeforeOpeningAWebView() {
        assertNotNull(webSearchQueryProblem(requireNotNull(webSearchRequest("ネットで検索して"))))
        assertNotNull(webSearchQueryProblem(WebSearchRequest("あ".repeat(241))))
        assertNull(webSearchQueryProblem(WebSearchRequest("あ".repeat(240))))
    }
}
