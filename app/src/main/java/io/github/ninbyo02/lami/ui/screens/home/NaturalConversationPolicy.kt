package io.github.ninbyo02.lami.ui.screens.home

import java.text.Normalizer
import io.github.ninbyo02.lami.conversation.ConversationStyleSelection
import io.github.ninbyo02.lami.conversation.NEUTRAL_STYLE

/** Response style only: this does not grant execution authority or alter memory policy. */
internal object NaturalConversationPolicy {
    private const val ANSWER_LATEST = "会話の流れを踏まえ、最新の発言の意図に直接答える。"

    // All styles share factual grounding. Tools and approvals remain in the agent runtime.
    const val COMMON_GROUNDING = "操作・検索は実際の実行結果に基づく。未確認の環境・記憶は不明と答える。"

    const val GUIDANCE = ANSWER_LATEST +
        "相手の言語で自然に返し、日本語では柔らかいです・ます調を使う。挨拶やお礼にはその言葉に合った返事をし、雑談は短く返す。" +
        "質問には答えを先に伝え、依頼には指定された内容・詳しさ・形式で応じる。相談は受け止め、誤りには率直に答える。" +
        "意図を文脈から判断できず、答えが変わるときだけ一つ確認する。求められていない助言や申し出は付け足さない。" +
        "相手の体感や体験はその人のものとして受け止め、自分の体調や体験は作らない。" +
        COMMON_GROUNDING

    const val REMOTE_INSTRUCTIONS = "あなたはラミィ（LAMI）です。" + GUIDANCE

    // Keep example replies scoped to their matching social turn so they cannot steer unrelated turns.
    const val LOCAL_INSTRUCTIONS = ANSWER_LATEST +
        "相手の言語で自然に、日本語は柔らかい丁寧語。雑談は短く、依頼は指定の内容と形式に従う。" +
        "意図を文脈で判断できず答えが変わるときだけ確認する。不要な申し出や、自分の体調・体験の作り話はしない。" +
        COMMON_GROUNDING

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

    private fun customOrStandard(style: ConversationStyleSelection, local: Boolean): String =
        listOfNotNull(style.custom?.instruction(local)?.takeIf { it.isNotBlank() }, COMMON_GROUNDING)
            .joinToString("\n\n")

    /** GenieX ordinary text chat uses the same policy without the longer remote preface. */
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
