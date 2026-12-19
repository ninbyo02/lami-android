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
class CurrentLocationConversationTest {
    @Test fun locationResultsAndPermissionFailuresPersistAndSpeakWithoutInferenceOrAnyTransmitApi() = runBlocking {
        val fix = CurrentLocationFix(1.0, 2.0, 12f, 1_795_921_200_000, 20_000, "network", false)
        for (reply in listOf(currentLocationReply(fix, "検査市"),
            CurrentLocationReply("位置情報の利用を許可してください。", false, LOCATION_PERMISSION_NEEDED))) {
            val f = Fixture { reply }
            try {
                assertTrue(f.controller.submit(RemoteControlConversationRoute.CurrentLocation, "今どこ？", 1)); f.await()
                assertEquals(2, f.rows.size); assertEquals(reply.message, f.rows.last().message)
                val metadata = f.rows.last().remoteControlCardMetadata()!!
                assertTrue(metadata.currentLocation); assertFalse(metadata.emitted || metadata.writeAttempted || metadata.roomHumidity || metadata.roomTemperature)
                assertEquals(reply.status, metadata.status); assertEquals(1, f.speech.size)
                assertFalse(f.speech.single().contains("緯度"))
                assertEquals(if (reply.success) InlineRemoteControlPhase.COMPLETED else InlineRemoteControlPhase.FAILED, metadata.phase)
                val presentation = inlineRemoteControlCardPresentation(f.rows.last(), InlineRemoteControlState())
                assertEquals(if (reply.success) "1.000000,2.000000" else null, presentation.locationMapQuery)
            } finally { f.close() }
        }
    }

    @Test fun leavingTheChatCancelsALocationRequestAndDiscardsALateResult() = runBlocking {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val f = Fixture { withContext(NonCancellable) { entered.complete(Unit); release.await(); CurrentLocationReply("秘密の住所", true) } }
        try {
            f.controller.submit(RemoteControlConversationRoute.CurrentLocation, "GPSで今の場所を教えて", 1)
            withTimeout(5_000) { entered.await() }; f.controller.onChatChanged(2); release.complete(Unit); f.await()
            assertEquals(InlineRemoteControlPhase.CANCELLED, f.rows.last().remoteControlCardMetadata()?.phase)
            assertFalse(f.rows.last().message.contains("秘密")); assertTrue(f.speech.isEmpty())
            f.controller.onForeground(); delay(30); assertEquals(2, f.rows.size)
        } finally { release.complete(Unit); f.close() }
    }

    @Test fun unexpectedReadFailuresStayInTheLocationToolAndHistoricalWorkDoesNotResume() = runBlocking {
        val f = Fixture { error("Provider failed") }
        try {
            f.controller.submit(RemoteControlConversationRoute.CurrentLocation, "今どこ？", 1); f.await()
            assertEquals(InlineRemoteControlPhase.FAILED, f.rows.last().remoteControlCardMetadata()?.phase)
            assertFalse(f.rows.last().message.contains("Nature")); assertFalse(f.rows.last().message.contains("家電"))
            val working = Message(messageID = 100, chatId = 1, message = "取得中", isSendbyMe = false,
                localSourceSummary = inlineRemoteControlSourceSummary(InlineRemoteControlCardMetadata(InlineRemoteControlPhase.WORKING, "取得中", currentLocation = true)))
            val presentation = inlineRemoteControlCardPresentation(working, InlineRemoteControlState())
            assertEquals(InlineRemoteControlPhase.INTERRUPTED, presentation.metadata.phase)
            assertTrue(presentation.message.contains("現在地")); assertFalse(presentation.showProgress)
            assertNull(presentation.locationMapQuery)
        } finally { f.close() }
    }

    @Test fun locationMetadataCannotClaimATransmissionOrAnApplianceReading() {
        val valid = inlineRemoteControlSourceSummary(InlineRemoteControlCardMetadata(InlineRemoteControlPhase.COMPLETED, "取得済み", currentLocation = true))
        assertTrue(parseInlineRemoteControlCardMetadata(valid)!!.currentLocation)
        for (forged in listOf(valid.replace("\"emitted\":false", "\"emitted\":true"),
            valid.replace("\"writeAttempted\":false", "\"writeAttempted\":true"),
            valid.replace("\"currentLocation\":true", "\"currentLocation\":true,\"roomTemperature\":true"))) {
            assertNull(parseInlineRemoteControlCardMetadata(forged))
        }
    }

    @Test fun explicitGpsRequestsUseOnlyTheGpsReaderAndKeepTheMeasuredSource() = runBlocking {
        val f = Fixture(gpsReader = { CurrentLocationReply("現在地の目安は、検査市付近です。\n取得時刻：検査\n測位：GPS", true) }) {
            error("An explicit GPS request must not use the automatic/network reader")
        }
        try {
            assertTrue(f.controller.submit(RemoteControlConversationRoute.GpsLocation, "GPS情報も取得出来ますか", 1)); f.await()
            assertTrue(f.rows.last().message.contains("測位：GPS")); assertTrue(f.rows.last().remoteControlCardMetadata()!!.currentLocation)
            assertEquals(1, f.speech.size)
        } finally { f.close() }
    }

    private class Fixture(gpsReader: (suspend () -> CurrentLocationReply)? = null, reader: suspend () -> CurrentLocationReply) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val rows = CopyOnWriteArrayList<Message>(); val speech = CopyOnWriteArrayList<String>(); val ids = AtomicInteger()
        val controller = InlineRemoteControlConversation(scope, apiFactory = { error("Location must not access appliance API") },
            newModel = { error("Location must not load LLM") }, messages = InlineRemoteControlMessagePorts(
                insertUser = { c, text -> rows += Message(messageID = ids.incrementAndGet(), chatId = c, message = text, isSendbyMe = true) },
                insertAssistant = { c, text, metadata -> ids.incrementAndGet().also { rows += Message(messageID = it, chatId = c, message = text, isSendbyMe = false, localSourceSummary = metadata) } },
                updateAssistant = { id, text, metadata ->
                    val i = rows.indexOfFirst { it.messageID == id }; val old = rows[i]
                    remoteControlResultSpeech(old.remoteControlCardMetadata()?.phase, parseInlineRemoteControlCardMetadata(metadata), text)?.let(speech::add)
                    rows[i] = old.copy(message = text, localSourceSummary = metadata)
                }), currentLocation = reader, gpsLocation = gpsReader ?: { error("An automatic query must not invoke the GPS-only reader") })
        suspend fun await() = withTimeout(5_000) { while (controller.state.value.busy) delay(5) }
        fun close() { controller.close(); scope.cancel() }
    }
}
