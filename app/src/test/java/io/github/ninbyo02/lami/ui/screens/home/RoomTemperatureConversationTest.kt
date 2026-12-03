package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.db.entity.Message
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class RoomTemperatureConversationTest {
    @Test fun returnsOnePersistedReadingAndSpeechWithoutAnInferenceModelOrTransmitApi() = runBlocking {
        for (reply in listOf(RoomTemperatureReply("室温は24.7℃です。", true), RoomTemperatureReply("室温を取得できませんでした。", false))) {
            val f = Fixture { reply }
            try {
                assertTrue(f.controller.submit(RemoteControlConversationRoute.RoomTemperature, "今の室温は何度ですか", 1))
                f.await()
                assertEquals(2, f.rows.size)
                assertEquals(reply.message, f.rows.last().message)
                assertEquals(listOf(reply.message.replace("℃", "度")), f.speech)
                val metadata = f.rows.last().remoteControlCardMetadata()!!
                assertTrue(metadata.roomTemperature); assertFalse(metadata.writeAttempted || metadata.emitted)
                assertEquals(if (reply.success) InlineRemoteControlPhase.COMPLETED else InlineRemoteControlPhase.FAILED, metadata.phase)
            } finally { f.close() }
        }
    }

    @Test fun cancellationDiscardsALateReadingAndCannotSpeakOrResumeIt() = runBlocking {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val f = Fixture { withContext(NonCancellable) { entered.complete(Unit); release.await(); RoomTemperatureReply("室温は24.7℃です。", true) } }
        try {
            f.controller.submit(RemoteControlConversationRoute.RoomTemperature, "室温を教えて", 1)
            withTimeout(5_000) { entered.await() }
            f.controller.onBackground(); release.complete(Unit); f.await()
            assertEquals(InlineRemoteControlPhase.CANCELLED, f.rows.last().remoteControlCardMetadata()?.phase)
            assertFalse(f.rows.last().message.contains("24.7")); assertTrue(f.speech.isEmpty())
            f.controller.onForeground(); delay(30)
            assertEquals(2, f.rows.size)
        } finally { release.complete(Unit); f.close() }
    }

    private class Fixture(reader: suspend () -> RoomTemperatureReply) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val rows = CopyOnWriteArrayList<Message>()
        val speech = CopyOnWriteArrayList<String>()
        private val ids = AtomicInteger()
        val controller = InlineRemoteControlConversation(scope, apiFactory = { error("Sensor query must not open a transmit API") },
            newModel = { error("Sensor query must not load a model") }, messages = InlineRemoteControlMessagePorts(
                insertUser = { chat, text -> rows += Message(messageID = ids.incrementAndGet(), chatId = chat, message = text, isSendbyMe = true) },
                insertAssistant = { chat, text, metadata -> ids.incrementAndGet().also { rows += Message(messageID = it, chatId = chat,
                    message = text, isSendbyMe = false, localSourceSummary = metadata) } },
                updateAssistant = { id, text, metadata ->
                    val index = rows.indexOfFirst { it.messageID == id }; val old = rows[index]
                    remoteControlResultSpeech(old.remoteControlCardMetadata()?.phase, parseInlineRemoteControlCardMetadata(metadata), text)?.let(speech::add)
                    rows[index] = old.copy(message = text, localSourceSummary = metadata)
                },
            ), roomTemperature = reader)
        suspend fun await() = withTimeout(5_000) { while (controller.state.value.busy) delay(5) }
        fun close() { controller.close(); scope.cancel() }
    }
}
