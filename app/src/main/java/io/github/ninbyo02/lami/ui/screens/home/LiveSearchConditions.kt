package io.github.ninbyo02.lami.ui.screens.home

import java.text.Normalizer

internal enum class LiveSearchConditionKind(val label: String) {
    BUDGET("予算"), ORIGIN("製造国"), BRAND("メーカー"), COLOR("色"), SIZE("サイズ"), FEATURE("機能"), ORDER("並び順"),
    DATE("日程"), VENUE("屋内・屋外"),
}

internal data class LiveSearchCondition(val kind: LiveSearchConditionKind, val text: String)

/** Only complete, short filters are continuations. Appliance commands and other questions keep their routes. */
internal fun liveSearchConditionUpdates(utterance: String): List<LiveSearchCondition>? {
    val text = normalizeSearchCondition(utterance)
        .replaceFirst(Regex("^(?:(?:うん|はい|あ|えっと|えーと|違う|いや|そうじゃなくて)[、,\\s]+)+"), "")
        .replaceFirst(Regex("^(?:条件(?:は|を追加して|を追加|を変更して)?|追加で|それと|あと)[、,:：\\s]*"), "")
    if (text.length !in 1..180 || Regex("[?？「」『』\"<>`\\n]|https?://|(?:です|ます)か|検索しない|検索をやめ|照明|エアコン|つけて|消して|送信|実行|購入して|注文").containsMatchIn(text)) return null
    val parts = text.split(Regex("[、,。;；]+|(?:それと|それから|あとは|かつ)"))
        .map(String::trim).filter(String::isNotEmpty)
    if (parts.isEmpty() || parts.size > 6) return null
    return parts.map { parseSearchCondition(it) ?: return null }.asReversed().distinctBy { it.kind }.asReversed()
}

private fun normalizeSearchCondition(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC)
    .replace(Regex("(?<=[0-9]),(?=[0-9]{3}(?:[^0-9]|$))"), "")
    .trim().trimEnd('。', '.', '!', '！').trim()

private val CONDITION_END = "(?:にして(?:ください|下さい)?|で(?:探して(?:ください|下さい)?|お願い(?:します)?)?|(?:を)?優先(?:して(?:ください|下さい)?)?|(?:の)?もの(?:を)?(?:優先|探して)?|(?:の)?物(?:を)?(?:優先|探して)?|がいい(?:です)?|に絞って|だけ(?:で(?:(?:探して|検索して)(?:ください|下さい)?)?)?|のみ)?"
private val MONEY = "[0-9一二三四五六七八九十百千万]+(?:\\.[0-9]+)?(?:万|千)?(?:[0-9]+千)?円"
private const val ORIGIN_WORD = "(?:日本製|国産|中国製|台湾製|韓国製|米国製|ドイツ製)"
private val BUDGET = Regex("^(?:(?:予算|価格|値段)(?:は|を)?(?:上限)?\\s*)?($MONEY)(まで|以下|以内|程度|くらい|ぐらい)?$CONDITION_END$")
private val ORIGIN = Regex("^(?:製造国(?:は|を)?)?($ORIGIN_WORD)$CONDITION_END$")
private val BRAND = Regex("^(?:メーカー|ブランド)(?:は|を)?[\\s:：]*(.{1,24}?)$CONDITION_END$")
private val COLOR = Regex("^(?:色(?:は|を)?)?(白|白色|白い|黒|黒色|黒い|赤|赤色|青|青色|グレー|ベージュ|シルバー|木目)(?:もの|物)?$CONDITION_END$")
private val SIZE = Regex("^(?:サイズ(?:は|を)?)?(小型|小さめ|コンパクト|大型|大きめ|薄型)$CONDITION_END$")
private val FEATURE = Regex("^(静音|静かな|防水|防塵|調光対応|調色対応|省エネ|電池式|充電式|コードレス)(?:タイプ|もの|物)?$CONDITION_END$")
private val ORDER = Regex("^(安い順|価格の安い順|安いもの|安い物)$CONDITION_END$")
private const val DATE_WORD = "(?:今日|明日|明後日|(?:今|来)週(?:末)?|[月火水木金土日]曜(?:日)?|平日|[0-9]{1,2}月[0-9]{1,2}日)"
private val DATE = Regex("^(?:日程(?:は|を)?)?($DATE_WORD)$CONDITION_END$")
private val VENUE = Regex("^(?:会場(?:は|を)?)?(屋内|室内|屋外)$CONDITION_END$")

private fun parseSearchCondition(text: String): LiveSearchCondition? {
    fun condition(kind: LiveSearchConditionKind, value: String) = LiveSearchCondition(kind, value)
    Regex("^(予算|価格|値段|製造国|メーカー|ブランド|色|サイズ|機能|並び順|日程|会場)(?:は|に|の)?(?:指定しない|こだわらない|制限なし|おまかせ)$").matchEntire(text)?.let {
        val kind = when (it.groupValues[1]) {
            "予算", "価格", "値段" -> LiveSearchConditionKind.BUDGET
            "製造国" -> LiveSearchConditionKind.ORIGIN
            "メーカー", "ブランド" -> LiveSearchConditionKind.BRAND
            "色" -> LiveSearchConditionKind.COLOR
            "サイズ" -> LiveSearchConditionKind.SIZE
            "機能" -> LiveSearchConditionKind.FEATURE
            "日程" -> LiveSearchConditionKind.DATE
            "会場" -> LiveSearchConditionKind.VENUE
            else -> LiveSearchConditionKind.ORDER
        }
        return condition(kind, "")
    }
    if (Regex("^(?:国産|日本製)(?:に|には)こだわらない$").matches(text)) return condition(LiveSearchConditionKind.ORIGIN, "")
    if (Regex("^(?:参加費(?:は|を)?)?無料$CONDITION_END$").matches(text)) return condition(LiveSearchConditionKind.BUDGET, "無料")
    DATE.matchEntire(text)?.let { return condition(LiveSearchConditionKind.DATE, it.groupValues[1]) }
    VENUE.matchEntire(text)?.let { return condition(LiveSearchConditionKind.VENUE, it.groupValues[1].replace("室内", "屋内")) }
    BUDGET.matchEntire(text)?.let {
        if (it.groupValues[1].length > 22) return null
        val suffix = if (it.groupValues[2] in listOf("程度", "くらい", "ぐらい")) "程度" else "以下"
        return condition(LiveSearchConditionKind.BUDGET, "${it.groupValues[1]}$suffix")
    }
    ORIGIN.matchEntire(text)?.let { return condition(LiveSearchConditionKind.ORIGIN, it.groupValues[1]) }
    BRAND.matchEntire(text)?.let {
        val brand = it.groupValues[1].trim()
        if (brand.isBlank() || Regex("指定しない|こだわらない|何|どこ|教えて|[、,。]").containsMatchIn(brand)) return null
        return condition(LiveSearchConditionKind.BRAND, brand)
    }
    COLOR.matchEntire(text)?.let { return condition(LiveSearchConditionKind.COLOR, it.groupValues[1].removeSuffix("い")) }
    SIZE.matchEntire(text)?.let { return condition(LiveSearchConditionKind.SIZE, it.groupValues[1]) }
    FEATURE.matchEntire(text)?.let { return condition(LiveSearchConditionKind.FEATURE, it.groupValues[1].replace("静かな", "静音")) }
    ORDER.matchEntire(text)?.let { return condition(LiveSearchConditionKind.ORDER, "価格の安い順") }
    return null
}

internal fun mergeLiveSearchConditions(
    current: List<LiveSearchCondition>, updates: List<LiveSearchCondition>,
): List<LiveSearchCondition> = (current.filter { old -> updates.none { it.kind == old.kind } } + updates.filter { it.text.isNotEmpty() })
    .sortedBy { it.kind.ordinal }

/** Seed only explicit filters, leaving the original question intact for the answer prompt. */
internal fun initialLiveSearchConditions(question: String): List<LiveSearchCondition> {
    val text = normalizeSearchCondition(question)
    val budget = Regex("(?:予算(?:は|を)?\\s*)?($MONEY)(?:まで|以下|以内)").find(text)
        ?.takeIf { it.groupValues[1].length <= 22 }
        ?.let { LiveSearchCondition(LiveSearchConditionKind.BUDGET, "${it.groupValues[1]}以下") }
    val origin = Regex(ORIGIN_WORD).findAll(text)
        .filterNot { Regex("^(?:ではなく|以外|を除|は除|は避|には?こだわ|でなく|じゃなく|は不要)").containsMatchIn(text.drop(it.range.last + 1)) }
        .lastOrNull()
        ?.let { LiveSearchCondition(LiveSearchConditionKind.ORIGIN, it.value) }
    return listOfNotNull(budget, origin)
}

internal fun liveSearchConditionSummary(conditions: List<LiveSearchCondition>): String =
    conditions.joinToString("・") { it.text }

internal fun initialLiveTextSearchSubject(subject: String): Pair<String, List<LiveSearchCondition>> {
    var text = normalizeSearchCondition(subject)
    val matches = listOfNotNull(
        Regex("(?:予算(?:は|を)?\\s*)?$MONEY(?:まで|以下|以内)|無料(?=の|で|だけ)").find(text),
        Regex("$DATE_WORD(?=の|に|[、, ]|$)").find(text),
        Regex("(?:屋内|室内|屋外)(?=の|で|だけ|$)").find(text),
        Regex("$ORIGIN_WORD(?=の|で(?:[、,\\s]|$)|だけ|[、, ]|$)").find(text),
    ).mapNotNull { match -> parseSearchCondition(match.value)?.let { match to it } }
    for ((match, _) in matches.sortedByDescending { it.first.range.first }) {
        text = text.replaceRange(match.range, " ")
    }
    return text.trim() to matches.map { it.second }.sortedBy { it.kind.ordinal }
}
