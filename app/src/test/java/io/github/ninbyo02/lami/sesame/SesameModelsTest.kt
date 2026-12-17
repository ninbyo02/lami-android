package io.github.ninbyo02.lami.sesame

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SesameModelsTest {
    private val now = 1_700_000_000_000L
    private val uuid = "12345678-90ab-cdef-1234-567890abcdef"

    @Test
    fun `cloud shadow freshness requires recent device and fetch times`() {
        val snapshot = snapshot(now - 60_000, now)
        assertTrue(snapshot.isFresh(now))
        assertFalse(snapshot.isFresh(now + 1))
        assertFalse(snapshot(null, now).isFresh(now))
        assertFalse(snapshot(now, now - 60_001).isFresh(now))
        assertFalse(snapshot(now, now).isFresh(now, -1))
        assertFalse(snapshot(now, now).isFresh(-1))
    }

    @Test
    fun `clock skew is limited to five seconds without overflow`() {
        assertTrue(snapshot(now + 5_000, now).isFresh(now))
        assertFalse(snapshot(now + 5_001, now).isFresh(now))
        assertFalse(snapshot(now, now + 5_001).isFresh(now))
        assertFalse(snapshot(Long.MAX_VALUE, now).isFresh(now))
        assertFalse(snapshot(-1, now).isFresh(now))
        assertFalse(snapshot(0, 0).isFresh(Long.MAX_VALUE))
    }

    @Test
    fun `UUID accepts canonical case variants but cannot inject a path or host`() {
        assertEquals("12345678-90AB-CDEF-1234-567890ABCDEF", normalizeSesameDeviceId("  " + uuid + "  "))
        listOf(
            "1-2-3-4-5",
            uuid + "/cmd",
            uuid + "?target=other",
            "https://example.invalid/" + uuid,
            "12345678-90ab-cdef-1234-567890abcdeg",
        ).forEach { assertNull(normalizeSesameDeviceId(it)) }
    }

    @Test
    fun `read only configuration needs an API key but not a signing key`() {
        val readOnly = config()
        assertNull(validateSesameConfig(readOnly))
        assertFalse(readOnly.registration().canOperate)
        assertEquals("玄関", readOnly.registration().name)
        assertEquals(uuid.uppercase(), readOnly.registration().deviceId)
        assertEquals("test-revision", readOnly.registration().revision)
        val withSigningKey = config(secret = "2b7e151628aed2a6abf7158809cf4f3c")
        assertNull(validateSesameConfig(withSigningKey))
        assertTrue(withSigningKey.registration().canOperate)
    }

    @Test
    fun `configuration rejects malformed keys and control characters`() {
        assertNotNull(validateSesameConfig(config(apiKey = "")))
        assertNotNull(validateSesameConfig(config(apiKey = "key value")))
        assertNotNull(validateSesameConfig(config(apiKey = "key\nvalue")))
        assertNotNull(validateSesameConfig(config(apiKey = "a".repeat(513))))
        assertNotNull(validateSesameConfig(config(secret = "not-hex")))
        assertNotNull(validateSesameConfig(config(name = "a".repeat(81))))
        assertNotNull(validateSesameConfig(config(name = "玄関\n名前")))
    }

    @Test
    fun `config string representation never includes credentials or device details`() {
        val apiKey = "test-only-api-key"
        val secret = "2b7e151628aed2a6abf7158809cf4f3c"
        val text = config(apiKey = apiKey, secret = secret).toString()
        assertTrue(text.contains("redacted"))
        assertFalse(text.contains(apiKey))
        assertFalse(text.contains(secret))
        assertFalse(text.contains(uuid))
        assertFalse(text.contains("玄関"))
    }

    private fun config(
        name: String = " 玄関 ",
        apiKey: String = "test-only-api-key",
        secret: String = "",
    ) = SesameConfig(name, uuid, apiKey, secret, "test-revision")

    private fun snapshot(observedAtMs: Long?, receivedAtMs: Long) =
        SesameSnapshot(SesameLockState.LOCKED, 90, 5.9, observedAtMs, receivedAtMs)
}
