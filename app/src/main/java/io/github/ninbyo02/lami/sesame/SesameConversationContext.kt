package io.github.ninbyo02.lami.sesame

internal data class SesameConversationScope(val chatId: String, val sessionId: String)

/**
 * One short-lived, in-memory question. No history search, persisted approval, or target
 * substitution is permitted. The caller must discard this object with its chat session.
 */
internal class SesameConversationContext(
    private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val lifetimeMs: Long = 60_000L,
) {
    private data class Pending(
        val intent: SesameConversationIntent,
        val scope: SesameConversationScope,
        val target: SesameConversationTarget,
        val createdAtMs: Long,
        val expiresAtMs: Long,
    )

    private var pending: Pending? = null

    @Synchronized
    fun remember(
        intent: SesameConversationIntent,
        scope: SesameConversationScope,
        target: SesameConversationTarget?,
    ): Boolean {
        val previous = pending
        pending = null
        if (intent.kind != SesameConversationIntentKind.CLARIFY || target == null ||
            target.name.isBlank() || registeredSesameName(intent.targetName, target) != target.name ||
            scope.chatId.isBlank() || scope.sessionId.isBlank() || lifetimeMs <= 0L
        ) return false
        val now = monotonicMs()
        val normalizedIntent = intent.copy(targetName = target.name, confirmedInConversation = false)
        if (previous != null && previous.intent == normalizedIntent &&
            previous.scope == scope && previous.target == target
        ) {
            if (now < previous.createdAtMs || now >= previous.expiresAtMs) return false
            pending = previous
            return true
        }
        val duration = lifetimeMs.coerceAtMost(60_000L)
        if (now > Long.MAX_VALUE - duration) return false
        pending = Pending(normalizedIntent, scope, target.frozen(), now, now + duration)
        return true
    }

    @Synchronized
    fun resolve(
        latestUserText: String,
        scope: SesameConversationScope,
        target: SesameConversationTarget?,
    ): SesameConversationIntent? {
        val current = pending ?: return null
        val now = monotonicMs()
        if (scope != current.scope || target != current.target ||
            now < current.createdAtMs || now >= current.expiresAtMs
        ) {
            pending = null
            return null
        }
        val safe = safeSesameUtterance(latestUserText)
        if (safe == null || isSesameCancellationReply(safe)) {
            pending = null
            return null
        }
        val reply = stripSesameDiscoursePrefixes(safe).ifBlank { safe }
        val yes = reply in setOf(
            "はい", "うん", "ええ", "お願い", "お願いします", "それ", "それで",
            "それでお願い", "それでお願いします", "そうして", "そうしてください", "実行して",
        )
        val choice = when (reply) {
            "閉める方", "閉めるほう", "閉めて", "施錠", "施錠して", "かける方", "かけるほう", "かけて", "ロック" ->
                SesameChatRequest.LOCK
            "開ける方", "開けるほう", "開けて", "解錠", "解錠して", "開錠", "あけて" ->
                SesameChatRequest.UNLOCK
            "状態", "状態確認", "状態を確認", "状態を教えて", "確認する方", "確認するほう" ->
                SesameChatRequest.STATUS
            "画面", "設定", "操作画面" -> SesameChatRequest.OPEN
            else -> null
        }
        val fixed = current.intent.clarificationRequest
        if (yes && fixed == null) return current.intent // Keep the original deadline.
        if (yes && fixed != null) {
            pending = null
            return SesameConversationIntent(
                fixed.toConversationKind(),
                targetName = current.target.name,
                evidence = latestUserText,
                forceConfirmation = false,
                confirmedInConversation = true,
            )
        }
        if (choice != null) {
            pending = null
            if (fixed != null && fixed != choice) {
                // This is a correction, not authorization of the former proposal.
                return sesameClarification(
                    current.target.name, choice, latestUserText,
                    forceConfirmation = current.intent.forceConfirmation,
                )
            }
            return SesameConversationIntent(
                choice.toConversationKind(),
                targetName = current.target.name,
                evidence = latestUserText,
                forceConfirmation = if (fixed != null) false else current.intent.forceConfirmation,
                confirmedInConversation = fixed != null,
            )
        }
        // A new full utterance is parsed afresh by the caller, never as an answer to this one.
        pending = null
        return null
    }

    @Synchronized
    fun clear() {
        pending = null
    }
}

private fun isSesameCancellationReply(value: String): Boolean =
    value in setOf(
        "いいえ", "いや", "いやです", "やっぱりいい", "やっぱりやめる", "結構", "大丈夫",
        "しなくていい", "やめて", "待って", "ちょっと待って", "待て", "まだ", "ストップ",
        "違う", "ちがう", "それは違う", "いい", "不要",
    ) || Regex("^(?:いいえ|いや|違う|ちがう|待って|ストップ|やめて|キャンセル|中止|取消)")
        .containsMatchIn(value)
