package io.github.ninbyo02.remotest

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class RemoSignalTest {
    @Test
    fun rawSignalRoundTripsWithMicrosecondIntervals() {
        val expected = RemoSignal("us", 38, listOf(2523, 2717, 786, 903, 65535, 0, 8885))
        assertEquals(expected, RemoSignal.parse(expected.toJson()))
        assertEquals(expected, RemoSignal.parse(expected.prettyJson))
        assertEquals(38, expected.frequencyKhz)
        assertEquals(7, expected.pulseCount)
    }

    @Test
    fun reportsExactlyWhichRequiredFieldIsMissing() {
        listOf("format", "freq", "data").forEach { field ->
            val document = validDocument().apply { remove(field) }
            assertParseFailure(document.toString(), RemoSignalParseError.MISSING_FIELD, field)
        }
    }

    @Test
    fun presentNullIsAnInvalidFieldRatherThanAMissingField() {
        listOf("format", "freq", "data").forEach { field ->
            val document = validDocument().put(field, JSONObject.NULL)
            assertParseFailure(document.toString(), RemoSignalParseError.INVALID_FIELD, field)
        }
    }

    @Test
    fun truncatedJsonIsDistinguishedFromMissingSignalFields() {
        listOf(
            "",
            "{",
            "{\"format\":\"us\",\"freq\":38,\"data\":[560,",
            "{\"format\":\"us\",\"freq\":38,\"data\":[560]",
        ).forEach { json ->
            assertParseFailure(json, RemoSignalParseError.MALFORMED_JSON)
        }
    }

    @Test
    fun nonObjectAndExtraJsonAreDistinguishedFromMalformedJson() {
        listOf(
            "null", "[]", "\"not a signal\"",
            "${validDocument()} trailing",
            "${validDocument()}\n${validDocument()}",
        ).forEach { json ->
            assertParseFailure(json, RemoSignalParseError.INVALID_ROOT)
        }
    }

    @Test
    fun invalidTypesAndRangesIdentifyTheFieldOrInterval() {
        listOf(
            Triple("format", 123, "format"),
            Triple("format", "ms", "format"),
            Triple("freq", "38", "freq"),
            Triple("freq", 38.5, "freq"),
            Triple("freq", 29, "freq"),
            Triple("freq", 81, "freq"),
            Triple("data", 560, "data"),
            Triple("data", org.json.JSONArray(), "data"),
            Triple("data", org.json.JSONArray().put(-1), "data[0]"),
            Triple("data", org.json.JSONArray().put("500"), "data[0]"),
            Triple("data", org.json.JSONArray().put(1.2), "data[0]"),
            Triple("data", org.json.JSONArray().put(2147483648L), "data[0]"),
            Triple("data", org.json.JSONArray().put(true), "data[0]"),
            Triple("data", org.json.JSONArray().put(560).put(JSONObject.NULL), "data[1]"),
        ).forEach { (key, value, diagnosticField) ->
            val document = validDocument().put(key, value)
            assertParseFailure(document.toString(), RemoSignalParseError.INVALID_FIELD, diagnosticField)
        }
    }

    private fun assertParseFailure(json: String, kind: RemoSignalParseError, field: String? = null) {
        val error = assertThrows("Must diagnose $json", RemoSignalParseException::class.java) {
            RemoSignal.parse(json)
        }
        assertEquals("Error kind for $json", kind, error.kind)
        assertEquals("Error field for $json", field, error.field)
    }

    private fun validDocument() = JSONObject(
        "{\"format\":\"us\",\"freq\":38,\"data\":[560,1690]}",
    )
}
