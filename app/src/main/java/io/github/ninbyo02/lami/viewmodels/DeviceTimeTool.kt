package io.github.ninbyo02.lami.viewmodels

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.Clock
import java.time.format.DateTimeFormatter

/** Matches a standalone question in the user's current message. */
internal fun isExplicitDeviceTimeQuestion(text: String): Boolean {
    val question = text.trim().trimEnd('?', '？', '.', '。', '!', '！').trimEnd()
    return japaneseDeviceTimeQuestion.matches(question) || englishDeviceTimeQuestion.matches(question)
}

private val japaneseDeviceTimeQuestion = Regex(
    """(?:(?:この|私の)?(?:端末|スマホ|スマートフォン)(?:本体)?(?:の|では?)\s*)?""" +
        """(?:(?:(?:今|いま|現在|今日|きょう|明日|あした|昨日|きのう)(?:[、はの]|って)?\s*)?""" +
        """(?:何時(?:何分(?:何秒)?)?|何月何日|何日|何曜日|時刻|日時|日付|タイムゾーン|UTCオフセット)""" +
        """|(?:今|いま|現在)(?:[、はの]|って)?\s*時間)""" +
        """(?:ですか|でしょうか|は(?:何ですか)?|(?:を|か)?(?:秒まで|秒単位で)?(?:教えて|表示して)(?:ください)?)?""",
    RegexOption.IGNORE_CASE,
)

private val englishDeviceTimeQuestion = Regex(
    """(?:what (?:time|date|day) is it|(?:what(?:['’]s| is)|tell me|show me) """ +
        """(?:the |my |today['’]s )?(?:(?:current|local) )?""" +
        """(?:date and time|time and date|time zone|timezone|UTC offset|time|date))""" +
        """(?: (?:right )?now)?(?: on (?:my|this|the) (?:phone|device))?(?:,? please)?""",
    RegexOption.IGNORE_CASE,
)

internal class DeviceTimeTool(private val clock: Clock? = null) {
    private val pending = sortedMapOf<Int, PendingCall>()

    fun advertise(request: JSONObject) {
        val function = JSONObject()
            .put("name", FUNCTION_NAME)
            .put(
                "description",
                "Read the Android device's current date, time, UTC offset, and time zone. " +
                    "Use to answer the user's current question about the device's date, time, or time zone.",
            )
            .put(
                "parameters",
                JSONObject().put("type", "object")
                    .put("properties", JSONObject())
                    .put("additionalProperties", false),
            )
        request.put("tools", JSONArray().put(JSONObject().put("type", "function").put("function", function)))
        request.put("tool_choice", "auto")
    }

    fun collect(deltas: JSONArray) {
        if (deltas.length() > MAX_CALLS) throw invalidCall()
        for (position in 0 until deltas.length()) {
            val delta = deltas.optJSONObject(position) ?: throw invalidCall()
            val index = delta.opt("index") as? Int ?: throw invalidCall()
            if (index !in 0 until MAX_CALLS || (delta.has("type") && delta.opt("type") != "function")) {
                throw invalidCall()
            }
            val call = pending.getOrPut(index, ::PendingCall)
            appendFragment(delta, "id", call.id, MAX_ID_LENGTH)
            if (delta.has("function")) {
                val function = delta.optJSONObject("function") ?: throw invalidCall()
                appendFragment(function, "name", call.name, FUNCTION_NAME.length)
                appendFragment(function, "arguments", call.arguments, MAX_ARGUMENT_LENGTH)
            }
        }
    }

    fun complete(request: JSONObject, assistantText: String) {
        val ids = pending.values.map { call ->
            val id = call.id.toString()
            val arguments = call.arguments.toString().filterNot { it in " \t\r\n" }
            if (id.isEmpty() || id.any { it !in CALL_ID_CHARACTERS } ||
                call.name.toString() != FUNCTION_NAME || arguments != "{}"
            ) {
                throw invalidCall()
            }
            id
        }
        if (ids.isEmpty() || ids.toSet().size != ids.size) throw invalidCall()

        val messages = request.getJSONArray("messages")
        val now = readDeviceClock(clock)
        val result = JSONObject()
            .put("timestamp", DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(now))
            .put("time_zone", now.zone.id)
            .toString()
        val calls = JSONArray()
        for (id in ids) {
            val function = JSONObject().put("name", FUNCTION_NAME).put("arguments", "{}")
            calls.put(JSONObject().put("id", id).put("type", "function").put("function", function))
        }
        messages.put(JSONObject().put("role", "assistant").put("content", assistantText).put("tool_calls", calls))
        for (id in ids) {
            messages.put(JSONObject().put("role", "tool").put("tool_call_id", id).put("content", result))
        }
        request.remove("tools")
        request.remove("tool_choice")
        pending.clear()
    }

    private fun appendFragment(source: JSONObject, key: String, buffer: StringBuilder, limit: Int) {
        if (!source.has(key)) return
        val fragment = source.opt(key) as? String ?: throw invalidCall()
        if (fragment.length > limit - buffer.length) throw invalidCall()
        buffer.append(fragment)
    }

    private fun invalidCall() = IOException("Invalid device-time tool call")

    private class PendingCall {
        val id = StringBuilder()
        val name = StringBuilder()
        val arguments = StringBuilder()
    }

    private companion object {
        const val FUNCTION_NAME = "get_device_time"
        const val MAX_CALLS = 4
        const val MAX_ID_LENGTH = 128
        const val MAX_ARGUMENT_LENGTH = 128
        const val CALL_ID_CHARACTERS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-"
    }
}
