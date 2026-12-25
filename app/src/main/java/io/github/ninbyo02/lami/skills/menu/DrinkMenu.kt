package io.github.ninbyo02.lami.skills.menu

import java.text.Normalizer
import kotlin.math.abs

internal enum class DrinkKind(val label: String) {
    SAKE("日本酒"),
    SHOCHU("焼酎"),
    BEER("ビール"),
    HIGHBALL("ハイボール・ウイスキー"),
    SOUR("サワー・酎ハイ"),
    WINE("ワイン"),
    FRUIT_LIQUOR("梅酒・果実酒"),
    COCKTAIL("カクテル"),
    NON_ALCOHOLIC("ノンアルコール"),
    UNKNOWN("種類未確認"),
}

internal data class DrinkMenuItem(val name: String, val priceYen: Int?, val kind: DrinkKind) {
    val brandName: String?
        get() {
            if (kind != DrinkKind.SAKE && kind != DrinkKind.SHOCHU) return null
            return name.replace(drinkTypePrefix, "").replace(servingSuffix, "").trim()
                .takeIf { it.length in 2..40 && brandCharacters.matches(it) && kindHeader(it) == null &&
                    it !in genericSakeNames && it.any(Char::isLetter) && !numberWithCurrency.containsMatchIn(it) }
        }
}

internal data class DrinkMenuLine(
    val text: String,
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
) {
    private val height get() = bottom - top
    val positioned get() = right > left && height > 0

    fun isLeftOfPrice(price: DrinkMenuLine): Boolean =
        positioned && price.positioned && right <= price.left &&
            abs((top + bottom) - (price.top + price.bottom)) <= minOf(height, price.height)

    fun isBelowHeading(heading: DrinkMenuLine): Boolean =
        positioned && heading.positioned && top >= heading.bottom &&
            left in (heading.left - 2 * height)..(heading.right + 2 * height)
}

private data class PricedName(val name: String, val yen: Int?)

/** Match separate prices to the nearest item on their row. Leave missing or conflicting prices unknown. */
internal fun readDrinkMenu(lines: List<DrinkMenuLine>): List<DrinkMenuItem> {
    val rows = lines.map { it.copy(text = normalizedMenuText(it.text)) }
    val headings = rows.indices.mapNotNull { index -> kindHeader(rows[index].text)?.let { index to it } }
    val names = rows.indices.mapNotNull { index ->
        val text = rows[index].text
        if (kindHeader(text) != null || menuNote.containsMatchIn(text)) return@mapNotNull null
        val parsed = pricedName(text)
        if (parsed.name.length > 64 || parsed.name.none(Char::isLetter) || servingOnly.matches(parsed.name))
            return@mapNotNull null
        index to parsed
    }
    val separatePrices = mutableMapOf<Int, MutableSet<Int>>()
    rows.forEachIndexed { index, row ->
        val yen = priceOnItsOwn(row.text) ?: return@forEachIndexed
        val target = if (row.positioned) {
            names.filter { (i, _) -> rows[i].isLeftOfPrice(row) }.maxByOrNull { (i, _) -> rows[i].right }
        } else {
            names.firstOrNull { (i, _) -> i == index - 1 }
        } ?: return@forEachIndexed
        separatePrices.getOrPut(target.first) { mutableSetOf() }.add(yen)
    }
    return names.mapNotNull { (index, priced) ->
        val row = rows[index]
        val heading = if (row.positioned) {
            headings.filter { (i, _) -> row.isBelowHeading(rows[i]) }.maxByOrNull { (i, _) -> rows[i].bottom }
        } else {
            headings.lastOrNull { (i, _) -> i < index }
        }?.second
        val kind = kindFromDrinkName(priced.name) ?: heading ?: DrinkKind.UNKNOWN
        val yen = priced.yen ?: separatePrices[index]?.singleOrNull()
        DrinkMenuItem(priced.name, yen, kind).takeIf { yen != null || kind != DrinkKind.UNKNOWN }
    }.distinct()
}

private fun normalizedMenuText(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC)
    .replace(menuSpace, " ").trim().trimStart('●', '○', '◯', '★', '☆', '◆', '・').trim()

private fun pricedName(text: String): PricedName {
    val explicit = explicitPrice.find(text)
    val match = explicit ?: barePrice.find(text) ?: return PricedName(text, null)
    val amount = match.groupValues.drop(1).firstOrNull(String::isNotEmpty)
    // A bare year can be part of a vintage name. It needs a currency marker or a separate price column.
    if (explicit == null && amount != null && vintageYear.matches(amount)) return PricedName(text, null)
    val name = text.substring(0, match.range.first).trimEnd(' ', '.', '…', '‥', '・', ':', '=', '-', '—')
    if (numberWithCurrency.containsMatchIn(name) || multiplePriceEnding.containsMatchIn(name)) {
        return PricedName(text, null)
    }
    return PricedName(name, amount?.yen())
}

private fun priceOnItsOwn(text: String): Int? {
    val match = explicitPrice.matchEntire(text) ?: bareYen.matchEntire(text) ?: return null
    return match.groupValues.drop(1).firstOrNull(String::isNotEmpty)?.yen()
}

private fun String.yen(): Int? = replace(",", "").toIntOrNull()?.takeIf { it in 1..99_999 }

private fun kindHeader(text: String): DrinkKind? =
    when (text.trim(' ', '[', ']', '【', '】', '「', '」', '〈', '〉', '《', '》', '=', '-', ':')
        .removeSuffix("メニュー").trim()) {
        "日本酒", "地酒", "日本酒・地酒", "本日の日本酒", "本日の地酒", "冷酒・熱燗", "酒", "SAKE" -> DrinkKind.SAKE
        "焼酎", "本格焼酎", "芋焼酎", "麦焼酎", "米焼酎", "黒糖焼酎", "芋", "麦", "米", "泡盛", "SHOCHU" -> DrinkKind.SHOCHU
        "ビール", "生ビール", "瓶ビール", "BEER" -> DrinkKind.BEER
        "ハイボール", "ウイスキー", "ウィスキー", "WHISKY", "HIGHBALL" -> DrinkKind.HIGHBALL
        "サワー", "酎ハイ", "チューハイ", "サワー・酎ハイ", "サワー・チューハイ" -> DrinkKind.SOUR
        "ワイン", "赤ワイン", "白ワイン", "WINE" -> DrinkKind.WINE
        "梅酒", "果実酒", "梅酒・果実酒" -> DrinkKind.FRUIT_LIQUOR
        "カクテル", "COCKTAIL" -> DrinkKind.COCKTAIL
        "ノンアル", "ノンアルコール", "ソフトドリンク", "ノンアルコール・ソフトドリンク" -> DrinkKind.NON_ALCOHOLIC
        else -> null
    }

private fun kindFromDrinkName(name: String): DrinkKind? = when {
    alcoholFree.containsMatchIn(name) -> DrinkKind.NON_ALCOHOLIC
    sake.containsMatchIn(name) -> DrinkKind.SAKE
    shochu.containsMatchIn(name) -> DrinkKind.SHOCHU
    beer.containsMatchIn(name) -> DrinkKind.BEER
    highball.containsMatchIn(name) -> DrinkKind.HIGHBALL
    sour.containsMatchIn(name) -> DrinkKind.SOUR
    wine.containsMatchIn(name) -> DrinkKind.WINE
    fruitLiquor.containsMatchIn(name) -> DrinkKind.FRUIT_LIQUOR
    cocktail.containsMatchIn(name) -> DrinkKind.COCKTAIL
    softDrink.containsMatchIn(name) -> DrinkKind.NON_ALCOHOLIC
    else -> null
}

private const val yenNumber = """(?:[0-9]{1,2},[0-9]{3}|[0-9]{1,5})"""
private const val taxLabel = """(?:\s*\(\s*(?:税込|税抜)\s*\))?"""
private val numberWithCurrency = Regex("""¥\s*$yenNumber|$yenNumber\s*円""")
private val explicitPrice = Regex("""(?:¥\s*($yenNumber)|(?<![0-9,])($yenNumber)\s*円)$taxLabel\s*$""")
private val barePrice = Regex("""(?:\s+|[.・…‥]{2,})((?:[0-9]{1,2},)?[0-9]{3}|[0-9]{4,5})$taxLabel\s*$""")
private val bareYen = Regex("""((?:[0-9]{1,2},)?[0-9]{3}|[0-9]{4,5})$taxLabel""")
private val vintageYear = Regex("""20[0-4][0-9]""")
private val multiplePriceEnding = Regex("""[0-9]{3,5}\s*[/／〜～]\s*$""")
private val menuSpace = Regex("""[\s\p{Cc}\p{Cf}]+""")
private val menuNote = Regex("""^(?:※|税込|税抜|本日|当店|DRINK|ドリンクメニュー|お通し|席料|チャージ|フード|料理|飲み放題|ラストオーダー|お一人様|おひとり様|各種\s*[:：])""", RegexOption.IGNORE_CASE)
private val servingOnly = Regex("""(?:グラス|ボトル|デキャンタ|一合|二合|1合|2合|大|中|小|各種|ロック|お湯割り|水割り|ソーダ割り)""")
private val sake = Regex("""日本酒|地酒|大吟醸|吟醸|純米|本醸造|生酛|山廃|冷酒|熱燗""")
private val shochu = Regex("""焼酎|泡盛|\((?:芋|麦|米|黒糖|そば)\)|^(?:芋|麦|米|黒糖|そば)\s""")
private val beer = Regex("""生ビール|瓶ビール|ビール|生中|ビア$|一番搾り|スーパードライ|プレミアムモルツ|黒ラベル""")
private val highball = Regex("""ハイボール|ウ[イィ]スキー""")
private val sour = Regex("""サワー|酎ハイ|チューハイ|(?:ウーロン|緑茶|ジャスミン|紅茶|トマト)ハイ""")
private val wine = Regex("""ワイン|スパークリング|シャンパン""")
private val fruitLiquor = Regex("""梅酒|果実酒|ゆず酒|柚子酒|あんず酒|杏露酒""")
private val cocktail = Regex("""カクテル|カシス|ジントニック|モスコミュール|ファジーネーブル|シャンディガフ""")
private val alcoholFree = Regex("""ノンアル|アルコールフリー|(?:^|\D)0(?:\.0{1,2})?%""")
private val softDrink = Regex("""ウーロン茶|烏龍茶|緑茶|ほうじ茶|ジャスミン茶|ジュース|コーラ|ジンジャーエール|炭酸水|ミネラルウォーター|^お水$|^水$""")
private val drinkTypePrefix = Regex("""^(?:日本酒|地酒|(?:本格|芋|麦|米|黒糖|そば)?焼酎|(?:芋|麦|米|黒糖|そば))[\s:・]+""")
private val servingSuffix = Regex("""(?:\s*\((?:芋|麦|米|黒糖|そば|グラス|ボトル|[一二12]合|ロック|ソーダ割り)\)|(?:\s+|(?<=\)))(?:グラス|ボトル|[一二12]合|ロック|水割り|お湯割り|ソーダ割り)|\s+[0-9]{2,4}\s*[mM][lL])+$""")
private val brandCharacters = Regex("""[\p{L}\p{N} 々〆ヶ・.:+'_-]+""")
private val genericSakeNames = setOf("純米", "純米酒", "純米吟醸", "純米大吟醸", "吟醸", "大吟醸", "本醸造", "熱燗", "冷酒", "燗酒", "おすすめ日本酒")
