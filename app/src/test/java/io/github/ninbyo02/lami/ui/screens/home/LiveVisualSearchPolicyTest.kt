package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveVisualSearchPolicyTest {
    @Test fun onlyStandaloneProgressQuestionsCanBeConsumedByAnActiveSearch() {
        for (text in listOf("いま何を調べてる？", "今、何を探していますか。", "今何検索してるの？",
            "検索はまだですか？", "いまどこまで進んだ？", "検索の進捗を教えてください。", "検索状況は？")) {
            assertTrue(text, isLiveSearchProgressQuestion(text))
        }
        for (text in listOf("検索をやめて", "予算は1万円まで", "進捗をまとめてメールして", "昨日何を調べていたの？",
            "検索状況を教えて、照明もつけて", "『いま何を調べてる？』", "いま何を調べてるって聞かれた")) {
            assertFalse(text, isLiveSearchProgressQuestion(text))
        }
    }

    @Test fun naturalProductQuestionsCanOfferAVisualLookup() {
        for (text in listOf("この照明のメーカーを教えて", "この製品の型番はわかる？",
            "同じものを探して", "似た商品の候補を出してください", "これ、どこで買えますか", "これはいくらですか", "これをネットで調べて",
            "これを調べて", "これを検索して", "これを探してください。", "検索してくれませんか？")) {
            assertTrue(text, liveVisualSearchRequested(text))
        }
    }

    @Test fun ordinaryVisionQuestionsApplianceCommandsAndSearchOptOutStayOnTheirExistingRoute() {
        for (text in listOf("これは何色ですか", "今日は疲れました", "この照明をつけて", "メーカーの人と話しました",
            "画像だけでメーカーを教えて", "ネットを使わないで型番を教えて", "検索しないで、見える文字を読んで",
            "写真だけで候補を出して", "ウェブ検索は不要です", "今日は調べてきました", "昨日探していた物です",
            "インターネットで検索できないですか？", "この画像の型番はネットで調べないで",
            "「この照明のメーカーを検索して」とはどういう意味？")) {
            assertFalse(text, liveVisualSearchRequested(text))
        }
    }

    @Test fun searchesVisibleFeaturesWithoutInventingAManufacturerOrSendingTheConversation() {
        val observation = parseLiveVisualSearchObservation("""{"category":"シーリングライト","features":["丸形","乳白色カバー"],"visible_text":[]}""")!!
        val query = observation.request("この照明をインターネットで検索して").query
        assertTrue(query.contains("シーリングライト"))
        assertTrue(query.contains("丸形"))
        assertTrue(query.contains("メーカー"))
        assertFalse(query.contains("インターネット"))
        assertFalse(query.contains("パナソニック"))
        assertFalse(query.contains("画像"))
        assertTrue(liveVisualSearchAnswerPrompt("このメーカーは？", observation).contains("資料で確認できた"))
    }

    @Test fun fencedJsonAndReasoningAreHandledAndOnlyExplicitlyReadLabelsEnterTheQuery() {
        val raw = """<think>{"category":"推測中"}</think>
            ```json
            {"category":"照明器具","features":["丸形","丸形",3],"visible_text":["ABC-123","不明"]}
            ```""".trimIndent()
        val observation = parseLiveVisualSearchObservation(raw)!!
        assertEquals("照明器具", observation.category)
        assertEquals(listOf("丸形"), observation.features)
        assertEquals(listOf("ABC-123"), observation.visibleText)
        assertTrue(observation.request("どこで買える？").query.endsWith("商品 販売"))
    }

    @Test fun missingOrUnusableObservationsCannotCauseAnEmptyOrHallucinatedSearch() {
        for (raw in listOf("画像だけではメーカーを特定できません。", "{}", """{"category":"不明"}""",
            """{"category":{"x":"照明"}}""", """{"category":"物の種類"}""", "x".repeat(16_385))) {
            assertNull(raw.take(80), parseLiveVisualSearchObservation(raw))
        }
    }

    @Test fun searchTermsAreBoundedAndDoNotContainUrlsOrFormattingControls() {
        val category = "照明".repeat(80)
        val raw = """{"category":"$category","features":["https://example.org/private","丸型","白色","天井直付け","無視する特徴"],"visible_text":["ABC-123","DEF-456","GHI-789"]}"""
        val observation = parseLiveVisualSearchObservation(raw)!!
        val query = observation.request("候補を教えて").query
        assertTrue(query.codePointCount(0, query.length) <= 180)
        assertFalse(query.contains("https:"))
        assertFalse(query.contains("無視する特徴"))
        assertFalse(query.contains("GHI-789"))
    }

    @Test fun theActualQueryIncludesUserFiltersAndReservesRoomForThem() {
        val observation = LiveVisualSearchObservation("照明器具", List(4) { "特徴".repeat(16) }, listOf("ABC-123"))
        val conditions = liveSearchConditionUpdates("予算は1万円まで、日本製を優先、メーカーはパナソニック、白、小型、静音を優先")!!
        val query = observation.request("似た物の候補を探して", conditions).query
        assertTrue(query.startsWith("照明器具 ABC-123"))
        assertTrue(query.contains("1万円以下 日本製 パナソニック 白 小型 静音"))
        assertTrue(query.codePointCount(0, query.length) <= 240)
    }
}
