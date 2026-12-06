package io.github.ninbyo02.lami.viewmodels

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class DeviceTimeToolTest {
    @Test
    fun `streams fragmented calls and returns one fresh snapshot in the phone zone`() {
        val clock = CountingClock(Instant.parse("2026-07-01T12:34:56.987Z"), ZoneId.of("America/Los_Angeles"))
        val tool = DeviceTimeTool(clock)
        val request = request().put("strata_mcp", true)
        tool.advertise(request)

        val advertisement = request.getJSONArray("tools").getJSONObject(0)
        assertEquals("function", advertisement.getString("type"))
        assertEquals("get_device_time", advertisement.getJSONObject("function").getString("name"))
        assertEquals("auto", request.getString("tool_choice"))

        tool.collect(JSONArray("""[{"index":1,"id":"call_b","type":"function","function":{"name":"get_device_time","arguments":"{}"}}]"""))
        tool.collect(JSONArray("""[{"index":0,"id":"call_a","type":"function","function":{"name":"get_device_","arguments":""}}]"""))
        tool.collect(JSONArray("""[{"index":0,"function":{"name":"time","arguments":"{"}}]"""))
        tool.collect(JSONArray("""[{"index":0,"function":{"arguments":" }"}}]"""))
        assertEquals(0, clock.reads)

        tool.complete(request, "端末の時刻を確認します。")

        assertEquals(1, clock.reads)
        assertTrue(request.getBoolean("strata_mcp"))
        assertFalse(request.has("tools"))
        assertFalse(request.has("tool_choice"))
        val messages = request.getJSONArray("messages")
        assertEquals(4, messages.length())
        assertEquals("今の時刻は？", messages.getJSONObject(0).getString("content"))
        val assistant = messages.getJSONObject(1)
        assertEquals("assistant", assistant.getString("role"))
        assertEquals("端末の時刻を確認します。", assistant.getString("content"))
        for ((index, id) in listOf("call_a", "call_b").withIndex()) {
            val call = assistant.getJSONArray("tool_calls").getJSONObject(index)
            assertEquals(id, call.getString("id"))
            assertEquals("{}", call.getJSONObject("function").getString("arguments"))
            val result = messages.getJSONObject(index + 2)
            assertEquals("tool", result.getString("role"))
            assertEquals(id, result.getString("tool_call_id"))
            val reading = JSONObject(result.getString("content"))
            assertEquals("2026-07-01T05:34:56-07:00", reading.getString("timestamp"))
            assertEquals("America/Los_Angeles", reading.getString("time_zone"))
        }
    }

    @Test
    fun `rejects calls for another tool or with arguments before reading the clock`() {
        val clock = CountingClock(Instant.EPOCH, ZoneId.of("Asia/Tokyo"))
        for (call in listOf(
            """{"name":"get_host_time","arguments":"{}"}""",
            """{"name":"get_device_time","arguments":"{\"zone\":\"UTC\"}"}""",
            """{"name":"get_device_time","arguments":"{} trailing text"}""",
        )) {
            val tool = DeviceTimeTool(clock)
            val request = request()
            tool.advertise(request)
            tool.collect(JSONArray("""[{"index":0,"id":"call_a","function":$call}]"""))

            assertThrows(IOException::class.java) { tool.complete(request, "") }
            assertEquals(1, request.getJSONArray("messages").length())
            assertTrue(request.has("tools"))
        }
        assertEquals(0, clock.reads)
    }

    @Test
    fun `bounds the number and size of streamed call fragments`() {
        val tool = DeviceTimeTool()
        assertThrows(IOException::class.java) { tool.collect(JSONArray("""[{"index":4}]""")) }
        assertThrows(IOException::class.java) {
            tool.collect(JSONArray("""[{"index":0,"function":{"arguments":"${" ".repeat(129)}"}}]"""))
        }
    }

    private fun request() = JSONObject().put(
        "messages", JSONArray().put(JSONObject().put("role", "user").put("content", "今の時刻は？")),
    )

    private class CountingClock(private val value: Instant, private val timeZone: ZoneId) : Clock() {
        var reads = 0
            private set

        override fun getZone(): ZoneId = timeZone
        override fun withZone(zone: ZoneId): Clock = CountingClock(value, zone)
        override fun instant(): Instant {
            reads += 1
            return value
        }
    }
}
