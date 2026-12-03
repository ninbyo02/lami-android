package io.github.ninbyo02.lami.laya

import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.infrared.RemoteControlSemanticKind
import io.github.ninbyo02.lami.infrared.createAndroidRemoteControlApi
import io.github.ninbyo02.lami.infrared.correctLightingCommandHomophones
import io.github.ninbyo02.lami.ui.screens.home.ChatLiveSpeechTranscript
import io.github.ninbyo02.lami.ui.screens.home.RemoteControlConversationPolicy
import io.github.ninbyo02.lami.ui.screens.home.RemoteControlConversationRoute
import io.github.ninbyo02.lami.ui.screens.home.SparkLightingOperation
import io.github.ninbyo02.lami.ui.screens.home.lightingCommand
import io.github.ninbyo02.lami.ui.screens.home.remoteControlOperationMatchesRequest
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicit diagnostic: reads the real catalog and classifier; never calls a send API or saves settings. */
class LayaLightingRecoveryInstrumentedTest {
    @Test fun lightingOnAliasesReachRegisteredPreferredOnWithoutTransmitting() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("layaLightingRecovery") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val report = JSONObject().put("transmission_attempts", 0).put("passed", false)
        val cases = JSONArray()
        report.put("cases", cases)
        try {
            val catalog = withContext(Dispatchers.IO) { createAndroidRemoteControlApi(context) { true }.catalog() }
            assertTrue(catalog.message, catalog.ok)
            val light = catalog.devices.single { it.category == "照明" }
            val on = light.actions.single { it.canSend && it.semantic.kind == RemoteControlSemanticKind.COMMAND &&
                it.semantic.label?.startsWith("点灯・普段 / CH") == true && it.deviceRevision == light.revision }
            report.put("registered_action", on.semantic.label)
            for (text in listOf("照明オンにして。", "照明をオンにして。", "ライトをONにしてください。")) {
                assertTrue(text, RemoteControlConversationPolicy().route(text, catalog.devices, nowMs = 1_000) is RemoteControlConversationRoute.Operation)
                assertEquals(SparkLightingOperation.PREFERRED_ON, lightingCommand(text, catalog.devices)?.operation)
                assertTrue(remoteControlOperationMatchesRequest(text, light, on, null))
                val decision = LayaChatTrial.classify(context, text)
                cases.put(JSONObject().put("request", text).put("decision", decision?.name ?: "unavailable"))
                assertEquals(text, LayaDecision.DEVICE_ACTION, decision)
            }
            report.put("passed", true)
        } finally {
            File(context.filesDir, "diagnostics/laya-lighting-on-20261128.json").also {
                it.parentFile?.mkdirs(); it.writeText(report.toString(2))
            }
        }
    }

    @Test fun zentoHomophoneReachesRegisteredFullOnWithoutTransmitting() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("layaLightingRecovery") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val report = JSONObject().put("transmission_attempts", 0).put("passed", false)
        val cases = JSONArray()
        report.put("cases", cases)
        try {
            val catalog = withContext(Dispatchers.IO) { createAndroidRemoteControlApi(context) { true }.catalog() }
            assertTrue(catalog.message, catalog.ok)
            val light = catalog.devices.single { it.category == "照明" }
            val fullOn = light.actions.single { it.canSend && it.semantic.kind == RemoteControlSemanticKind.COMMAND &&
                it.semantic.label?.startsWith("全灯 / CH") == true && it.deviceRevision == light.revision }
            report.put("registered_action", fullOn.semantic.label)
            for (raw in listOf("照明を全頭にして。", "ラミィ、照明を全頭にしてください。", "ライトを全頭して！")) {
                val corrected = correctLightingCommandHomophones(raw, listOf(light.name))
                assertEquals(corrected, ChatLiveSpeechTranscript().finish(listOf(raw)))
                val route = RemoteControlConversationPolicy().route(raw, catalog.devices, nowMs = 1_000) as RemoteControlConversationRoute.Operation
                assertEquals(raw, route.originalCommand)
                assertEquals(corrected, route.command)
                assertEquals(SparkLightingOperation.FULL_ON, lightingCommand(raw, catalog.devices)?.operation)
                assertTrue(remoteControlOperationMatchesRequest(raw, light, fullOn, null))
                val decision = LayaChatTrial.classify(context, corrected)
                cases.put(JSONObject().put("recognized", raw).put("corrected", corrected).put("decision", decision?.name ?: "unavailable"))
                assertEquals(raw, LayaDecision.DEVICE_ACTION, decision)
            }
            report.put("passed", true)
        } finally {
            File(context.filesDir, "diagnostics/laya-lighting-homophone-20261128.json").also {
                it.parentFile?.mkdirs(); it.writeText(report.toString(2))
            }
        }
    }

    @Test fun restoredRouterRecognizesLightingOffWithoutTransmitting() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("layaLightingRecovery") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val report = JSONObject().put("transmission_attempts", 0).put("passed", false)
        val cases = JSONArray()
        report.put("cases", cases)
        try {
            assertEquals(LayaTrialMode.LIGHTING, LayaChatTrial.mode(context))
            val catalog = withContext(Dispatchers.IO) { createAndroidRemoteControlApi(context) { true }.catalog() }
            assertTrue(catalog.message, catalog.ok)
            val lights = catalog.devices.filter { it.category == "照明" }
            assertEquals("The generic request must identify one registered light", 1, lights.size)
            val light = lights.single()
            val off = light.actions.filter { it.canSend && it.semantic.kind == RemoteControlSemanticKind.COMMAND &&
                it.semantic.label?.startsWith("消灯 / CH") == true && it.deviceRevision == light.revision }
            assertEquals("A verified off action is required", 1, off.size)
            report.put("registered_off_action", off.single().semantic.label)
            for (text in listOf("照明を消して。", "照明を消灯にして。", "照明をオフにしてください。", "ライトをOFFにして")) {
                val decision = LayaChatTrial.classify(context, text)
                cases.put(JSONObject().put("request", text).put("decision", decision?.name ?: "unavailable"))
                assertEquals(text, LayaDecision.DEVICE_ACTION, decision)
                assertEquals(text, SparkLightingOperation.OFF, lightingCommand(text, catalog.devices)?.operation)
                assertTrue(text, RemoteControlConversationPolicy().route(text, catalog.devices, nowMs = 1_000)
                    is RemoteControlConversationRoute.Operation)
            }
            report.put("passed", true)
        } finally {
            File(context.filesDir, "diagnostics/laya-lighting-recovery-20261128.json").also {
                it.parentFile?.mkdirs(); it.writeText(report.toString(2))
            }
        }
    }
}
