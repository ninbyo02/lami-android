package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.*
import org.junit.Test

class SesameConversationDeliveryGuardTest {
    @Test fun revisedFinalAsrCannotExecuteTheSameTurnTwice() {
        val guard = SesameConversationDeliveryGuard(clock = { 1_000L })
        val turn = SesameUserTurn(7, 30L, "final-12")
        assertTrue(guard.accept(turn, "玄関を閉めて", foreground = true, voice = true))
        assertFalse(guard.accept(turn, "玄関の鍵を閉めてください", foreground = true, voice = true))
        assertTrue(guard.accept(turn.copy(turnId = "final-13"), "玄関を閉めて", true, true))
        assertTrue(guard.accept(turn.copy(sessionId = 31L), "玄関を閉めて", true, true))
    }

    @Test fun duplicateResultIsSuppressedByEitherRequestOrOperationReceipt() {
        val guard = SesameConversationDeliveryGuard(clock = { 1_000L })
        assertTrue(guard.complete("request-1", "operation-1"))
        assertFalse(guard.complete("request-1", "operation-2"))
        assertFalse(guard.complete("request-2", "operation-1"))
        assertTrue(guard.complete("request-2", "operation-2"))
        assertFalse(guard.complete("", "operation-3"))
    }

    @Test fun backgroundRecognitionCannotConsumeAnActionReceipt() {
        val guard = SesameConversationDeliveryGuard(clock = { 1_000L })
        val turn = SesameUserTurn(7, 30L, "final-12")
        assertFalse(guard.accept(turn, "玄関を閉めて", foreground = false, voice = true))
        assertTrue(guard.accept(turn, "玄関を閉めて", foreground = true, voice = true))
        assertFalse(guard.accept(turn.copy(turnId = ""), "玄関を閉めて", true, true))
        assertFalse(guard.accept(turn.copy(turnId = "empty"), " ", true, true))
    }

    @Test fun ownSpeechIsRejectedForVoiceButNotForTypedInput() {
        var now = 1_000L
        val guard = SesameConversationDeliveryGuard(clock = { now })
        guard.noteSpeech("「玄関」の鍵を施錠しますか。")
        assertTrue(guard.isRecentSpeech("玄関の鍵を施錠しますか"))
        assertFalse(guard.accept(SesameUserTurn(1, 2L, "echo"), "玄関の鍵を施錠しますか", true, true))
        assertTrue(guard.accept(SesameUserTurn(1, null, "typed"), "玄関の鍵を施錠しますか", true, false))
        assertFalse(guard.isRecentSpeech("はい"))
        now += 15_001L
        assertFalse(guard.isRecentSpeech("玄関の鍵を施錠しますか"))
        assertTrue(guard.accept(SesameUserTurn(1, 2L, "real-next"), "玄関の鍵を施錠しますか", true, true))
    }

    @Test fun substantialPlaybackFragmentIsRejectedButAnUnrelatedCommandIsNot() {
        val guard = SesameConversationDeliveryGuard(clock = { 1_000L })
        guard.noteSpeech("玄関の鍵の状態を確認できませんでした。状態を再確認してください。")
        assertTrue(guard.isRecentSpeech("鍵の状態を確認できませんでした"))
        assertFalse(guard.isRecentSpeech("玄関を閉めて"))
    }

    @Test fun lateReplyCanOnlyResumeItsOriginalForegroundConversation() {
        assertTrue(sesameConversationMayDeliver(1, 10L, 1, 10L, true))
        assertFalse(sesameConversationMayDeliver(1, 10L, 2, 10L, true))
        assertFalse(sesameConversationMayDeliver(1, 10L, 1, 11L, true))
        assertFalse(sesameConversationMayDeliver(1, 10L, 1, null, true))
        assertFalse(sesameConversationMayDeliver(1, 10L, 1, 10L, false))
        assertTrue(sesameConversationMayDeliver(1, null, 1, null, true))
    }

    @Test fun modelCandidateExpiresAndCannotCrossAChatOrSession() {
        assertTrue(sesameConversationMayClassify(1, 10L, 1, 10L, true, 1_000L, 61_000L))
        assertFalse(sesameConversationMayClassify(1, 10L, 1, 10L, true, 1_000L, 61_001L))
        assertFalse(sesameConversationMayClassify(1, 10L, 1, 10L, true, 1_000L, 999L))
        assertFalse(sesameConversationMayClassify(1, 10L, 2, 10L, true, 1_000L, 2_000L))
        assertFalse(sesameConversationMayClassify(1, 10L, 1, 11L, true, 1_000L, 2_000L))
        assertFalse(sesameConversationMayClassify(1, 10L, 1, 10L, false, 1_000L, 2_000L))
    }

    private fun offer(
        intent: LiveSpeechIntent = LiveSpeechIntent.REQUEST,
        addressed: Boolean = true,
        requireAddress: Boolean = true,
        pending: Boolean = false,
        needsAddress: Boolean = false,
        continued: Boolean = false,
        suspended: Boolean = false,
    ) = shouldOfferSesameFinalSpeech(intent, addressed, requireAddress, pending, needsAddress, continued, suspended)

    @Test fun finalSpeechKeepsWakeWordAndSpeakerGuards() {
        assertTrue(offer())
        assertFalse(offer(addressed = false))
        assertTrue(offer(addressed = false, requireAddress = false))
        assertFalse(offer(needsAddress = true))
        assertFalse(offer(continued = true))
        assertFalse(offer(suspended = true))
    }

    @Test fun pendingClarificationPreservesWakeWordAndVerifiedFollowUpRequirements() {
        // With the ordinary requireAddress setting, bare agreement is not a user request.
        val naked = LiveConversationTurnTakingPolicy().decide("はい", final = true, requireAddress = true)
        assertEquals(LiveSpeechIntent.IGNORE, naked.intent)
        assertFalse(offer(naked.intent, addressed = false, pending = true))
        assertFalse(offer(addressed = false, pending = true))
        assertFalse(offer(LiveSpeechIntent.BACKCHANNEL, addressed = false, pending = true))
        // The caller marks only an explicit address or a verified FOLLOW_UP as addressed.
        assertTrue(offer(addressed = true, pending = true))
        assertTrue(offer(addressed = false, requireAddress = false, pending = true))
        assertTrue(offer(LiveSpeechIntent.BACKCHANNEL, addressed = false, requireAddress = false, pending = true))
        assertFalse(offer(LiveSpeechIntent.BACKCHANNEL, pending = false))
        assertFalse(offer(LiveSpeechIntent.IGNORE, pending = true))
        assertFalse(offer(LiveSpeechIntent.STOP, pending = true))
        assertFalse(offer(addressed = true, pending = true, needsAddress = true))
        assertFalse(offer(addressed = true, pending = true, suspended = true))
    }
}
