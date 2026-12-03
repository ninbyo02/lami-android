package io.github.ninbyo02.lami.ui.screens.home

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class ChatTimerConversationTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun timerMetadataIsScopedAndAnOldWorkingRowNeverBecomesAnApplianceOrRestartsATimer() {
        val id = java.util.UUID.randomUUID().toString()
        val metadata = InlineRemoteControlCardMetadata(InlineRemoteControlPhase.COMPLETED, "計測中", timer = true, chatTimerId = id)
        assertEquals(metadata, parseInlineRemoteControlCardMetadata(inlineRemoteControlSourceSummary(metadata)))
        assertNull(parseInlineRemoteControlCardMetadata(inlineRemoteControlSourceSummary(metadata.copy(timer = false))))
        assertNull(parseInlineRemoteControlCardMetadata(inlineRemoteControlSourceSummary(metadata.copy(emitted = true))))
        val message = io.github.ninbyo02.lami.db.entity.Message(messageID = 1, chatId = 1, message = "タイマーを処理中", isSendbyMe = false,
            localSourceSummary = inlineRemoteControlSourceSummary(InlineRemoteControlCardMetadata(InlineRemoteControlPhase.WORKING, "処理中", timer = true)))
        val shown = inlineRemoteControlCardPresentation(message, InlineRemoteControlState())
        assertTrue(shown.metadata.timer); assertEquals(InlineRemoteControlPhase.INTERRUPTED, shown.metadata.phase)
        assertFalse(shown.message.contains("家電")); assertFalse(shown.canCancel || shown.showProgress)
    }

    @Test fun noModelOrApplianceIsNeededAndClosingChatDoesNotCancelTheRegisteredTimer() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val pending = mutableSetOf<String>()
        val alarms = object : ChatTimerAlarms {
            override fun allowed() = true
            override fun register(record: ChatTimerRecord) { pending += record.id }
            override fun cancel(id: String) { pending -= id }
        }
        val alerts = object : ChatTimerNotifications {
            override fun allowed() = true
            override fun show(record: ChatTimerRecord, audible: Boolean) = error("Not yet due")
            override fun dismiss(id: String) = Unit
            override fun active(id: String) = false
        }
        val timers = ChatTimers(RuntimeEnvironment.getApplication(), alarms, alerts, { 1000 }, { 1_800_000_000_000 }, { 1 }, folder.root)
        val saved = AtomicReference<Pair<String, String>>()
        val controller = InlineRemoteControlConversation(scope, { error("Timer must not read appliances") },
            { error("Timer must not load an LLM") }, InlineRemoteControlMessagePorts(
                insertUser = { _, _ -> }, insertAssistant = { _, text, metadata -> saved.set(text to metadata); 1 },
                updateAssistant = { _, text, metadata -> saved.set(text to metadata) }), chatTimers = timers)
        try {
            val route = controller.route("40分測って")
            assertTrue(controller.submit(route, "40分測って", 1))
            val state = withTimeout(5000) { controller.state.first { !it.busy && it.card?.phase == InlineRemoteControlPhase.COMPLETED } }
            val metadata = parseInlineRemoteControlCardMetadata(saved.get().second)!!
            assertTrue(metadata.timer); assertFalse(metadata.emitted || metadata.writeAttempted)
            assertNotNull(metadata.chatTimerId); assertEquals(1, pending.size)
            assertEquals(metadata.chatTimerId, timers.records().single().id)
            assertTrue(saved.get().first.startsWith("40分のタイマーを開始しました"))
            assertTrue(remoteControlResultSpeech(InlineRemoteControlPhase.WORKING, state.card, state.message!!).orEmpty().contains("40分"))
            controller.onBackground(); controller.close()
            assertEquals(ChatTimerStatus.RUNNING, timers.records().single().status)
        } finally { controller.close(); scope.cancel() }
    }

    @Test fun missingNotificationPermissionProducesAFailedTimerCardAndNoFakeStart() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val alarms = object : ChatTimerAlarms {
            override fun allowed() = true
            override fun register(record: ChatTimerRecord) = error("Must not schedule")
            override fun cancel(id: String) = Unit
        }
        val alerts = object : ChatTimerNotifications {
            override fun allowed() = false
            override fun show(record: ChatTimerRecord, audible: Boolean) = error("Must not notify")
            override fun dismiss(id: String) = Unit
            override fun active(id: String) = false
        }
        val timers = ChatTimers(RuntimeEnvironment.getApplication(), alarms, alerts, { 1000 }, { 1_800_000_000_000 }, { 1 }, folder.root)
        val saved = AtomicReference<Pair<String, String>>()
        val controller = InlineRemoteControlConversation(scope, { error("No appliances") }, { error("No LLM") },
            InlineRemoteControlMessagePorts({ _, _ -> }, { _, text, metadata -> saved.set(text to metadata); 1 },
                { _, text, metadata -> saved.set(text to metadata) }), chatTimers = timers)
        try {
            controller.submit(RemoteControlConversationRoute.Timer(ChatTimerRequest.Start(2_400_000)), "40分測って", 1)
            withTimeout(5000) { controller.state.first { !it.busy && it.card?.phase == InlineRemoteControlPhase.FAILED } }
            val metadata = parseInlineRemoteControlCardMetadata(saved.get().second)!!
            assertTrue(metadata.timer); assertEquals(TIMER_NOTIFICATION_PERMISSION, metadata.status)
            assertNull(metadata.chatTimerId); assertTrue(timers.records().isEmpty())
            assertTrue(saved.get().first.contains("開始していません"))
        } finally { controller.close(); scope.cancel() }
    }
}
