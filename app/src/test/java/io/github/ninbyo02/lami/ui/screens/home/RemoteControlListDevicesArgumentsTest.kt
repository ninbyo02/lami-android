package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.infrared.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class RemoteControlListDevicesArgumentsTest {
    @Test fun onlyBareListDevicesNormalizesToCanonicalEmptyArgumentsAndStillRequiresTheFullReadThenWriteFlow() = runBlocking {
        for (key in listOf("tool", "tool_name")) {
            val tools = Tools()
            val script = Script(listOf("```json\n{\"$key\":\"list_devices\"}\n```", ACTIONS, PRESS))
            val outcome = RemoteControlChatAgent(tools, script, { true }).run("照明を全灯にして")
            assertEquals(1, tools.writes)
            assertTrue(outcome.writeAttempted && outcome.emitted)
            assertEquals(3, script.prompts.size)
            val line = script.prompts[1].lineSequence().first { it.startsWith("今回の読み取り履歴") }.substringAfter(": ")
            val plan = JSONArray(line).getJSONObject(0).getJSONObject("plan")
            assertEquals(setOf("tool", "arguments"), plan.keys().asSequence().toSet())
            assertEquals("list_devices", plan.getString("tool"))
            assertEquals(0, plan.getJSONObject("arguments").length())
        }
        // A bare listing creates no write permission on its own.
        val skipped = Tools()
        val result = RemoteControlChatAgent(skipped, Script(listOf("{\"tool\":\"list_devices\"}", PRESS)), { true }).run("照明を全灯にして")
        assertFalse(result.writeAttempted)
        assertEquals(0, skipped.writes)
    }

    @Test fun argumentsRemainMandatoryForListActionsAndEveryWriteTool() = runBlocking {
        for (tool in listOf("list_actions", "press", "set_ac_state", "unknown")) {
            val tools = Tools()
            val result = RemoteControlChatAgent(tools,
                Script(listOf(DEVICES, ACTIONS, "{\"tool\":\"$tool\"}")), { true }).run("照明を全灯にして")
            assertEquals(tool, "planner_invalid_response", result.diagnosticCode)
            assertFalse(result.writeAttempted)
            assertEquals(0, tools.writes)
        }
    }

    @Test fun extrasDuplicateKeysAndPresentInvalidArgumentsAreNotTreatedAsAnOmittedEmptyObject() = runBlocking {
        val invalid = listOf(
            "{\"tool\":\"list_devices\",\"query\":\"照明\"}",
            "{\"tool\":\"list_devices\",\"extra\":true}",
            "{\"tool\":\"list_devices\",\"tool_name\":\"list_devices\"}",
            "{\"tool\":\"list_devices\",\"question\":\"対象は？\"}",
            "{\"tool\":\"list_devices\",\"tool\":\"list_devices\"}",
            "{\"tool\":\"list_devices\",\"arguments\":null}",
            "{\"tool\":\"list_devices\",\"arguments\":[]}",
            "{\"tool\":\"list_devices\",\"arguments\":\"\"}",
            "{\"tool\":\"list_devices\",\"arguments\":true}",
            "{\"tool\":\"list_devices\",\"arguments\":{\"extra\":true}}",
        )
        invalid.forEach { response ->
            val tools = Tools()
            val result = RemoteControlChatAgent(tools, Script(listOf(response)), { true }).run("照明を全灯にして")
            assertFalse(response, result.writeAttempted)
            assertEquals(response, 0, tools.writes)
            assertEquals(response, 0, tools.catalogs)
        }
    }

    private class Script(private val responses: List<String>) : RemoteControlChatModel {
        val prompts = mutableListOf<String>()
        override suspend fun generate(prompt: String): String { prompts += prompt; return responses[prompts.lastIndex] }
    }

    private class Tools : RemoteControlChatTools {
        var writes = 0
        var catalogs = 0
        private val operation = RemoteControlActionInfo("on", "全灯", "全灯", "r1", true, null,
            RemoteControlSemantic(RemoteControlSemanticKind.COMMAND, "全灯"), false)
        override fun catalog(): RemoteControlCatalogResult {
            catalogs++
            return RemoteControlCatalogResult(listOf(RemoteControlDeviceInfo("light", "照明", "照明", null, "r1", listOf(operation), false)))
        }
        override fun press(deviceId: String, operationId: String, requestId: String, revision: String): RemoteControlResult {
            writes++
            return RemoteControlResult(RemoteControlStatus.OK, "送信処理が完了しました。", emitted = true)
        }
        override fun setAcState(deviceId: String, state: ToshibaAcState, requestId: String, revision: String): RemoteControlResult =
            error("No AC write is expected")
    }

    private companion object {
        const val DEVICES = "{\"tool\":\"list_devices\",\"arguments\":{}}"
        const val ACTIONS = "{\"tool\":\"list_actions\",\"arguments\":{\"device_id\":\"light\"}}"
        const val PRESS = "{\"tool\":\"press\",\"arguments\":{\"device_id\":\"light\",\"operation_id\":\"on\",\"device_revision\":\"r1\"}}"
    }
}
