package io.github.ninbyo02.lami.skills.menu

import io.github.ninbyo02.lami.skills.web.WebSearchBodyStatus
import io.github.ninbyo02.lami.skills.web.WebSearchHit
import io.github.ninbyo02.lami.skills.web.WebSearchSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DrinkMenuTest {
    @Test fun keepsOnlyMenuItemsAndPreservesLabelsAndPrices() {
        val items = readDrinkMenu(listOf(
            "ドリンクメニュー", "ビール", "生ビール　５８０円（税込）", "日本酒", "獺祭 45",
            "八海山　￥１，１００", "醸し人九平次 2025", "焼酎", "黒霧島（芋）グラス 550円",
            "ウーロンハイ 450", "ウーロン茶 350円", "飲み放題 1,980円", "※税込価格です",
        ).map { DrinkMenuLine(it) })

        assertEquals(
            listOf(
                DrinkMenuItem("生ビール", 580, DrinkKind.BEER),
                DrinkMenuItem("獺祭 45", null, DrinkKind.SAKE),
                DrinkMenuItem("八海山", 1100, DrinkKind.SAKE),
                DrinkMenuItem("醸し人九平次 2025", null, DrinkKind.SAKE),
                DrinkMenuItem("黒霧島(芋)グラス", 550, DrinkKind.SHOCHU),
                DrinkMenuItem("ウーロンハイ", 450, DrinkKind.SOUR),
                DrinkMenuItem("ウーロン茶", 350, DrinkKind.NON_ALCOHOLIC),
            ),
            items,
        )
    }

    @Test fun matchesPricesAndHeadingsAcrossColumnsWithoutBorrowingAdjacentPrices() {
        val items = readDrinkMenu(listOf(
            DrinkMenuLine("地酒", 24, 0, 65, 15),
            DrinkMenuLine("焼酎", 285, 0, 328, 15),
            DrinkMenuLine("八海山", 25, 20, 84, 40),
            DrinkMenuLine("黒霧島 (芋)", 285, 21, 399, 41),
            DrinkMenuLine("550円", 430, 22, 483, 42),
            DrinkMenuLine("¥850", 179, 21, 227, 42),
            DrinkMenuLine("獺祭 45", 24, 51, 100, 70),
            DrinkMenuLine("二階堂 (麦)", 285, 51, 383, 70),
            DrinkMenuLine("480", 430, 52, 480, 71),
        ))
        assertEquals(listOf(850, 550, null, 480), items.map { it.priceYen })
        assertEquals(listOf(DrinkKind.SAKE, DrinkKind.SHOCHU, DrinkKind.SAKE, DrinkKind.SHOCHU), items.map { it.kind })
    }

    @Test fun ranksConfirmedItemsAndNeverGuessesAlcoholFree() {
        val wine = DrinkMenuItem("赤ワイン", 600, DrinkKind.WINE)
        val shochu = DrinkMenuItem("黒霧島 (芋)", 520, DrinkKind.SHOCHU)
        val unknown = DrinkMenuItem("特製ソーダ", 400, DrinkKind.UNKNOWN)
        val tea = DrinkMenuItem("ウーロン茶", 300, DrinkKind.NON_ALCOHOLIC)
        val menu = listOf(wine, unknown, shochu, tea)

        assertEquals(shochu, recommendMenuDrinks(menu, MenuDish.YAKITORI, nonAlcoholicOnly = false).first())
        assertEquals(listOf(tea), recommendMenuDrinks(menu, MenuDish.YAKITORI, nonAlcoholicOnly = true))
        assertTrue(recommendMenuDrinks(menu - tea, null, nonAlcoholicOnly = true).isEmpty())
    }

    @Test fun searchesOnlyTheBrandAndUsesMatchedReadSources() {
        val item = DrinkMenuItem("芋焼酎 黒霧島 (芋) グラス", 520, DrinkKind.SHOCHU)
        assertEquals("黒霧島", item.brandName)
        assertEquals("黒霧島", item.copy(name = "黒霧島(芋)グラス").brandName)
        assertNull(DrinkMenuItem("冷酒", 510, DrinkKind.SAKE).brandName)
        assertNull(DrinkMenuItem("黒霧島 500円 ボトル 800円", null, DrinkKind.SHOCHU).brandName)

        val matching = WebSearchHit("黒霧島の製品情報", "https://example.com/product", "")
        val unrelated = WebSearchHit("他の焼酎", "https://example.com/other", "麦焼酎です")
        val advice = brandServingAdvice(item, "黒霧島", listOf(
            WebSearchSource(unrelated, "麦焼酎で香ばしい。", WebSearchBodyStatus.READ),
            WebSearchSource(matching, "黒霧島はさつまいもを使った芋焼酎です。", WebSearchBodyStatus.READ),
        ))
        assertEquals(matching, advice.source)
        assertEquals("黒霧島はさつまいもを使った芋焼酎です", advice.excerpt)
        assertTrue(advice.advice?.food.orEmpty().contains("豚の角煮"))
        assertNull(brandServingAdvice(item, "黒霧島", listOf(WebSearchSource(matching))).excerpt)

        val servingSource = WebSearchSource(
            matching,
            "黒霧島は唐揚げとよく合うと紹介されています。黒霧島はロックがおすすめです。",
            WebSearchBodyStatus.READ,
        )
        val serving = brandServingAdvice(item, "黒霧島", listOf(servingSource))
        assertEquals(DrinkServingAdvice("唐揚げ", "ロック"), serving.advice)
    }
}
