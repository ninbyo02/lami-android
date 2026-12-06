package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import androidx.datastore.preferences.PreferencesProto
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.geniex.ComputeTarget
import io.github.ninbyo02.lami.geniex.GenieXClient
import io.github.ninbyo02.lami.geniex.GenieXModel
import io.github.ninbyo02.lami.geniex.GenieXRoute
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.InfraredTransmitSnapshot
import io.github.ninbyo02.lami.infrared.InfraredTransmitSource
import io.github.ninbyo02.lami.infrared.PhoneIrCapabilities
import io.github.ninbyo02.lami.infrared.RemoteControlApi
import io.github.ninbyo02.lami.infrared.RemoteControlCoordinator
import io.github.ninbyo02.lami.infrared.RemoteControlPorts
import io.github.ninbyo02.lami.infrared.ToshibaAcAuxSavedState
import io.github.ninbyo02.lami.infrared.ToshibaAcMode
import io.github.ninbyo02.lami.infrared.ToshibaAcStateStore
import io.github.ninbyo02.lami.infrared.identifyToshibaAcState
import io.github.ninbyo02.lami.infrared.normalizeToshibaAcState
import io.github.ninbyo02.remotest.RemoSignal
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in check against real registrations, with isolated state and simulated Remo delivery. */
@RunWith(AndroidJUnit4::class)
class RegisteredApplianceRecoveryInstrumentedTest {
    @Test fun registeredHeatingRequestCompletesWithoutConstructingAModel() = runBlocking {
        val context = testContext()
        val store = store(context)
        val device = store.load().single { it.category == "エアコン" }
        val original = ToshibaAcStateStore(context).get(device.id)
        var saved = original
        val sent = AtomicReference<RemoSignal>()
        val terminal = AtomicReference<Message>()
        val modelFactories = AtomicInteger()
        val policy = RemoteControlConversationPolicy()
        val coordinator = RemoteControlCoordinator()
        val snapshot = InfraredTransmitSnapshot(InfraredTransmitSource.NATURE_REMO, "http://127.0.0.1:1/messages")
        val apiFactory: (() -> Boolean) -> RemoteControlApi = { active ->
            RemoteControlApi(RemoteControlPorts(
                loadDevices = store::load,
                capabilities = { error("A Remo request must not query phone IR") },
                transmit = { error("A simulated Remo request must not use direct IR") },
                loadAcState = { saved }, saveAcState = { _, update -> saved = update },
                loadAcAuxState = { ToshibaAcAuxSavedState() }, saveAcAuxState = { _, _ -> error("Unexpected auxiliary write") },
                isRequestValid = active, transmitSnapshot = { snapshot },
                transmitRouted = { actual, signal ->
                    check(actual == snapshot)
                    check(sent.compareAndSet(null, signal))
                },
            ), coordinator)
        }
        val controller = InlineRemoteControlConversation(
            this, apiFactory, {
                modelFactories.incrementAndGet()
                error("This exact mode command must not create a model")
            },
            InlineRemoteControlMessagePorts(
                insertUser = { _, _ -> },
                insertAssistant = { _, _, _ -> 1 },
                updateAssistant = { id, body, metadata ->
                    check(terminal.compareAndSet(null, Message(messageID = id, chatId = 1,
                        message = body, isSendbyMe = false, localSourceSummary = metadata)))
                },
            ), policy,
        )
        try {
            val text = "エアコン暖房にして"
            val route = controller.route(text) as RemoteControlConversationRoute.Operation
            assertEquals(ToshibaAcMode.HEAT, route.directAcMode?.mode)
            assertTrue(controller.submit(route, text, 1))
            withTimeout(5_000) { while (controller.state.value.busy) delay(10) }
            assertEquals(0, modelFactories.get())
            val expected = normalizeToshibaAcState(original.desired.copy(power = true, mode = ToshibaAcMode.HEAT))
            assertEquals(expected, identifyToshibaAcState(checkNotNull(sent.get())))
            assertEquals(expected, saved.lastSent)
            assertEquals(original, ToshibaAcStateStore(context).get(device.id))
            val row = checkNotNull(terminal.get())
            val presentation = inlineRemoteControlCardPresentation(row, InlineRemoteControlState())
            assertEquals(INLINE_REMO_ACCEPTED_STATUS, presentation.metadata.status)
            assertTrue(presentation.message.contains("暖房"))
            assertTrue(presentation.sendDetails!!.contains("家電の受信と状態は未確認です。"))
        } finally { controller.close() }
    }

    @Test(timeout = 180_000) fun installedGenieXModelCanProduceAValidatedPlannerRead() = runBlocking {
        val context = testContext()
        val settings = File(context.filesDir, "datastore/ollama_settings.preferences_pb")
        val preferences = settings.inputStream().use(PreferencesProto.PreferenceMap::parseFrom).preferencesMap
        val models = JSONObject(preferences.getValue("geniex_models").string)
        val selected = listOf("geniex_selected_model_path", "local_generic_model_file_path", "local_base_model_file_path")
            .mapNotNull { preferences[it]?.string }.firstOrNull { models.has(it) }
            ?: models.keys().asSequence().single()
        val model = GenieXModel.fromJson(models.getJSONObject(selected))
        val compute = ComputeTarget.valueOf(InstrumentationRegistry.getArguments().getString("geniePlannerCompute") ?: "CPU")
        val route = GenieXRoute(model, compute)
        val client = GenieXClient(context)
        val firstRound = AtomicBoolean(true)
        val api = RemoteControlApi(RemoteControlPorts(
            loadDevices = store(context)::load,
            capabilities = { PhoneIrCapabilities(true, listOf(30_000..80_000)) },
            transmit = { error("The GenieX planner test must not transmit") },
            loadAcState = ToshibaAcStateStore(context)::get, saveAcState = { _, _ -> error("Unexpected state write") },
            loadAcAuxState = { ToshibaAcAuxSavedState() }, saveAcAuxState = { _, _ -> error("Unexpected auxiliary write") },
        ), RemoteControlCoordinator())
        val outcome = RemoteControlChatAgent(
            ApiRemoteControlChatTools(api),
            RemoteControlChatModel { prompt ->
                if (firstRound.getAndSet(false)) generateRemoteControlGenieXPlan(client, route, prompt)
                else """{"question":"どの操作ですか？"}"""
            }, { true }, onWriteStarted = { error("The GenieX planner test must not attempt a write") },
        ).run("テレビの電源を押して")
        assertEquals("The strict planner must accept its first tool read.", 2, outcome.rounds)
        assertEquals("どの操作ですか？", outcome.clarificationQuestion)
        assertFalse(outcome.writeAttempted)
    }

    private fun testContext(): Context {
        assumeTrue(InstrumentationRegistry.getArguments().getString("registeredApplianceRecovery") == "true")
        return InstrumentationRegistry.getInstrumentation().targetContext
    }

    private fun store(context: Context) = InfraredRemoteStore(
        context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE),
    )
}
