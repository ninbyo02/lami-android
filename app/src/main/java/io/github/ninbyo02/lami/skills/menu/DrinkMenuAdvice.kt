package io.github.ninbyo02.lami.skills.menu

import io.github.ninbyo02.lami.skills.web.WebSearchBodyStatus
import io.github.ninbyo02.lami.skills.web.WebSearchHit
import io.github.ninbyo02.lami.skills.web.WebSearchSource
import java.text.Normalizer
import java.util.Locale

internal enum class MenuDish(val label: String) {
    SASHIMI("刺身"),
    YAKITORI("焼き鳥"),
    FRIED("揚げ物"),
    SIMMERED("煮込み"),
}

internal data class DrinkServingAdvice(val food: String, val serving: String)

internal data class DrinkBrandAdvice(
    val advice: DrinkServingAdvice?,
    val source: WebSearchHit?,
    val excerpt: String?,
    val bodyRead: Boolean,
)

private val dishPreferences = mapOf(
    MenuDish.SASHIMI to listOf(DrinkKind.SAKE, DrinkKind.WINE, DrinkKind.SHOCHU),
    MenuDish.YAKITORI to listOf(DrinkKind.SHOCHU, DrinkKind.HIGHBALL, DrinkKind.BEER, DrinkKind.SAKE),
    MenuDish.FRIED to listOf(DrinkKind.BEER, DrinkKind.SOUR, DrinkKind.HIGHBALL, DrinkKind.SHOCHU),
    MenuDish.SIMMERED to listOf(DrinkKind.SHOCHU, DrinkKind.SAKE, DrinkKind.WINE),
)

internal fun recommendMenuDrinks(
    menu: List<DrinkMenuItem>,
    dish: MenuDish?,
    nonAlcoholicOnly: Boolean,
): List<DrinkMenuItem> {
    val preferredKinds = dishPreferences[dish].orEmpty()
    return menu.filter { !nonAlcoholicOnly || it.kind == DrinkKind.NON_ALCOHOLIC }
        .sortedWith(compareBy(
            { preferredKinds.indexOf(it.kind).takeIf { index -> index >= 0 } ?: preferredKinds.size },
            { it.kind == DrinkKind.UNKNOWN },
            { it.priceYen == null },
        )).take(3)
}

internal fun menuServingAdvice(item: DrinkMenuItem): DrinkServingAdvice? =
    servingAdvice(item.kind, item.name)

private fun servingAdvice(kind: DrinkKind, description: String): DrinkServingAdvice? = when (kind) {
    DrinkKind.SAKE -> when {
        sakeFragrant.containsMatchIn(description) ->
            DrinkServingAdvice("白身魚の刺身や冷奴など、味付けが穏やかな料理", "少し冷やして香りを楽しむ")
        sakeRich.containsMatchIn(description) ->
            DrinkServingAdvice("焼き魚やだしの利いた煮物", "常温で試し、燗を頼めるならぬる燗も候補")
        else -> DrinkServingAdvice("刺身や焼き魚", "冷酒か常温から。香りや旨みに合わせて選ぶ")
    }
    DrinkKind.SHOCHU -> when {
        sweetPotatoShochu.containsMatchIn(description) ->
            DrinkServingAdvice("豚の角煮やタレの焼き鳥", "お湯割りで香りを楽しむか、ロックで少しずつ")
        lighterShochu.containsMatchIn(description) ->
            DrinkServingAdvice("塩の焼き鳥や天ぷら", "水割りやソーダ割りですっきり")
        else -> DrinkServingAdvice("焼き鳥や煮込み", "すっきり飲むなら水割り、香りを楽しむならお湯割り")
    }
    DrinkKind.BEER -> DrinkServingAdvice("唐揚げや塩の焼き鳥", "よく冷やして、揚げ物の合間に")
    DrinkKind.HIGHBALL -> DrinkServingAdvice("タレの焼き鳥や唐揚げ", "炭酸が残っているうちに、冷たいうちから")
    DrinkKind.SOUR -> DrinkServingAdvice("唐揚げや塩の焼き鳥", "食事と合わせるなら、甘さ控えめのものを店員さんに聞く")
    DrinkKind.WINE -> when {
        description.contains("赤") -> DrinkServingAdvice("タレの焼き鳥や肉の煮込み", "グラスで頼み、香りを見ながら")
        else -> DrinkServingAdvice("白身魚や天ぷら", "グラスで少し冷やして")
    }
    DrinkKind.FRUIT_LIQUOR -> DrinkServingAdvice("チーズや軽いデザート", "さっぱりならソーダ割り、味を楽しむならロック")
    DrinkKind.COCKTAIL -> DrinkServingAdvice("ポテトやチーズなどの軽いおつまみ", "甘さの好みに合わせて選ぶ")
    DrinkKind.NON_ALCOHOLIC -> DrinkServingAdvice("塩気のあるおつまみや揚げ物", "冷たいものか、温かいお茶をお好みで")
    DrinkKind.UNKNOWN -> null
}

/** Use only sources whose title identifies the selected product. Unread pages never drive the advice. */
internal fun brandServingAdvice(item: DrinkMenuItem, brand: String, sources: List<WebSearchSource>): DrinkBrandAdvice {
    val name = searchableName(brand)
    val matched = sources.filter { name.isNotEmpty() && searchableName(it.hit.title).contains(name) }
    val confirmed = matched.firstOrNull { it.bodyStatus == WebSearchBodyStatus.READ && !it.body.isNullOrBlank() }
    val excerpts = confirmed?.body.orEmpty().lineSequence().flatMap { it.splitToSequence('。') }
        .map(String::trim).filter { searchableName(it).contains(name) }.toList()
    val pairing = excerpts.firstNotNullOfOrNull { recommendedFood.find(it)?.groupValues?.get(1) }
    val serving = excerpts.firstNotNullOfOrNull { recommendedServing.find(it)?.groupValues?.get(1) }
    val excerpt = excerpts.firstOrNull { recommendedFood.containsMatchIn(it) || recommendedServing.containsMatchIn(it) }
        ?: excerpts.firstOrNull(brandDetails::containsMatchIn)
    val suggested = servingAdvice(item.kind, listOfNotNull(item.name, excerpt).joinToString(" "))
    val source = confirmed ?: matched.firstOrNull()
    return DrinkBrandAdvice(
        advice = suggested?.copy(food = pairing ?: suggested.food, serving = serving ?: suggested.serving),
        source = source?.hit,
        excerpt = excerpt?.take(150),
        bodyRead = confirmed != null,
    )
}

private fun searchableName(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKC)
    .lowercase(Locale.ROOT).filter(Char::isLetterOrDigit)

private val sakeFragrant = Regex("""吟醸|フルーティ|華やか|香り高い""")
private val sakeRich = Regex("""生酛|山廃|旨口|旨みが強|コクのある""")
private val sweetPotatoShochu = Regex("""芋焼酎|さつまいも|サツマイモ|黄金千貫|\(芋\)|^芋\s""")
private val lighterShochu = Regex("""麦焼酎|米焼酎|\((?:麦|米)\)|^(?:麦|米)\s""")
private val brandDetails = Regex("""味わい|香り|飲み方|辛口|甘口|旨み|芋焼酎|麦焼酎|米焼酎|相性|冷や|お湯割り|ロック""")
private val recommendedFood = Regex("""(刺身|白身魚|焼き魚|寿司|焼き鳥|唐揚げ|天ぷら|豚の角煮|煮物)(?:との相性が良い|と相性が良い|とよく合う|によく合う|がおすすめ)""")
private val recommendedServing = Regex("""(お湯割り|水割り|ソーダ割り|ロック|冷酒|常温|ぬる燗|熱燗|冷やして飲む)(?:がおすすめ|がお勧め|が好適)""")
