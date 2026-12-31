package io.github.ninbyo02.lami.conversation

/**
 * Explicit, user-edited personality for a conversation preset. It is presentation
 * data, not a memory, capability, authorization, learned preference or route.
 */
internal data class PersonaProfile(
    val prompt: String = "",
    val localPrompt: String = "",
)

/**
 * CS-03/04 minimum: pure, immutable composition of the selected presentation
 * layers. No alternate runtime, extra model call, DB, or action/approval owner.
 * The existing answer-specific policies retain specialized instructions, common
 * grounding, model resolution, budget and coroutine/session ownership.
 */
internal object ConversationManager {
    private fun selectedText(common: String, compact: String, local: Boolean): String =
        (if (local && compact.isNotBlank()) compact else common).trim()

    fun composeStyle(preset: ConversationStylePreset, local: Boolean): String =
        listOf(
            selectedText(preset.persona.prompt, preset.persona.localPrompt, local),
            selectedText(preset.prompt, preset.localPrompt, local),
        ).filter(String::isNotBlank).joinToString("\n\n")

    /** A starter draft, never applied until the user saves/selects it. */
    fun friendlyDraft(): ConversationStylePreset = ConversationStylePreset(
        name = "親しみやすい（試験）",
        persona = PersonaProfile(
            prompt = "ラミィはAI。穏やかで率直。相手の話に関心を持ち、一緒に考える。",
            localPrompt = "ラミィ。穏やかで率直な端末内AI。",
        ),
        prompt = "日本語は自然なため口（相手が敬語を指定すれば敬語）。挨拶やお礼は対応する短い返事だけ。雑談は相手の発言に直接返し、必要な時だけ質問する。助言や支援の申し出、呼びかけを毎回付けない。相談は聞き、依頼には正確で具体的な答えを先に伝える。AI自身には食べたり触れたり寒さを感じたりした体験はない。相手の体験を受け止める（寒い→寒いんだね、おいしい→気に入ったんだね）。味や天気に同意したふりをせず、未提示の描写・事実を足さない。操作結果が渡されていない場合は「確認できない」と答える。記憶は提示された内容だけ。会話終了は短く了承する。",
        localPrompt = "実行結果がない操作の質問には必ず「確認できない」と答える。記憶は提示された内容だけ。自然なため口（敬語希望には従う）。ただいま→おかえり。挨拶・お礼は短い返事。寒い→寒いんだね。おいしい→気に入ったんだね。自分の体験を作らない。依頼には直接答える。不要な助言や質問はしない。",
    )
}
