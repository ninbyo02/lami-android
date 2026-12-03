package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.*
import org.junit.Test

class NpuRealtimeSpeechOwnerTest {
    private val id = NpuRealtimeSpeechIdentity(101, 7, 19)
    private val first = "動きやすい服装を選んでから出かけましょう。"

    @Test fun fastVoiceEmitsTheGreetingBeforeTheFollowingSentenceArrives() {
        val full = "こんにちは。何かお手伝いできることはありますか？"
        for (partition in listOf(1, 2, 3, 7, full.length)) {
            val owner = NpuRealtimeSpeechOwner(id, shortPhrases = true)
            val chunks = mutableListOf<String>()
            var partial = ""
            for (delta in full.chunked(partition)) {
                partial += delta
                chunks += owner.append(partial, id).chunks
                if (partial == "こんにちは。") assertEquals(listOf("こんにちは。"), chunks)
            }
            chunks += owner.finish(full, id, true).chunks
            assertEquals("partition=$partition", full, chunks.joinToString(""))
            assertEquals("こんにちは。", chunks.first())
            assertTrue(owner.finished)
        }
    }

    @Test fun incrementalInputAndValidatedFinalTailAreOfferedExactlyOnce() {
        val owner = NpuRealtimeSpeechOwner(id)
        val full = first + "タオルも持参してください。最後の短い説明"
        val spoken = mutableListOf<String>()
        for (end in 1..full.length) spoken += owner.append(full.substring(0, end), id).chunks
        val last = owner.finish(full, id, finalValidated = true)
        spoken += last.chunks
        assertTrue(last.closeStream)
        assertFalse(last.stopPlayback)
        assertEquals(full, spoken.joinToString(""))
        assertEquals(full, owner.queuedPrefix)
        assertTrue(owner.finished)
        assertTrue(owner.finish(full, id, true).chunks.isEmpty())
        assertTrue(owner.append(full + "追加", id).chunks.isEmpty())
    }

    @Test fun unchangedFinalTextClosesWithoutReplayingAnyWholeResponse() {
        val owner = NpuRealtimeSpeechOwner(id)
        assertEquals(listOf(first), owner.append(first, id).chunks)
        val final = owner.finish(first, id, true)
        assertTrue(final.closeStream)
        assertTrue(final.chunks.isEmpty())
        assertFalse(final.stopPlayback)
    }

    @Test fun finalOnlyOutputUsesTheSameOwnerAndDoesNotNeedAPartialCallback() {
        val owner = NpuRealtimeSpeechOwner(id)
        val final = owner.finish("短い案内です。", id, true)
        assertEquals(listOf("短い案内です。"), final.chunks)
        assertTrue(final.closeStream)
        assertTrue(owner.finished)
    }

    @Test fun partialRevisionStopsAndForbidsWholeFallbackAfterQueuedSpeech() {
        val owner = NpuRealtimeSpeechOwner(id)
        owner.append(first, id)
        val changed = owner.append("まず、違う服装を選びましょう。", id)
        assertTrue(changed.stopPlayback)
        assertTrue(changed.closeStream)
        assertTrue(changed.suppressFallback)
        assertEquals("spoken_prefix_revised", changed.reason)
        assertTrue(owner.finish("まず、違う服装を選びましょう。", id, true).chunks.isEmpty())
    }

    @Test fun finalValidationFailureCannotAppendOrRepeatAnAlreadyQueuedPrefix() {
        val owner = NpuRealtimeSpeechOwner(id)
        owner.append(first, id)
        val failed = owner.finish(first + "未検証の内容です。", id, false)
        assertTrue(failed.chunks.isEmpty())
        assertTrue(failed.stopPlayback)
        assertTrue(failed.suppressFallback)
        assertTrue(owner.cancelled)
    }

    @Test fun failureBeforeAnyQueuedSpeechLeavesLegacyFallbackAvailable() {
        val owner = NpuRealtimeSpeechOwner(id)
        assertTrue(owner.append("まだ短い", id).chunks.isEmpty())
        val failed = owner.cancel("native_failure", id)
        assertFalse(failed.stopPlayback)
        assertFalse(failed.suppressFallback)
        assertFalse(failed.closeStream)
    }

    @Test fun cancellationAfterQueuedSpeechPreventsStaleCallbacksAndFallbackDuplicates() {
        val owner = NpuRealtimeSpeechOwner(id)
        owner.append(first, id)
        assertTrue(owner.cancel("user_stop", id).stopPlayback)
        assertTrue(owner.append(first + "後から届いた文。", id).chunks.isEmpty())
        assertTrue(owner.cancel("again", id).suppressFallback)
        assertFalse(owner.cancel("again", id).stopPlayback)
    }

    @Test fun staleGenerationCannotStopOrAppendIntoAnotherGeneration() {
        val owner = NpuRealtimeSpeechOwner(id)
        owner.append(first, id)
        for (different in listOf(id.copy(requestId = 102), id.copy(chatId = 8), id.copy(assistantId = 20))) {
            val current = NpuRealtimeSpeechOwner(id)
            current.append(first, id)
            val stale = current.append(first + "遅い更新", different)
            assertTrue(stale.chunks.isEmpty())
            assertFalse(stale.stopPlayback)
            assertFalse(stale.closeStream)
            assertTrue(stale.suppressFallback)
        }
    }

    @Test fun finalPrefixRevisionIsCancelledEvenWhenBothTextsAreIndividuallyValid() {
        val owner = NpuRealtimeSpeechOwner(id)
        owner.append(first, id)
        val final = owner.finish("違う案内になりました。", id, true)
        assertTrue(final.stopPlayback)
        assertTrue(final.chunks.isEmpty())
        assertTrue(final.suppressFallback)
        assertEquals("final_prefix_revised", final.reason)
    }

    @Test fun identicalCumulativeCallbacksAndLeadingWhitespaceDoNotDuplicateSpeech() {
        val owner = NpuRealtimeSpeechOwner(id)
        assertEquals(listOf(first), owner.append("\n  " + first, id).chunks)
        assertTrue(owner.append(first, id).chunks.isEmpty())
        assertTrue(owner.append("\n" + first, id).chunks.isEmpty())
        assertTrue(owner.finish(first, id, true).chunks.isEmpty())
    }

    @Test fun onlyExplicitRealtimeVoiceAndEligibleProductPhaseCanClaimOwnership() {
        fun eligible(
            voice: Boolean = true, normal: Boolean = true, tts: Boolean = true,
            product: Boolean = true, model: Boolean = true, phase: Boolean = true,
            developer: Boolean = false, killSwitch: Boolean = false,
        ) = canOwnQwenRealtimeNpuSpeech(voice, normal, tts, product, model, phase, developer, killSwitch)
        assertTrue(eligible())
        assertFalse(eligible(voice = false))
        assertFalse(eligible(normal = false))
        assertFalse(eligible(tts = false))
        assertFalse(eligible(product = false))
        assertFalse(eligible(model = false))
        assertFalse(eligible(phase = false))
        assertFalse(eligible(developer = true))
        assertFalse(eligible(killSwitch = true))
    }
    @Test fun finishAfterCancellationRetainsFallbackSuppression() {
        val owner = NpuRealtimeSpeechOwner(id)
        owner.append(first, id)
        owner.cancel("failure", id)
        val final = owner.finish(first + "最後の説明", id, true)
        assertTrue(final.suppressFallback)
        assertTrue(final.chunks.isEmpty())
        assertFalse(final.stopPlayback)
        assertTrue(owner.append(first, id).suppressFallback)
    }

    @Test fun explicitFailureAfterFinalQueueClosureCannotReplayWholeFallback() {
        val owner = NpuRealtimeSpeechOwner(id)
        owner.finish(first, id, true)
        val failed = owner.cancel("late_delivery_failure", id)
        assertTrue(failed.suppressFallback)
        assertTrue(failed.stopPlayback)
        assertTrue(owner.cancelled)
        assertFalse(owner.finished)
    }

    @Test fun productionPhaseEligibilityCoversAutomaticDefaultWithoutChangingPreferences() {
        assertTrue(qwenRealtimeNpuProductionPhaseEligible(true, "8", true, false, false))
        assertTrue(qwenRealtimeNpuProductionPhaseEligible(false, "1", false, true, false))
        assertFalse(qwenRealtimeNpuProductionPhaseEligible(false, "1", false, false, false))
        assertFalse(qwenRealtimeNpuProductionPhaseEligible(false, "1", false, true, true))
        assertFalse(qwenRealtimeNpuProductionPhaseEligible(true, "5", true, false, false))
        assertFalse(qwenRealtimeNpuProductionPhaseEligible(false, "8", true, true, false))
    }

    @Test fun validatedFallbackHandoffRequiresNoPriorSpeechAndTheSameGeneration() {
        val owner = NpuRealtimeSpeechOwner(id)
        assertFalse(owner.mayUseValidatedFallback(id))
        owner.cancel("temporary_delivery_unavailable", id)
        assertTrue(owner.mayUseValidatedFallback(id))
        assertFalse(owner.mayUseValidatedFallback(id.copy(requestId = 102)))
        val spoken = NpuRealtimeSpeechOwner(id)
        spoken.append(first, id)
        spoken.cancel("failure", id)
        assertFalse(spoken.mayUseValidatedFallback(id))
    }

    @Test fun shortGreetingWaitsForContextAndTheFullReplyIsReadOnce() {
        val owner = NpuRealtimeSpeechOwner(id)
        val greeting = "こんにちは。"
        val suffix = "ラミィがお手伝いします。"
        assertTrue(owner.append(greeting, id).chunks.isEmpty())
        val full = greeting + suffix
        val final = owner.finish(full, id, true)
        assertEquals(listOf(full), final.chunks)
        assertTrue(final.closeStream)
        assertEquals(full, owner.queuedPrefix)
        assertTrue(owner.finish(full, id, true).chunks.isEmpty())
    }

    @Test fun reportedGreetingReplyNeverQueuesTheNoisyStandaloneGreeting() {
        val full = "こんにちは。何かお手伝いできることはありますか？"
        for (partitionSize in listOf(1, 2, 3, 7, full.length)) {
            val owner = NpuRealtimeSpeechOwner(id)
            val offered = mutableListOf<String>()
            var partial = ""
            for (delta in full.chunked(partitionSize)) {
                partial += delta
                offered += owner.append(partial, id).chunks
            }
            offered += owner.finish(full, id, true).chunks
            assertEquals("partition=$partitionSize", listOf(full), offered)
            assertEquals(full, owner.queuedPrefix)
        }
    }

    @Test fun completeNpuSentenceStillStartsBeforeFinalAndOnlyFinalTailIsAdded() {
        val owner = NpuRealtimeSpeechOwner(id)
        val opening = "休日の公園散歩は、"
        val remainder = "リフレッシュに最適です。"
        val sentence = opening + remainder
        assertEquals(listOf(opening), owner.append(opening + "リ", id).chunks)
        assertEquals(listOf(remainder), owner.append(sentence, id).chunks)
        val tail = "歩きやすい靴を用意しましょう。"
        assertEquals(listOf(tail), owner.finish(sentence + tail, id, true).chunks)
        assertEquals(sentence + tail, owner.queuedPrefix)
    }

}
