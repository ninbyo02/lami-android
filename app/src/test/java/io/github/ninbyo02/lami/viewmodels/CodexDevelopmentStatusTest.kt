package io.github.ninbyo02.lami.viewmodels

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class CodexDevelopmentStatusTest {
    private fun contract() = JSONObject("""
        {"version":1,"routes":[
            {"id":"registered_provider","state":"existing","execution_enabled":true},
            {"id":"chatgpt_plan","state":"isolation_unverified","execution_enabled":false},
            {"id":"api_key","state":"not_implemented","execution_enabled":false}
        ]}
    """.trimIndent())

    @Test
    fun versionOneIsAlwaysReadinessOnly() {
        assertEquals(CodexDevelopmentStatus.ISOLATION_UNVERIFIED, parseCodexDevelopmentStatus(contract()))
    }

    @Test
    fun unknownVersionMissingRouteAndDuplicateRouteFailClosed() {
        assertEquals(CodexDevelopmentStatus.PROTOCOL_UNSUPPORTED,
            parseCodexDevelopmentStatus(contract().put("version", "1")))
        assertEquals(CodexDevelopmentStatus.PROTOCOL_UNSUPPORTED,
            parseCodexDevelopmentStatus(contract().put("version", 2)))
        assertEquals(CodexDevelopmentStatus.PROTOCOL_UNSUPPORTED,
            parseCodexDevelopmentStatus(JSONObject().put("version", 1)))
        val duplicate = contract()
        duplicate.getJSONArray("routes").put(1, duplicate.getJSONArray("routes").getJSONObject(0))
        assertEquals(CodexDevelopmentStatus.PROTOCOL_UNSUPPORTED, parseCodexDevelopmentStatus(duplicate))
    }

    @Test
    fun unexpectedEnablementOrStringBooleanNeverSelectsCloudRoute() {
        for (value in listOf(true, "false", JSONObject.NULL)) {
            val body = contract()
            body.getJSONArray("routes").getJSONObject(1).put("execution_enabled", value)
            assertEquals(CodexDevelopmentStatus.PROTOCOL_UNSUPPORTED, parseCodexDevelopmentStatus(body))
        }
    }

    @Test
    fun configurationDoesNotTrustUnknownRoutes() {
        val body = contract().put("routes", JSONArray().put(JSONObject().put("id", "other")))
        assertEquals(CodexDevelopmentStatus.PROTOCOL_UNSUPPORTED, parseCodexDevelopmentStatus(body))
    }
}
