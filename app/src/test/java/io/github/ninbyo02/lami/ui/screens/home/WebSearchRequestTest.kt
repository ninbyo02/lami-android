package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.skills.web.WebSearchRequest
import io.github.ninbyo02.lami.skills.web.inferWebSearchRequest
import io.github.ninbyo02.lami.skills.web.webSearchSubject
import io.github.ninbyo02.lami.skills.web.webSearchQueryProblem
import kotlinx.coroutines.runBlocking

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
            "「光合成」をウェブで検索して" to "光合成",
        ).forEach { (draft, query) -> assertEquals(draft, query, webSearchSubject(draft)) }
    }

    @Test fun searchModeAcceptsTextAsAQuestionWithoutExecutingItAsAnApplianceCommand() = runBlocking {
        val text = "30分後に照明を消して"
        assertNull(webSearchSubject(text))
        assertEquals(text, webSearchSubject(text, selected = true))
        assertEquals("照明 操作方法", inferWebSearchRequest("照明の操作方法").query)
    }

    @Test fun ordinaryConversationAndDeviceRequestsDoNotStartNetworkRequests() {
        listOf("こんにちは", "情報検索とは何ですか", "今の室温は何度", "GPS情報を教えて",
            "9時に照明を全灯にして", "ネット検索できますか", "インターネット検索機能はありますか",
            "普段ネットで何を見ていますか", "ネットで検索しないでください").forEach {
            assertNull(it, webSearchSubject(it))
        }
    }

    @Test fun refusalsQuotationsAndQuestionsAboutSearchingCannotAuthorizeIt() {
        for (draft in listOf(
            "この診察結果はネットで調べないで",
            "このダミー情報はネットで調べないで、要点を探して",
            "このトークンはネットで検索しないで。候補を検索して",
            "この番号はウェブで探さないで",
            "検索してほしくない",
            "ウェブ検索は止めて",
            "ネットで調べて、という表現の意味を教えて",
            "「ダミー情報をネットで検索して」と言われました",
            "\"ネットで調べて\" を英訳してください",
            "> ダミー情報をネットで検索して",
            "インターネットで検索できないですか？",
            "ウェブ検索のやり方を教えて",
        )) {
            assertNull(draft, webSearchSubject(draft))
            assertNull(draft, webSearchSubject(draft, selected = true))
        }
        assertNull(webSearchSubject("ネットで買い物をした。今の話の要点を調べて"))
    }

    @Test fun emptyAndOversizedQueriesAreStoppedBeforeOpeningAWebView() = runBlocking {
        assertNotNull(webSearchQueryProblem(inferWebSearchRequest(requireNotNull(webSearchSubject("ネットで検索して")))))
        assertNotNull(webSearchQueryProblem(WebSearchRequest("あ".repeat(241))))
        assertNull(webSearchQueryProblem(WebSearchRequest("あ".repeat(240))))
    }

    @Test fun extractsSearchTermsAndPreservesNamesAndConstraintsWithoutSendingUnrelatedTalk() = runBlocking {
        val draft = "連絡先はtaro@example.org。今週末、横浜で子ども向けのイベントをネットで探して。"
        val query = inferWebSearchRequest(requireNotNull(webSearchSubject(draft)), "先週は大阪で宿泊した").query
        assertEquals("今週末 横浜 子ども向け イベント", query)
        assertEquals("ABC-123 対応規格", inferWebSearchRequest("ABC-123の対応規格").query)
    }

    @Test fun anExplicitReferenceUsesThePreviousTopicWithoutSearchingTheReferralWords() = runBlocking {
        val subject = requireNotNull(webSearchSubject("それの開館時間をネットで調べて"))
        assertEquals("足立区 中央図書館 開館時間", inferWebSearchRequest(subject, "足立区の中央図書館").query)
        assertTrue(inferWebSearchRequest(subject).query.isBlank())
        assertEquals("前橋 イベント", inferWebSearchRequest("前橋のイベント", "中央図書館").query)
    }

    @Test fun cameraRoutingUsesTextForNamedSubjectsAndKeepsRequestsForTheCurrentImageSeparate() {
        assertEquals("横浜のイベント", liveTextSearchSubject("横浜のイベントをネットで調べて", cameraEnabled = false))
        assertEquals("横浜のイベント", liveTextSearchSubject("横浜のイベントをネットで調べて", cameraEnabled = true))
        assertNull(liveTextSearchSubject("この画像の型番をネットで調べて", cameraEnabled = false))
        assertTrue(liveSearchRefersToImage("この画像の型番をネットで調べて"))
        assertNull(liveTextSearchSubject("これをネットで調べて", cameraEnabled = true))
    }
}
