package io.github.ninbyo02.lami.sesame

import java.text.Normalizer
import java.util.Locale

internal enum class SesameChatRequest { OPEN, STATUS, LOCK, UNLOCK }

internal data class SesameChatEntry(val request: SesameChatRequest, val targetName: String?)

internal fun sesameChatEntry(text: String): SesameChatEntry? {
    val request = sesameChatRequest(text) ?: return null
    val targetName = if (normalizeSesameChatText(text).startsWith("玄関")) "玄関" else null
    return SesameChatEntry(request, targetName)
}

/**
 * A small explicit command grammar. Quoted, conditional, negative, scheduled, or compound
 * requests remain ordinary chat. Even a matched command only opens a native confirmation.
 */
internal fun sesameChatRequest(text: String): SesameChatRequest? {
    if (text.length > 160 || text.any { it in "「」『』\"'\n\r" }) return null
    val normalized = normalizeSesameChatText(text)
    if (normalized.isBlank()) return null
    if (normalized in setOf("セサミ", "sesame", "セサミ設定", "sesame設定",
            "セサミの設定", "セサミの設定を開いて", "セサミの設定を開いてください",
            "セサミの画面を開いて", "鍵の画面を開いて", "玄関の鍵の画面を開いて")) {
        return SesameChatRequest.OPEN
    }
    val target = "(?:玄関の鍵|玄関のセサミ|玄関|セサミ|sesame|鍵)"
    val requestEnding = "(?:て|てください|て下さい|てもらえる|てくれる|てくれるかな|てくれますか)"
    if (Regex("^" + target + "(?:を)?" +
            "(?:施錠し" + requestEnding + "|閉め" + requestEnding + "|かけ" + requestEnding + ")$").matches(normalized)) {
        return SesameChatRequest.LOCK
    }
    if (Regex("^" + target + "(?:を)?" +
            "(?:解錠し" + requestEnding + "|開け" + requestEnding + ")$").matches(normalized)) {
        return SesameChatRequest.UNLOCK
    }
    if (Regex("^" + target + "(?:の|は|が)?" +
            "(?:状態|施錠状態|電池|電池残量|バッテリー|バッテリー残量)" +
            "(?:は|を(?:確認して|確認してください|確認して下さい|教えて|教えてください|教えて下さい))?$").matches(normalized) ||
        Regex("^" + target + "(?:は|が)?(?:閉まってる|閉まっている|閉まっていますか|閉まってるかな|閉まっているかな|閉まってるか確認して|閉めたっけ|かかってる|かかっている|施錠されてる|施錠されている|施錠されていますか|開いてる|開いていますか)$").matches(normalized)) {
        return SesameChatRequest.STATUS
    }
    return null
}

private fun normalizeSesameChatText(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT)
        .replace(Regex("\\s+"), "")
        .replace(Regex("^(?:ラミィ|ラミー|らみぃ|lami)[、,]?"), "")
        .trimEnd('。', '！', '!', '？', '?')
