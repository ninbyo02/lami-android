package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/** Contract assertions for formatted diagnostic output. Missing and repeated keys are failures. */
internal class DiagnosticFields private constructor(private val values: Map<String, String>) {
    operator fun get(key: String): String =
        values[key] ?: throw AssertionError("Missing diagnostic key: $key")

    fun assertValue(key: String, expected: String) {
        assertEquals("Diagnostic value for $key", expected, this[key])
    }

    fun assertAbsent(key: String) {
        assertFalse("Unexpected diagnostic key: $key", values.containsKey(key))
    }

    fun assertNonBlank(key: String) {
        assertTrue("Empty diagnostic value for $key", this[key].isNotBlank())
    }

    companion object {
        private val keyPattern = Regex("[A-Za-z_][A-Za-z0-9_]*")
        private val routeKeyPattern = Regex(" ([A-Za-z_][A-Za-z0-9_]*)=")

        fun parse(text: String): DiagnosticFields {
            val values = linkedMapOf<String, String>()
            if (text.startsWith("LOCAL_ROUTE_DIAG ")) {
                // The route trace is space-delimited. Compact reports and summaries use one field per line.
                val keys = routeKeyPattern.findAll(text).toList()
                assertTrue("Missing route diagnostic fields", keys.isNotEmpty())
                assertEquals("Invalid content before route fields", "LOCAL_ROUTE_DIAG".length, keys.first().range.first)
                keys.forEachIndexed { index, match ->
                    val end = keys.getOrNull(index + 1)?.range?.first ?: text.length
                    values.addField(match.groupValues[1], text.substring(match.range.last + 1, end))
                }
            } else {
                text.lineSequence().forEach { line ->
                    if (line.isBlank() || (line.startsWith("[DEV診断: ") && line.endsWith("]"))) {
                        return@forEach
                    }
                    val separator = line.indexOf('=')
                    assertTrue("Expected a diagnostic key=value line: $line", separator > 0)
                    val key = line.substring(0, separator)
                    assertTrue("Invalid diagnostic key: $key", keyPattern.matches(key))
                    values.addField(key, line.substring(separator + 1))
                }
            }
            assertTrue("Missing diagnostic fields", values.isNotEmpty())
            return DiagnosticFields(values)
        }

        private fun MutableMap<String, String>.addField(key: String, value: String) {
            assertFalse("Duplicate diagnostic key: $key", containsKey(key))
            put(key, value)
        }
    }
}
