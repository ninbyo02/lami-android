package io.github.ninbyo02.lami.ui.screens.home

import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.infrared.*
import io.github.ninbyo02.lami.laya.LayaChatTrial
import io.github.ninbyo02.lami.laya.LayaTrialMode
import io.github.ninbyo02.remotest.RemoSignal
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** Optional physical-device classifier check: in-memory catalog/state/permissions and fake transmission only. */
@RunWith(AndroidJUnit4::class)
class LiveConversationLayaDevicesInstrumentedTest {
    @Test(timeout = 120_000) fun actualLayaClassifiesAirConditionerBeforeItsFakeSend(): Unit = runBlocking { check(false) }
    @Test(timeout = 120_000) fun actualLayaClassifiesTelevisionBeforeItsFakeSend(): Unit = runBlocking { check(true) }

    private suspend fun check(television: Boolean) {
        assumeTrue("Opt in with -e layaDevices true", InstrumentationRegistry.getArguments().getString("layaDevices") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals(LayaTrialMode.LIGHTING, LayaChatTrial.mode(context))
        assertTrue(LayaChatTrial.hasPackagedNativeLibraries(context))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val sent = CopyOnWriteArrayList<RemoSignal>()
        val events = CopyOnWriteArrayList<String>()
        var ac = ToshibaAcSavedState(ToshibaAcState())
        val devices = if (television) listOf(IrRemoteDevice("tv", "テレビ", "テレビ", listOf(
            IrRemoteAction("volume", "音量上げる", sonyTvSignal(SonyTvOperation.VOLUME_UP), IrPlaybackMode.ORIGINAL,
                signalSource = IrSignalSource.SONY_TV_COMPATIBLE)), RemoteModel.SONY_RMF_TX400J.id))
        else listOf(IrRemoteDevice("ac", "エアコン", "エアコン", emptyList(), RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id))
        val coordinator = RemoteControlCoordinator()
        val api: (() -> Boolean) -> RemoteControlApi = { active -> RemoteControlApi(RemoteControlPorts(
            loadDevices = { devices }, capabilities = { PhoneIrCapabilities(true, listOf(38_000..40_000)) },
            transmit = { events += "transmit"; sent += it },
            loadAcState = { ac }, saveAcState = { _, value -> ac = value },
            loadAcAuxState = { ToshibaAcAuxSavedState() }, saveAcAuxState = { _, _ -> error("No auxiliary writes") },
            isRequestValid = active), coordinator) }
        val rows = CopyOnWriteArrayList<String>()
        val policy = RemoteControlConversationPolicy()
        val conversation = InlineRemoteControlConversation(scope, api, { error("No generative model") },
            InlineRemoteControlMessagePorts(insertUser = { _, text -> rows += text },
                insertAssistant = { _, text, _ -> rows += text; 1 }, updateAssistant = { _, text, _ -> rows[rows.lastIndex] = text }),
            policy = policy, isChatCurrent = { it == 1 }, permissions = RemoteChatPermissions(
                { _, _ -> RemoteChatPermissionMode.DAILY }, { _, _ -> error("No permission writes") }))
        val laya = LayaHomeTrial(context, scope, conversation, LayaHomeTrialBindings(LayaTrialMode.LIGHTING,
            classify = { text ->
                events += "laya_start"
                LayaChatTrial.classifyAppliance(context, text).also { events += "laya=$it" }
            }, transmitSnapshot = { InfraredTransmitSnapshot() }), { error("No reply model") })
        val bridge = LiveConversationRemoteControl()
        val text = if (television) "テレビの音量を上げて" else "エアコンを冷房26度にして"
        try {
            val catalog = api { false }.catalog().devices
            val route = policy.routeLiveRemoteControl(text, catalog, System.currentTimeMillis())
            assertTrue(route is RemoteControlConversationRoute.Operation)
            val began = SystemClock.elapsedRealtime()
            val replies = mutableListOf<String>()
            assertTrue(withTimeout(90_000) { bridge.run(conversation, route, text, 1, { true },
                operationBlockReason = { laya.liveOperationBlockReason(route, catalog) }, reply = replies::add) })
            val report = JSONObject().put("device", if (television) "tv" else "ac").put("elapsed_ms", SystemClock.elapsedRealtime() - began)
                .put("events", org.json.JSONArray(events)).put("fake_sends", sent.size).put("physical_ir", false)
                .put("physical_http", false).put("database_writes", false)
            File(context.filesDir, "live-laya-${if (television) "tv" else "ac"}.json").writeText(report.toString(2))
            assertEquals(report.toString(), 1, sent.size)
            assertTrue(events.indexOf("laya=DEVICE_ACTION") in 0 until events.indexOf("transmit"))
            assertEquals(1, replies.size)
            InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("live_laya_devices", report.toString()) })
        } finally { bridge.cancel(); conversation.close(); scope.cancel() }
    }
}
