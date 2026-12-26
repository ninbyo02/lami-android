package io.github.ninbyo02.lami.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsPlaybackQueueTest {
    @Test
    fun readAlongWaitsForThePresentedUtteranceAndIgnoresLateCallbacks() {
        val fixture = Fixture()
        val speech = ChatReadAlongSpeech(listOf("最初です。", "続きです。"))
        fixture.queue.setReady(true)
        fixture.queue.enqueue(speech.sentences.mapIndexed { index, text ->
            TtsQueueEntry(text) { playing -> speech.onSentencePlayback(index, playing) }
        }, replace = true)
        val first = fixture.attempts.first().id
        val second = fixture.attempts.last().id

        assertEquals(ChatReadAlongPlayback.Waiting, speech.state.value)
        fixture.queue.onPresented(first)
        assertEquals(ChatReadAlongPlayback.Reading(0), speech.state.value)
        fixture.queue.onFinished(first)
        assertEquals(ChatReadAlongPlayback.Waiting, speech.state.value)
        fixture.queue.onPresented(first)
        assertEquals(ChatReadAlongPlayback.Waiting, speech.state.value)
        fixture.queue.onPresented(second)
        assertEquals(ChatReadAlongPlayback.Reading(1), speech.state.value)
        speech.finish()
        fixture.queue.onPresented(second)
        assertEquals(ChatReadAlongPlayback.Ended, speech.state.value)
    }

    @Test
    fun submitsLookaheadBeforePlaybackCompletesAndKeepsItBounded() {
        val fixture = Fixture()
        fixture.queue.setReady(true)

        fixture.queue.enqueue("最初の文。")
        fixture.queue.enqueue("次の文。")
        fixture.queue.enqueue("最後の文。")

        assertEquals(listOf("最初の文。", "次の文。"), fixture.attempts.map { it.text })
        assertEquals(listOf(true, false), fixture.attempts.map { it.flush })

        assertTrue(fixture.queue.onFinished(fixture.attempts.first().id))

        assertEquals(listOf("最初の文。", "次の文。", "最後の文。"), fixture.attempts.map { it.text })
        assertFalse(fixture.attempts.last().flush)
        assertTrue(fixture.queue.isBusy)
    }

    @Test
    fun initializationPreservesChunkBoundariesAndOrder() {
        val fixture = Fixture()

        fixture.queue.enqueue("はい、")
        fixture.queue.enqueue("確認します。")
        fixture.queue.enqueue("続けます。")

        assertTrue(fixture.attempts.isEmpty())
        assertTrue(fixture.queue.isBusy)

        fixture.queue.setReady(true)
        assertEquals(listOf("はい、", "確認します。"), fixture.attempts.map { it.text })

        fixture.queue.onFinished(fixture.attempts.first().id)
        assertEquals(listOf("はい、", "確認します。", "続けます。"), fixture.attempts.map { it.text })
    }

    @Test
    fun remainsBusyUntilAllAcceptedAndPendingChunksFinish() {
        val fixture = Fixture()
        fixture.queue.setReady(true)
        repeat(3) { fixture.queue.enqueue("文$it。") }

        fixture.queue.onStart(fixture.attempts[0].id)
        fixture.queue.onFinished(fixture.attempts[0].id)
        fixture.queue.onFinished(fixture.attempts[1].id)

        assertTrue(fixture.queue.isBusy)
        assertEquals(listOf(true), fixture.busyChanges)

        fixture.queue.onFinished(fixture.attempts[2].id)

        assertFalse(fixture.queue.isBusy)
        assertEquals(listOf(true, false), fixture.busyChanges)
    }

    @Test
    fun replacementFlushesAcceptedAudioAndDropsPendingText() {
        val fixture = Fixture()
        fixture.queue.setReady(true)
        repeat(3) { fixture.queue.enqueue("古い文$it。") }
        val oldIds = fixture.attempts.map { it.id }

        fixture.queue.enqueue("新しい返答。", replace = true)
        val replacement = fixture.attempts.last()

        assertEquals(listOf("古い文0。", "古い文1。", "新しい返答。"), fixture.attempts.map { it.text })
        assertTrue(replacement.flush)
        assertFalse(replacement.id in oldIds)
        oldIds.forEach { id ->
            assertFalse(fixture.queue.onStart(id))
            assertFalse(fixture.queue.onFinished(id))
        }
        assertTrue(fixture.queue.isBusy)
        assertTrue(fixture.queue.onFinished(replacement.id))
        assertFalse(fixture.queue.isBusy)
    }

    @Test
    fun replacementBeforeInitializationKeepsOnlyReplacementAndItsContinuation() {
        val fixture = Fixture()
        fixture.queue.enqueue("古い返答。")
        fixture.queue.enqueue("古い続き。")

        fixture.queue.enqueue("新しい返答。", replace = true)
        fixture.queue.enqueue("新しい続き。")
        fixture.queue.setReady(true)

        assertEquals(listOf("新しい返答。", "新しい続き。"), fixture.attempts.map { it.text })
        assertEquals(listOf(true, false), fixture.attempts.map { it.flush })
    }

    @Test
    fun stopInvalidatesCallbacksAndClearsPendingWhileKeepingEngineReady() {
        val fixture = Fixture()
        fixture.queue.setReady(true)
        repeat(3) { fixture.queue.enqueue("停止前$it。") }
        val oldIds = fixture.attempts.map { it.id }

        fixture.queue.stop()

        assertFalse(fixture.queue.isBusy)
        oldIds.forEach { id ->
            assertFalse(fixture.queue.onStart(id))
            assertFalse(fixture.queue.onFinished(id))
        }
        assertEquals(2, fixture.attempts.size)

        fixture.queue.enqueue("再開します。")
        val resumed = fixture.attempts.last()
        assertEquals("再開します。", resumed.text)
        assertTrue(resumed.flush)
        assertFalse(resumed.id in oldIds)
        assertTrue(fixture.queue.isBusy)
    }

    @Test
    fun stopBeforeInitializationDoesNotReplayCancelledText() {
        val fixture = Fixture()
        fixture.queue.enqueue("キャンセルする文。")

        fixture.queue.stop()
        fixture.queue.setReady(true)

        assertTrue(fixture.attempts.isEmpty())
        assertFalse(fixture.queue.isBusy)
    }

    @Test
    fun duplicateAndUnknownCompletionCannotFinishAnotherUtterance() {
        val fixture = Fixture()
        fixture.queue.setReady(true)
        fixture.queue.enqueue("文1。")
        fixture.queue.enqueue("文2。")
        val first = fixture.attempts[0].id
        val second = fixture.attempts[1].id

        assertTrue(fixture.queue.onFinished(first))
        assertFalse(fixture.queue.onFinished(first))
        assertFalse(fixture.queue.onStart(first))
        assertFalse(fixture.queue.onFinished("unknown"))
        assertFalse(fixture.queue.onStart("unknown"))
        assertTrue(fixture.queue.isBusy)
        assertTrue(fixture.queue.onFinished(second))
        assertFalse(fixture.queue.isBusy)
    }

    @Test
    fun rejectedSubmissionDoesNotStrandFollowingChunks() {
        val fixture = Fixture(accept = { it != "拒否される文。" })
        fixture.queue.enqueue("拒否される文。")
        fixture.queue.enqueue("続く文1。")
        fixture.queue.enqueue("続く文2。")

        fixture.queue.setReady(true)

        assertEquals(listOf("拒否される文。", "続く文1。", "続く文2。"), fixture.attempts.map { it.text })
        assertFalse(fixture.queue.onFinished(fixture.attempts[0].id))
        assertTrue(fixture.queue.isBusy)
        assertTrue(fixture.queue.onFinished(fixture.attempts[1].id))
        assertTrue(fixture.queue.onFinished(fixture.attempts[2].id))
        assertFalse(fixture.queue.isBusy)
    }

    @Test
    fun rejectedLookaheadDoesNotEndCurrentPlaybackOrBlockNextChunk() {
        val fixture = Fixture(accept = { it != "拒否される文。" })
        fixture.queue.setReady(true)
        fixture.queue.enqueue("再生中の文。")
        fixture.queue.enqueue("拒否される文。")
        fixture.queue.enqueue("続く文。")

        assertEquals(3, fixture.attempts.size)
        assertTrue(fixture.queue.isBusy)
        assertEquals(listOf(true), fixture.busyChanges)
        fixture.queue.onFinished(fixture.attempts[0].id)
        assertTrue(fixture.queue.isBusy)
        fixture.queue.onFinished(fixture.attempts[2].id)
        assertFalse(fixture.queue.isBusy)
    }

    @Test
    fun allRejectedSubmissionsReturnToIdleAndAllowNextRequest() {
        val fixture = Fixture(accept = { it == "再試行。" })
        fixture.queue.enqueue("拒否1。")
        fixture.queue.enqueue("拒否2。")

        fixture.queue.setReady(true)

        assertFalse(fixture.queue.isBusy)
        fixture.queue.enqueue("再試行。")
        assertEquals("再試行。", fixture.attempts.last().text)
        assertTrue(fixture.queue.isBusy)
        fixture.queue.onFinished(fixture.attempts.last().id)
        assertFalse(fixture.queue.isBusy)
    }

    @Test
    fun readyNotificationDoesNotResubmitAndNewSessionGetsFreshId() {
        val fixture = Fixture()
        fixture.queue.setReady(true)
        fixture.queue.enqueue("同じ文。")
        val first = fixture.attempts.single()

        fixture.queue.setReady(true)
        assertEquals(1, fixture.attempts.size)
        fixture.queue.onFinished(first.id)
        fixture.queue.enqueue("同じ文。")
        val second = fixture.attempts.last()

        assertNotEquals(first.id, second.id)
        assertTrue(second.flush)
    }

    private data class Submission(val text: String, val flush: Boolean, val id: String)

    private class Fixture(accept: (String) -> Boolean = { true }) {
        val attempts = mutableListOf<Submission>()
        val busyChanges = mutableListOf<Boolean>()
        val queue = TtsPlaybackQueue(
            submit = { text, flush, id ->
                attempts += Submission(text, flush, id)
                accept(text)
            },
            onBusyChanged = { busyChanges += it },
        )
    }
}
