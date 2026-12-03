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
class RoomHumidityConversationTest {
    @Test fun persistsAndSpeaksTheHumidityOrItsFailureWithoutLoadingAnyModelOrTransmitApi() = runBlocking {
        for (reply in listOf(RoomSensorReply("湿度は54％です。", true), RoomSensorReply("湿度の記録がありません。", false))) {
            val f = Fixture { reply }
            try {
                assertTrue(f.controller.submit(RemoteControlConversationRoute.RoomHumidity, "湿度を教えて", 1))
                f.await()
                assertEquals(2, f.rows.size); assertEquals(reply.message, f.rows.last().message)
                assertEquals(1, f.speech.size); assertTrue(f.speech.single().contains("湿度"))
                val metadata = f.rows.last().remoteControlCardMetadata()!!
                assertTrue(metadata.roomHumidity); assertFalse(metadata.roomTemperature || metadata.emitted || metadata.writeAttempted)
                assertEquals(if (reply.success) InlineRemoteControlPhase.COMPLETED else InlineRemoteControlPhase.FAILED, metadata.phase)
            } finally { f.close() }
        }
    }

    @Test fun cancellationCannotSpeakALateHumidityValueOrResumeARead() = runBlocking {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val f = Fixture { withContext(NonCancellable) { entered.complete(Unit); release.await(); RoomSensorReply("湿度は54％です。", true) } }
        try {
            f.controller.submit(RemoteControlConversationRoute.RoomHumidity, "今の湿度は何％ですか", 1)
            withTimeout(5_000) { entered.await() }
            f.controller.onBackground(); release.complete(Unit); f.await()
            assertEquals(InlineRemoteControlPhase.CANCELLED, f.rows.last().remoteControlCardMetadata()?.phase)
            assertFalse(f.rows.last().message.contains("54")); assertTrue(f.speech.isEmpty())
            f.controller.onForeground(); delay(30); assertEquals(2, f.rows.size)
        } finally { release.complete(Unit); f.close() }
    }

    private class Fixture(reader: suspend () -> RoomSensorReply) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val rows = CopyOnWriteArrayList<Message>()
        val speech = CopyOnWriteArrayList<String>()
        private val ids = AtomicInteger()
        val controller = InlineRemoteControlConversation(scope, apiFactory = { error("Humidity read must not open a transmit API") },
            newModel = { error("Humidity read must not load a model") }, messages = InlineRemoteControlMessagePorts(
                insertUser = { chat, text -> rows += Message(messageID = ids.incrementAndGet(), chatId = chat, message = text, isSendbyMe = true) },
                insertAssistant = { chat, text, metadata -> ids.incrementAndGet().also { rows += Message(messageID = it, chatId = chat,
                    message = text, isSendbyMe = false, localSourceSummary = metadata) } },
                updateAssistant = { id, text, metadata ->
                    val index = rows.indexOfFirst { it.messageID == id }; val old = rows[index]
                    remoteControlResultSpeech(old.remoteControlCardMetadata()?.phase, parseInlineRemoteControlCardMetadata(metadata), text)?.let(speech::add)
                    rows[index] = old.copy(message = text, localSourceSummary = metadata)
                },
            ), roomTemperature = { error("Humidity read must not use temperature") }, roomHumidity = reader)
        suspend fun await() = withTimeout(5_000) { while (controller.state.value.busy) delay(5) }
        fun close() { controller.close(); scope.cancel() }
    }
}
