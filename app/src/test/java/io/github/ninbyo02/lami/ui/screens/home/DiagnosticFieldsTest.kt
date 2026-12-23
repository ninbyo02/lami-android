package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DiagnosticFieldsTest {
    @Test
    fun `line fields preserve the complete value including spaces and equals signs`() {
        val fields = DiagnosticFields.parse(
            "[DEV診断: sample]\r\nselected_backend=CPU\r\npayload=other_key=value with spaces\r\nempty=\r\n",
        )

        fields.assertValue("selected_backend", "CPU")
        fields.assertValue("payload", "other_key=value with spaces")
        fields.assertValue("empty", "")
        fields.assertAbsent("other_key")
    }

    @Test
    fun `similar keys and prefix values cannot satisfy a required field`() {
        val fields = DiagnosticFields.parse("previous_selected_backend=CPU\npayload=selected_backend=CPU")
        val missing = assertThrows(AssertionError::class.java) {
            fields.assertValue("selected_backend", "CPU")
        }
        assertEquals("Missing diagnostic key: selected_backend", missing.message)

        val longerValue = DiagnosticFields.parse("selected_backend=CPU_extra")
        assertThrows(AssertionError::class.java) {
            longerValue.assertValue("selected_backend", "CPU")
        }
    }

    @Test
    fun `repeated keys are rejected even when both values agree`() {
        for (secondValue in listOf("true", "false")) {
            val failure = assertThrows(AssertionError::class.java) {
                DiagnosticFields.parse("api_available=true\napi_available=$secondValue")
            }
            assertEquals("Duplicate diagnostic key: api_available", failure.message)
        }
    }

    @Test
    fun `missing and incorrect API availability values are rejected`() {
        for (text in listOf("other_api_available=true", "api_available=false", "api_available=")) {
            assertThrows(AssertionError::class.java) {
                DiagnosticFields.parse(text).assertValue("api_available", "true")
            }
        }
    }

    @Test
    fun `route trace fields also use exact keys and detect repeats`() {
        val fields = DiagnosticFields.parse(
            "LOCAL_ROUTE_DIAG previous_selected_backend=GPU selected_backend=CPU payload=shape=1:2",
        )
        fields.assertValue("selected_backend", "CPU")
        fields.assertValue("payload", "shape=1:2")

        val duplicate = assertThrows(AssertionError::class.java) {
            DiagnosticFields.parse("LOCAL_ROUTE_DIAG selected_backend=CPU selected_backend=GPU")
        }
        assertEquals("Duplicate diagnostic key: selected_backend", duplicate.message)
    }
}
