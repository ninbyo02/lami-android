package io.github.ninbyo02.lami.sesame

import com.google.gson.JsonParser
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SesameApiClientTest {
    private val now = 1_700_000_000_000L
    private val uuid = "12345678-90ab-cdef-1234-567890abcdef"
    private val apiKey = "test-only-api-key"
    private val publicTestKey = "2b7e151628aed2a6abf7158809cf4f3c"

    @Test
    fun `status reads use only the fixed official endpoint and do not need a secret`() = runTest {
        val factory = FakeSesameCalls(
            body = """{"CHSesame2Status":"locked","timestamp":1700000000}""",
            date = "Tue, 14 Nov 2023 22:13:22 GMT",
        )
        val status = api(factory, StandardTestDispatcher(testScheduler)).getStatus(config())
        val request = factory.calls.single().request()
        assertEquals("GET", request.method)
        assertEquals("https", request.url.scheme)
        assertEquals("app.candyhouse.co", request.url.host)
        assertEquals("/api/sesame2/12345678-90AB-CDEF-1234-567890ABCDEF", request.url.encodedPath)
        assertEquals(apiKey, request.header("x-api-key"))
        assertNull(request.body)
        assertNull(request.url.query)
        assertEquals(SesameLockState.LOCKED, status.lockState)
        assertEquals(now, status.observedAtMs)
        assertEquals(now, status.receivedAtMs)
        assertEquals(now + 2_000L, status.serverDateMs)
    }

    @Test
    fun `lock and unlock send one shot commands with full MAC and fixed LAMI history`() = runTest {
        val factory = FakeSesameCalls(code = 202, body = "")
        val api = api(factory, StandardTestDispatcher(testScheduler))
        for (action in SesameAction.entries) {
            api.sendCommand(config(publicTestKey), action)
            val request = factory.calls.last().request()
            assertEquals("POST", request.method)
            assertEquals("https", request.url.scheme)
            assertEquals("app.candyhouse.co", request.url.host)
            assertEquals("/api/sesame2/12345678-90AB-CDEF-1234-567890ABCDEF/cmd", request.url.encodedPath)
            assertTrue(request.body!!.isOneShot())
            val buffer = Buffer()
            request.body!!.writeTo(buffer)
            val payload = JsonParser().parse(buffer.readUtf8()).asJsonObject
            assertEquals(setOf("cmd", "history", "sign"), payload.keySet())
            assertEquals(action.command, payload["cmd"].asInt)
            assertEquals("TEFNSQ==", payload["history"].asString)
            val signature = payload["sign"].asString
            assertTrue(signature.matches(Regex("[0-9a-f]{32}")))
            assertEquals(SesameCmac.sign(publicTestKey, now / 1_000), signature)
            assertFalse(payload.toString().contains(publicTestKey))
            assertFalse(payload.toString().contains(apiKey))
        }
        assertEquals(2, factory.calls.size)
        assertEquals(82, SesameAction.LOCK.command)
        assertEquals(83, SesameAction.UNLOCK.command)
    }

    @Test
    fun `any command 2xx is acceptance with no success body dependency`() = runTest {
        val factory = FakeSesameCalls(code = 204, body = "not-json")
        api(factory, StandardTestDispatcher(testScheduler)).sendCommand(config(publicTestKey), SesameAction.LOCK)
        assertEquals(1, factory.calls.size)
    }

    @Test
    fun `readonly configuration and malformed UUID cannot send a request`() = runTest {
        val factory = FakeSesameCalls()
        val api = api(factory, StandardTestDispatcher(testScheduler))
        expectApiFailure { api.sendCommand(config(), SesameAction.UNLOCK) }
        expectApiFailure {
            api.getStatus(SesameConfig("玄関", uuid + "/cmd", apiKey))
        }
        assertTrue(factory.calls.isEmpty())
    }

    @Test
    fun `failed and redirected commands are never retried and errors do not expose response data`() = runTest {
        for (code in listOf(307, 401, 403, 429, 503)) {
            val sensitiveBody = "response-" + apiKey + "-" + publicTestKey
            val factory = FakeSesameCalls(code = code, body = sensitiveBody)
            val failure = expectApiFailure {
                api(factory, StandardTestDispatcher(testScheduler)).sendCommand(config(publicTestKey), SesameAction.UNLOCK)
            }
            assertEquals(1, factory.calls.size)
            assertNull(failure.cause)
            assertFalse(failure.toString().contains(apiKey))
            assertFalse(failure.toString().contains(publicTestKey))
            assertFalse(failure.toString().contains(sensitiveBody))
        }
    }

    @Test
    fun `transport exceptions are sanitized and a command is not replayed`() = runTest {
        val factory = FakeSesameCalls(failure = IOException("headers:" + apiKey + " body:" + publicTestKey))
        val failure = expectApiFailure {
            api(factory, StandardTestDispatcher(testScheduler)).sendCommand(config(publicTestKey), SesameAction.LOCK)
        }
        assertEquals(1, factory.calls.size)
        assertNull(failure.cause)
        assertFalse(failure.toString().contains(apiKey))
        assertFalse(failure.toString().contains(publicTestKey))
    }

    @Test
    fun `cancellation cancels the HTTP call and a late response is closed`() = runTest {
        val factory = FakeSesameCalls(autoRespond = false)
        val api = api(factory, StandardTestDispatcher(testScheduler))
        val job = launch { api.getStatus(config()) }
        runCurrent()
        val call = factory.calls.single()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertTrue(call.isCanceled())
        val body = CloseTrackingBody()
        call.complete(body)
        assertTrue(body.closed)
        assertEquals(1, factory.calls.size)
    }

    @Test
    fun `status body size is bounded and invalid JSON never leaks body details`() = runTest {
        for (body in listOf(" ".repeat(65_537), "malformed-" + apiKey)) {
            val factory = FakeSesameCalls(body = body)
            val failure = expectApiFailure { api(factory, StandardTestDispatcher(testScheduler)).getStatus(config()) }
            assertNull(failure.cause)
            assertFalse(failure.toString().contains(apiKey))
        }
    }

    @Test
    fun `default HTTP policy has finite limits with retries and redirects disabled`() {
        val client = createSesameHttpClient()
        assertFalse(client.retryOnConnectionFailure)
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertTrue(client.callTimeoutMillis in 1..10_000)
        assertTrue(client.connectTimeoutMillis in 1..10_000)
        assertTrue(client.readTimeoutMillis in 1..10_000)
        assertTrue(client.writeTimeoutMillis in 1..10_000)
    }

    @Test
    fun `status parser accepts seconds or milliseconds and preserves explicit wifi offline`() {
        val seconds = parseSesameSnapshot(
            """{"CHSesame2Status":"unlocked","batteryPercentage":90,"batteryVoltage":5.9,"timestamp":1700000000,"wm2State":false}""",
            now,
        )
        val milliseconds = parseSesameSnapshot("""{"CHSesame2Status":"moved","timestamp":"1700000000000","wm2State":true}""", now)
        assertEquals(SesameLockState.UNLOCKED, seconds.lockState)
        assertEquals(90, seconds.batteryPercent)
        assertEquals(5.9, seconds.batteryVoltage!!, 0.0)
        assertEquals(now, seconds.observedAtMs)
        assertEquals(false, seconds.wifiConnected)
        assertEquals(SesameLockState.MOVED, milliseconds.lockState)
        assertEquals(now, milliseconds.observedAtMs)
        assertEquals(true, milliseconds.wifiConnected)
    }

    @Test
    fun `status parser never coerces booleans numbers or unknown state into safe current values`() {
        val result = parseSesameSnapshot(
            """{"CHSesame2Status":true,"batteryPercentage":"100","batteryVoltage":"6.0","timestamp":false,"wm2State":"true"}""",
            now,
        )
        assertEquals(SesameLockState.UNKNOWN, result.lockState)
        assertNull(result.batteryPercent)
        assertNull(result.batteryVoltage)
        assertNull(result.observedAtMs)
        assertNull(result.wifiConnected)
        assertFalse(result.isFresh(now))
        assertEquals(SesameLockState.UNKNOWN, parseSesameSnapshot("""{"CHSesame2Status":"future-state"}""", now).lockState)
        assertNull(parseSesameSnapshot("{}", now).wifiConnected)
    }

    @Test
    fun `invalid battery and timestamp values remain unknown rather than being clamped`() {
        for (battery in listOf("-1", "101", "2.5", "1e309")) {
            assertNull(parseSesameSnapshot("""{"batteryPercentage":""" + battery + "}", now).batteryPercent)
        }
        for (voltage in listOf("-0.1", "100", "1e309")) {
            assertNull(parseSesameSnapshot("""{"batteryVoltage":""" + voltage + "}", now).batteryVoltage)
        }
        for (timestamp in listOf("null", "-1", "0", "1700000000.5", "9223372036854775807", "1e309", "\"\"")) {
            val parsed = parseSesameSnapshot("""{"timestamp":""" + timestamp + "}", now)
            assertNull(parsed.observedAtMs)
            assertFalse(parsed.isFresh(now))
        }
        assertFalse(parseSesameSnapshot("""{"timestamp":1700000006000}""", now).isFresh(now))
    }

    @Test
    fun `malformed documents and duplicate status fields are rejected`() = runTest {
        for (document in listOf(
            "[]",
            "{} {}",
            """{"CHSesame2Status":"locked","CHSesame2Status":"unlocked"}""",
            """{"timestamp":1700000000,}""",
        )) {
            val failure = expectApiFailure { parseSesameSnapshot(document, now) }
            assertNull(failure.cause)
        }
    }

    private fun config(secret: String = "") = SesameConfig("玄関", uuid, apiKey, secret, "test-revision")

    private fun api(factory: Call.Factory, dispatcher: CoroutineDispatcher) =
        SesameApiClient(factory, { now }, dispatcher)

    private suspend fun expectApiFailure(block: suspend () -> Unit): SesameApiException {
        try {
            block()
        } catch (expected: SesameApiException) {
            return expected
        }
        fail("Expected SesameApiException")
        error("unreachable")
    }
}

/** An in-memory transport: executing real network I/O is deliberately unsupported. */
private class FakeSesameCalls(
    private val code: Int = 200,
    private val body: String = "{}",
    private val failure: IOException? = null,
    private val autoRespond: Boolean = true,
    private val date: String? = null,
) : Call.Factory {
    val calls = mutableListOf<FakeSesameCall>()

    override fun newCall(request: Request): Call =
        FakeSesameCall(request, code, body, failure, autoRespond, date).also(calls::add)
}

private class FakeSesameCall(
    private val originalRequest: Request,
    private val code: Int,
    private val body: String,
    private val failure: IOException?,
    private val autoRespond: Boolean,
    private val date: String?,
) : Call {
    private var executed = false
    private var cancelled = false
    private var callback: Callback? = null

    override fun request() = originalRequest
    override fun execute(): Response = error("Network I/O is forbidden in this fake")
    override fun enqueue(responseCallback: Callback) {
        check(!executed)
        executed = true
        callback = responseCallback
        if (!autoRespond) return
        if (failure != null) responseCallback.onFailure(this, failure)
        else complete(body.toResponseBody("application/json".toMediaType()))
    }

    fun complete(responseBody: ResponseBody) {
        callback!!.onResponse(
            this,
            Response.Builder().request(originalRequest).protocol(Protocol.HTTP_1_1)
                .code(code).message("Fake response").body(responseBody)
                .apply { date?.let { header("Date", it) } }
                .build(),
        )
    }

    override fun cancel() { cancelled = true }
    override fun isExecuted() = executed
    override fun isCanceled() = cancelled
    override fun timeout() = Timeout()
    override fun clone(): Call = FakeSesameCall(originalRequest, code, body, failure, autoRespond, date)
}

private class CloseTrackingBody : ResponseBody() {
    var closed = false
    private val bufferedSource = object : ForwardingSource(Buffer().writeUtf8("{}")) {
        override fun close() { closed = true; super.close() }
    }.buffer()

    override fun contentType() = "application/json".toMediaType()
    override fun contentLength() = 2L
    override fun source(): BufferedSource = bufferedSource
}
