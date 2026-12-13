package io.github.ninbyo02.lami.ui.screens.home

import java.text.Normalizer

/** Small, local cue selection for recognized speech; this does not infer emotion from audio. */
internal enum class LiveBackchannelContent(val preferred: List<String>, val fallback: List<String> = emptyList()) {
    LISTENING(listOf("うん。", "そっか。", "そうなんだ。")),
    POSITIVE(listOf("よかった。", "いいね。"), listOf("うん。", "そうなんだ。")),
    DIFFICULT(listOf("そっか。", "大変だね。"), listOf("うん。")),
    EXPLANATION(listOf("なるほど。", "そうなんだ。"), listOf("うん。", "そっか。")),
    NOD_ONLY(emptyList()),
}

internal val LIVE_BACKCHANNEL_PHRASES = LiveBackchannelContent.entries
    .flatMap { it.preferred + it.fallback }.distinct()

internal val LIVE_BACKCHANNEL_OPENING_PHRASES = listOf("うん。", "そっか。")

/** Classify only new speech. Quotation/conditional evidence remains scoped to the entire utterance. */
internal fun liveBackchannelContent(newText: String?, utterance: String): LiveBackchannelContent {
    if (newText == null || newText.isBlank()) return LiveBackchannelContent.NOD_ONLY
    val full = Normalizer.normalize(utterance, Normalizer.Form.NFKC)
    if (full.any { it in "「」『』\"“”‘’" } || CONDITIONAL.containsMatchIn(full)) {
        return LiveBackchannelContent.NOD_ONLY
    }
    val content = Normalizer.normalize(newText, Normalizer.Form.NFKC).trim()
    if (NON_NARRATIVE.containsMatchIn(content) || REQUEST_END.containsMatchIn(content)) {
        return LiveBackchannelContent.NOD_ONLY
    }
    val clause = content.split(CLAUSE_BOUNDARY).lastOrNull { it.isNotBlank() }?.trim().orEmpty()
    if (clause.isBlank() || UNCERTAIN.containsMatchIn(clause) || REPORTED.containsMatchIn(clause)) {
        return LiveBackchannelContent.LISTENING
    }
    // A feeling followed by denial is different from a negative fact followed by a feeling:
    // 「嬉しいことは何もない」 stays neutral; 「眠れないからつらい」 can acknowledge difficulty.
    val negationAt = NEGATION.findAll(clause).lastOrNull()?.range?.first ?: -1
    val positive = POSITIVE.findAll(clause).lastOrNull()?.range?.last?.let { it >= negationAt } == true
    val difficult = DIFFICULT.findAll(clause).lastOrNull()?.range?.last?.let { it >= negationAt } == true
    return when {
        positive && difficult -> LiveBackchannelContent.LISTENING
        positive && !SENSITIVE.containsMatchIn(content) -> LiveBackchannelContent.POSITIVE
        difficult -> LiveBackchannelContent.DIFFICULT
        EXPLANATION.containsMatchIn(clause) -> LiveBackchannelContent.EXPLANATION
        else -> LiveBackchannelContent.LISTENING
    }
}

private val CLAUSE_BOUNDARY = Regex("[。!！?？、,;；\\n]+")
private val CONDITIONAL = Regex("もし|仮に|かもしれ|なら|たら(?!しい)")
private val NON_NARRATIVE = Regex("[?？]|(?:です|ます|でしょう|でした|ました)か(?:[。!！\\s]|$)|かな(?:[。!！\\s]|$)|教えて|調べて|探して|翻訳|引用|例文")
private val REQUEST_END = Regex("(?:待って|止めて|やめて|つけて|点けて|消して|切って|変えて|上げて|下げて|開いて|閉じて|見せて|取って|送って|言って|読んで|聞いて|して)(?:ください|下さい|お願いします)?[。!！\\s]*$|(?:ください|下さい|お願いします|お願い)[。!！\\s]*$")
private val UNCERTAIN = Regex("(?:けど|けれど|けれども|でも|それで|つまり|例えば|えーと|えっと)[。!！\\s]*$|わけ(?:では|じゃ)?ない|とは思(?:わない|いません)|というほど|(?:じゃ|では)(?:ない|なかった|ありません)|(?:嬉し|うれし|楽し|たのし|つら|辛|悲し|かなし)く(?:は|も)?(?:ない|なかった|なく|ありません)|(?:失敗して|困って|悩んで|落ち込んで|疲れて|安心して|喜んで)(?:いない|いません|いなかった)")
private val REPORTED = Regex("と言って|って言|という話|だそう|らしい|ニュース|記事|ドラマ|映画|歌詞|小説")
private val NEGATION = Regex("なかった|ない|なく|ません|ありません")
private val POSITIVE = Regex("(?:嬉|うれ)し(?:い|かった|くて)|楽し(?:い|かった|くて)|たのし(?:い|かった|くて)|安心(?:した|しました|できた)|ほっと(?:した|しました)|助か(?:った|りました)|合格(?:した|しました|できた)|受か(?:った|りました)")
private val DIFFICULT = Regex("(?:つら|辛|悲し|かなし|痛)(?:い|かった)|悩んで|困(?:った|っています|っていて|ってる)|疲れ(?:た|ました|ていて|ている|ています)|失敗(?:した|しました|して)|落ち込んで|うまくいか(?:ない|なかった|なく|ず)|大変(?:だった|でした|です|で)|不安(?:です|だ|で)")
private val EXPLANATION = Regex("つまり|例えば|という仕組み|理由は|だから|ということ|そのため")
private val SENSITIVE = Regex("事故|けが|怪我|病気|亡く|暴力|盗|殴|殺|いじめ|虐待|自殺|詐欺")
