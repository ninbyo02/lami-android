package io.github.ninbyo02.lami.tts

import android.media.AudioTrack
import android.os.Bundle
import android.os.SystemClock
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.db.ChatDatabase
import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.entity.MessageStatus
import io.github.ninbyo02.lami.db.entity.TitleSource
import io.github.ninbyo02.lami.db.repository.ChatHistory
import io.github.ninbyo02.lami.db.repository.ChatRepository
import io.github.ninbyo02.lami.ui.screens.home.sanitizeAssistantTextForTts
import io.github.ninbyo02.lami.viewmodels.remoteChatHistoryByteLimit
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.produce
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class ProgrammingHistoryPlaybackInstrumentedTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun largeProgrammingRepliesKeepSavingAndPlayingOnDevice() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("programmingHistoryPlayback") == "true")
        assertTrue("The NX733J GPU model is required", LamiSupertonicGpuBundle.supportedDevice())
        val context = instrumentation.targetContext
        val databaseName = "programming-history-test-${SystemClock.elapsedRealtime()}"
        val database = Room.databaseBuilder(context, ChatDatabase::class.java, databaseName).build()
        val played = Channel<PlaybackResult>(Channel.UNLIMITED)
        val engine = LamiVoiceEngineFactory.createForChat(
            context, MutableStateFlow(LamiSupertonicGpuBundle.MODEL_ID),
            playPcm = { source, started ->
                coroutineScope {
                    var samples = 0
                    var nonSilent = false
                    val metered = produce<FloatArray>(capacity = Channel.RENDEZVOUS) {
                        for (chunk in source) {
                            samples += chunk.size
                            nonSilent = nonSilent || chunk.any { it != 0f }
                            send(chunk)
                        }
                    }
                    playVoicePcm(
                        metered, started, output = null, prepareTrackBeforePcm = true,
                        onTrackReady = { track -> check(track.setVolume(0f) == AudioTrack.SUCCESS) },
                        onTrackDrained = { track -> played.trySend(PlaybackResult(samples, nonSilent, track.underrunCount)).getOrThrow() },
                    )
                }
            },
        )
        try {
            withTimeout(300_000) {
                val repository = ChatRepository(database.messageDao(), database.chatDao())
                val chatId = repository.newChat(Chat(title = "Programming history test", titleSource = TitleSource.MANUAL))
                val regularReply = htmlReply(600_000)
                repeat(90) { repository.insertCompletedTurn(chatId, "Synthetic coding request", regularReply) }
                val history = MutableStateFlow<ChatHistory?>(null)
                val observer = launch { repository.observeChatHistory(chatId).collect { history.value = it } }
                try {
                    history.filterNotNull().first { it.rows.size == 180 }
                    repeat(13) { index ->
                        assertEquals(24, repository.getRecentModelMessages(chatId, 24, remoteChatHistoryByteLimit(8_192)).size)
                        val reply = when {
                            index == 11 -> htmlReply(2_800_000)
                            index % 4 == 3 -> htmlReply(1_400_000)
                            else -> regularReply
                        }
                        repository.insert(Message(chatId = chatId, message = "Coding request ${index + 1}", isSendbyMe = true))
                        val messageId = repository.insertAssistantMessageAndAutoTitleAndReturnId(
                            Message(chatId = chatId, message = "", isSendbyMe = false, status = MessageStatus.GENERATING),
                        ).toInt()
                        val speech = sanitizeAssistantTextForTts(reply, preserveLayout = true)
                        assertTrue(speech.contains("保存しました") && speech.contains("確認してください"))
                        assertTrue(speech.length < 120)
                        engine.speakForReply(messageId, speech)
                        assertTrue(repository.updateGeneratingAssistantMessageContent(messageId, reply))
                        assertEquals(reply, repository.getMessageById(messageId)?.message)
                        assertTrue(repository.completeAssistantMessage(messageId, reply))
                        assertEquals(reply, repository.getMessageById(messageId)?.message)
                        val current = history.filterNotNull().first { view ->
                            view.rows.lastOrNull()?.let { it.messageID == messageId && it.status == MessageStatus.COMPLETED } == true
                        }
                        assertEquals(reply, current.recentBodies[current.rows.last()])
                        assertEquals(reply, repository.readHistoryBody(messageId))
                        val result = withTimeout(30_000) { played.receive() }
                        assertTrue(result.samples > 0 && result.nonSilent)
                        engine.isSpeaking.first { !it }
                        assertFalse("One completed playback is expected per reply", played.tryReceive().isSuccess)
                        val runtime = Runtime.getRuntime()
                        instrumentation.sendStatus(0, Bundle().apply {
                            putInt("programming_turn", index + 1)
                            putInt("reply_bytes", reply.toByteArray().size)
                            putInt("played_samples", result.samples)
                            putInt("underruns", result.underruns)
                            putLong("used_managed_heap_bytes", runtime.totalMemory() - runtime.freeMemory())
                        })
                    }
                } finally {
                    observer.cancelAndJoin()
                }
            }
        } finally {
            withContext(NonCancellable) {
                engine.shutdownAndAwait()
                played.cancel()
                database.close()
                context.deleteDatabase(databaseName)
            }
        }
    }

    private fun htmlReply(payloadSize: Int) =
        "ファイルを保存しました。\n```html\n<!doctype html><html><body><img src=\"data:image/png;base64,${"A".repeat(payloadSize)}\"></body></html>\n```\n確認してください。"

    private data class PlaybackResult(val samples: Int, val nonSilent: Boolean, val underruns: Int)
}
