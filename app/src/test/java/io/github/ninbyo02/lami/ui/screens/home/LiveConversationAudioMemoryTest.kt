package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.*
import org.junit.Test

class LiveConversationAudioMemoryTest {
    private val scope = LiveMemoryScope(1, 2, "voice-model")
    private val frames = listOf(ChatLiveCameraFrame(byteArrayOf(1), 1_000))

    @Test fun anAudioOnlyExplanationCanBeInterruptedAndContinuedWithoutAnImage() {
        val memory = LiveConversationMemory { 1_000L }
        val first = memory.prepare(scope, "散歩の楽しさを説明して", emptyList(), allowImages = false)
        memory.interrupt(first.turn, emptyList())
        val next = memory.prepare(scope, "さっきの説明の続きをお願い", emptyList(), allowImages = false)
        assertNull(next.clarification); assertTrue(next.frames.isEmpty())
        assertTrue(next.turn!!.context.contains("散歩の楽しさ"))
    }

    @Test fun turningCameraOffKeepsTextButCannotReuseTheInterruptedImage() {
        val memory = LiveConversationMemory { 1_000L }
        val first = memory.prepare(scope, "この機械について説明して", frames)
        memory.interrupt(first.turn, frames)
        memory.discardImages()
        val next = memory.prepare(scope, "さっきの説明の続きをお願い", emptyList(), allowImages = false)
        assertNull(next.clarification); assertTrue(next.frames.isEmpty())
        assertTrue(next.turn!!.context.contains("この機械"))
    }

    @Test fun audioOnlyFollowUpsCannotRestoreAnOldSearchImage() {
        val memory = LiveConversationMemory { 1_000L }
        val first = memory.prepare(scope, "この照明の候補を探して", frames)
        memory.rememberSearch(first.turn, LiveVisualSearchSeed("この照明の候補を探して",
            observation = LiveVisualSearchObservation("照明", listOf("丸い"), emptyList())), frames)
        memory.complete(first.turn, "照明の候補です。")
        val next = memory.prepare(scope, "さっきの候補、もっと安いものを探して", emptyList(), allowImages = false)
        assertTrue(next.frames.isEmpty()); assertNull(next.search); assertNotNull(next.clarification)
    }
}
