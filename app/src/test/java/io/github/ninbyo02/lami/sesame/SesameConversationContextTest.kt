package io.github.ninbyo02.lami.sesame

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SesameConversationContextTest {
    private var time = 1_000L
    private val target = SesameConversationTarget("玄関", setOf("入り口"), "revision-1")
    private val scope = SesameConversationScope("chat-1", "voice-session-1")
    private fun context() = SesameConversationContext(monotonicMs = { time })
    private fun question(action: SesameChatRequest? = SesameChatRequest.UNLOCK) =
        sesameClarification("玄関", action)

    @Test fun fixedTargetAndActionCanBeConfirmedExactlyOnce() {
        listOf("はい", "お願い", "お願いします", "それ", "それでお願い", "うん").forEach { reply ->
            val context = context()
            assertTrue(context.remember(question(), scope, target))
            val entry = context.resolve(reply, scope, target)?.toChatEntry()
            assertEquals(reply, SesameChatEntry(SesameChatRequest.UNLOCK, "玄関", confirmedInConversation = true), entry)
            assertNull(context.resolve(reply, scope, target))
        }
    }

    @Test fun choiceOfActionDoesNotBecomeConfirmationOfAnUnaskedQuestion() {
        val context = context()
        assertTrue(context.remember(question(null), scope, target))
        val stillUnclear = context.resolve("それ", scope, target)
        assertEquals(SesameConversationIntentKind.CLARIFY, stillUnclear?.kind)
        assertNull(stillUnclear?.clarificationRequest)
        val entry = context.resolve("閉める方", scope, target)?.toChatEntry()
        assertEquals(SesameChatEntry(SesameChatRequest.LOCK, "玄関"), entry)
        assertFalse(entry!!.confirmedInConversation)
    }

    @Test fun fixedLockQuestionHasAlreadyReceivedTheExplicitConfirmation() {
        val context = context()
        assertTrue(context.remember(question(SesameChatRequest.LOCK), scope, target))
        val entry = context.resolve("お願いします", scope, target)?.toChatEntry()
        assertEquals(SesameChatRequest.LOCK, entry?.request)
        assertTrue(entry!!.confirmedInConversation)
    }

    @Test fun modelProposalHasNoApprovalUntilANewUserAnswer() {
        val context = context()
        val proposal = question(SesameChatRequest.LOCK).copy(forceConfirmation = true)
        assertFalse(proposal.confirmedInConversation)
        assertTrue(context.remember(proposal, scope, target))
        val entry = context.resolve("はい", scope, target)?.toChatEntry()
        assertTrue(entry!!.confirmedInConversation)
        assertFalse(entry.forceConfirmation)
    }

    @Test fun explicitChoiceOfAnAlreadyFixedActionAvoidsASecondLockConfirmation() {
        val context = context()
        context.remember(question(SesameChatRequest.LOCK).copy(forceConfirmation = true), scope, target)
        val entry = context.resolve("閉める方", scope, target)?.toChatEntry()
        assertEquals(SesameChatRequest.LOCK, entry?.request)
        assertTrue(entry!!.confirmedInConversation)
        assertFalse(entry.forceConfirmation)
    }

    @Test fun selectingAnUnspecifiedActionStillKeepsTheRequiredConfirmation() {
        val context = context()
        context.remember(question(null).copy(forceConfirmation = true), scope, target)
        val entry = context.resolve("閉める方", scope, target)?.toChatEntry()
        assertFalse(entry!!.confirmedInConversation)
        assertTrue(entry.forceConfirmation)
    }

    @Test fun cancellationOrNegativeReplyCannotFallThroughToTheOldAction() {
        listOf(
            "やめて", "キャンセル", "ストップ", "いいえ", "いや", "待って",
            "開けないで", "閉めないで", "しなくていい", "それは違う",
            "やっぱりやめて", "いいえ、お願いしない", "やめて、お願い",
        ).forEach { reply ->
            val context = context()
            assertTrue(context.remember(question(), scope, target))
            assertNull(reply, context.resolve(reply, scope, target))
            assertNull(reply, context.resolve("はい", scope, target))
        }
    }

    @Test fun actionCorrectionDoesNotAuthorizeTheFormerProposal() {
        val context = context()
        context.remember(question(SesameChatRequest.UNLOCK), scope, target)
        val corrected = context.resolve("閉める方", scope, target)
        assertEquals(SesameConversationIntentKind.CLARIFY, corrected?.kind)
        assertEquals(SesameChatRequest.LOCK, corrected?.clarificationRequest)
        assertFalse(corrected!!.confirmedInConversation)
        assertNull(context.resolve("はい", scope, target))
        assertTrue(context.remember(corrected, scope, target))
        assertEquals(SesameChatRequest.LOCK, context.resolve("はい", scope, target)?.toChatEntry()?.request)
    }

    @Test fun newTargetOrFullUtteranceIsNeverTreatedAsTheOldYes() {
        listOf(
            "物置の鍵を開けて",
            "入り口じゃなく物置をお願い",
            "玄関の鍵を閉めて",
            "明日の天気を教えて",
        ).forEach { reply ->
            val context = context()
            context.remember(question(), scope, target)
            assertNull(reply, context.resolve(reply, scope, target))
            assertNull(reply, context.resolve("それ", scope, target))
        }
    }

    @Test fun aDifferentTargetCannotBeRememberedOrConfirmed() {
        val context = context()
        assertFalse(context.remember(sesameClarification("物置", SesameChatRequest.UNLOCK), scope, target))
        assertNull(context.resolve("はい", scope, target))
        assertFalse(context.remember(sesameClarification(null, SesameChatRequest.UNLOCK), scope, target))
    }

    @Test fun expiryIsMonotonicAndVagueRepliesDoNotExtendIt() {
        val context = context()
        context.remember(question(null), scope, target)
        time += 59_999
        val repeated = context.resolve("お願い", scope, target)
        assertEquals(SesameConversationIntentKind.CLARIFY, repeated?.kind)
        assertTrue(context.remember(repeated!!, scope, target))
        time += 1
        assertNull(context.resolve("閉める方", scope, target))
        assertNull(context.resolve("はい", scope, target))
    }

    @Test fun clockRollbackInvalidatesThePendingQuestion() {
        val context = context()
        context.remember(question(), scope, target)
        time--
        assertNull(context.resolve("はい", scope, target))
    }

    @Test fun chatSessionOrRegistrationChangesInvalidateThePendingQuestion() {
        val changes = listOf(
            scope.copy(chatId = "chat-2") to target,
            scope.copy(sessionId = "voice-session-2") to target,
            scope to target.copy(revision = "revision-2"),
            scope to target.copy(name = "物置"),
            scope to target.copy(aliases = setOf("玄関口")),
        )
        changes.forEach { (newScope, newTarget) ->
            val context = context()
            context.remember(question(), scope, target)
            assertNull(context.resolve("はい", newScope, newTarget))
            assertNull(context.resolve("はい", scope, target))
        }
        val context = context()
        context.remember(question(), scope, target)
        assertNull(context.resolve("はい", scope, null))
    }

    @Test fun aliasesAreSnapshottedInsteadOfRetainingAMutableApprovalTarget() {
        val aliases = mutableSetOf("入り口")
        val mutableTarget = target.copy(aliases = aliases)
        val context = context()
        context.remember(question(), scope, mutableTarget)
        aliases.add("物置")
        assertNull(context.resolve("はい", scope, mutableTarget))
    }

    @Test fun clearAndInvalidRememberCannotLeaveAnOldApprovalBehind() {
        val context = context()
        context.remember(question(), scope, target)
        context.clear()
        assertNull(context.resolve("はい", scope, target))
        context.remember(question(), scope, target)
        assertFalse(context.remember(unknownSesameIntent(), scope, target))
        assertNull(context.resolve("はい", scope, target))
    }
}
