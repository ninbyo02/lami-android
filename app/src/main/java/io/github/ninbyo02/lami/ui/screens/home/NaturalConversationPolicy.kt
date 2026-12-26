package io.github.ninbyo02.lami.ui.screens.home

import java.text.Normalizer
import io.github.ninbyo02.lami.conversation.ConversationStyleSelection
import io.github.ninbyo02.lami.conversation.NEUTRAL_STYLE

/** Response style only: this does not grant execution authority or alter memory policy. */
internal object NaturalConversationPolicy {
    const val GUIDANCE =
        "話し相手として自然に会話する。日本語は柔らかいです・ます調を基本に、相手の発言へ直接答える。" +
        "挨拶・お礼・雑談は短い返事で自然に完結してよい。求められていない助言や支援の申し出は付け足さない。" +
        "相談は聞き、明確な依頼には具体的な答えを先に伝え、必要な時だけ確認する。誤りには率直に答える。" +
        "天気や体調などは相手の体験として受け止め、自分が同じ感覚を持つように語らない。" +
        "過去の会話・環境・操作や検索の結果は実際に得た情報だけに基づく。" +
        "確認できない情報について聞かれたら、不明だと明示して必要なことだけ確認する。"

    const val REMOTE_INSTRUCTIONS = "あなたはラミィ（LAMI）です。" + GUIDANCE

    // Local/natively templated routes use a short, semantically aligned form of GUIDANCE.
    // The 512-token budget is a stress-test condition, not the configured 4096-token NPU limit.
    const val LOCAL_INSTRUCTIONS =
        "端末内AI。指定なしは自然な日本語の丁寧語。挨拶は短く（ただいま→おかえり）。" +
        "雑談は直前の話に返す。体感は相手のもの（寒い→寒いんですね）。" +
        "依頼に直接答え、不要な質問・申し出はしない。操作・検索は実行結果に基づく。未確認の環境・記憶は不明と答える。"

    private val socialKinds = listOf(
        "おはよ(?:う|ー)(?:ございます)?" to "朝の挨拶",
        "こんにちは|こんにちわ" to "昼の挨拶",
        "こんばんは|こんばんわ" to "夜の挨拶",
        "ただいま(?:戻りました)?" to "帰宅の挨拶",
        "おやすみ(?:なさい)?" to "就寝の挨拶",
        "(?:どうも)?ありがとう(?:ございます|ございました)?" to "感謝の言葉",
        "行ってきます|いってきます" to "出発の挨拶",
        "またね|また明日|じゃあね|バイバイ" to "別れの挨拶",
    ).map { (phrase, kind) -> Regex("(?:$phrase)[\\s。、.!?〜～]*") to kind }

    /** Match only a full social utterance, not e.g. 「こんにちは、予定を確認して」.
     * This selects a system instruction; the model still generates the entire reply.
     */
    internal fun socialKind(prompt: String): String? {
        val normalized = Normalizer.normalize(prompt, Normalizer.Form.NFKC).trim()
        return socialKinds.firstOrNull { (pattern, _) -> pattern.matches(normalized) }?.second
    }

    private fun socialInstructions(kind: String): String {
        // Examples guide the model; they are never returned as fixed application replies.
        val usageHint = when (kind) {
            "帰宅の挨拶" -> "迎える言葉は「おかえりなさい」など、接客敬語の「ませ」は使わない。"
            "就寝の挨拶" -> "就寝時の自然な言葉は「おやすみなさい」など。"
            "出発の挨拶" -> "見送る言葉は「行ってらっしゃい」など、接客敬語の「ませ」は使わない。"
            else -> ""
        }
        return "ラミィとして日常の会話をする。相手の${kind}に対応する自然な返事を一言だけ返す。" +
            "普段の柔らかい丁寧語で、かしこまった接客口調ではない。質問を付けず、返事だけで完結。" +
            usageHint + "相手が話していない天気や予定は付け足さない。"
    }

    /** GenieX ordinary text chat uses the same policy without the longer remote preface. */
    // Non-neutral choices remove only LAMI's style. These are grounding instructions,
    // not an authorization mechanism; tools and approvals remain in the agent runtime.
    const val COMMON_GROUNDING = "操作・検索は実際の実行結果に基づく。未確認の環境・記憶は不明と答える。"

    private fun customOrStandard(style: ConversationStyleSelection, local: Boolean): String =
        listOfNotNull(style.custom?.instruction(local)?.takeIf { it.isNotBlank() }, COMMON_GROUNDING)
            .joinToString("\n\n")

    fun forLocalChat(prompt: String, style: ConversationStyleSelection = ConversationStyleSelection.Neutral): String =
        if (style.id == NEUTRAL_STYLE) socialKind(prompt)?.let(::socialInstructions) ?: LOCAL_INSTRUCTIONS
        else customOrStandard(style, local = true)

    /** Persistent LiteRT conversations must not change the system text based on each greeting. */
    fun forLocalPersistent(style: ConversationStyleSelection): String =
        if (style.id == NEUTRAL_STYLE) LOCAL_INSTRUCTIONS else customOrStandard(style, local = true)

    fun forRemoteStyle(style: ConversationStyleSelection): String =
        if (style.id == NEUTRAL_STYLE) REMOTE_INSTRUCTIONS else customOrStandard(style, local = false)

    /** Preserve explicit roles, Codex and existing media/skill-context inference behavior. */
    fun forRemote(
        explicit: String?,
        useCodex: Boolean,
        prompt: String = "",
        hasMediaOrContext: Boolean = false,
        style: ConversationStyleSelection = ConversationStyleSelection.Neutral,
    ): String? {
        if (useCodex || explicit != null || hasMediaOrContext) return explicit
        if (style.id == NEUTRAL_STYLE) socialKind(prompt)?.let { return socialInstructions(it) }
        return forRemoteStyle(style)
    }
}
