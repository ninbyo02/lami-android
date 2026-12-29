package io.github.ninbyo02.lami.ui.screens.home

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.codex.CodexConversation
import io.github.ninbyo02.lami.skills.payment.LinkTestCommand
import io.github.ninbyo02.lami.skills.payment.LinkTestPaymentClient
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.viewmodels.StrataConnectionSettings
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class LinkTestPaymentInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun explicitConfirmationCreatesOneTestRequestAndDisplaysApproval() {
        val settings = SettingsPreferences(compose.activity.applicationContext)
        val original = runBlocking { settings.legacyServerSettings().codex.connection }
        val actions = CopyOnWriteArrayList<String>()
        val failure = AtomicReference<Throwable?>()
        val report = AtomicReference<String?>()
        var requestId: String? = null
        val conversation = CodexConversation(UUID.randomUUID().toString())
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val url = "http://127.0.0.1:${server.localPort}/v1/"
            val worker = thread(isDaemon = true) {
                try {
                    while (!server.isClosed) {
                        val socket = try { server.accept() } catch (_: SocketException) { break }
                        socket.use {
                            val input = it.getInputStream().bufferedReader(Charsets.UTF_8)
                            check(input.readLine().orEmpty().startsWith("POST /v1/link-test-payment "))
                            val headers = generateSequence { input.readLine()?.takeIf(String::isNotEmpty) }
                                .associate { line -> line.substringBefore(':').lowercase() to line.substringAfter(':').trim() }
                            check(headers["authorization"] == "Bearer link-fixture-key")
                            check(headers["x-lami-conversation"] == conversation.id)
                            check("x-lami-legacy-chat-key" !in headers)
                            val body = CharArray(headers.getValue("content-length").toInt())
                            for (index in body.indices) body[index] = input.read().toChar()
                            val request = JSONObject(String(body))
                            val action = request.getString("action")
                            actions += action
                            val result = when (action) {
                                "setup" -> JSONObject().put("test_mode", true).put("country", "JP")
                                    .put("cards", JSONArray().put(JSONObject().put("id", "card_fixture")
                                        .put("brand", "visa").put("last4", "1234")
                                        .put("is_default", true).put("eligible", true)))
                                    .put("latest", JSONObject.NULL)
                                "create" -> {
                                    check(request.keys().asSequence().toSet() == setOf("action", "request_id", "amount", "card_id"))
                                    val key = request.getString("request_id")
                                    check(UUID.fromString(key).toString() == key && requestId == null)
                                    check(request.getInt("amount") == 100 && request.getString("card_id") == "card_fixture")
                                    requestId = key
                                    receipt(key, "pending_approval", false)
                                }
                                "status" -> {
                                    check(request.getString("request_id") == requestId)
                                    receipt(checkNotNull(requestId), "approved", true)
                                }
                                else -> error("Unexpected Link test action")
                            }.toString().toByteArray(Charsets.UTF_8)
                            it.getOutputStream().apply {
                                write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${result.size}\r\nConnection: close\r\n\r\n".toByteArray())
                                write(result)
                                flush()
                            }
                        }
                    }
                } catch (error: Throwable) {
                    failure.set(error)
                }
            }
            try {
                runBlocking { settings.saveCodexConnectionSettings(StrataConnectionSettings(url, "link-fixture-key")) }
                val client = LinkTestPaymentClient(settings, url) { conversation }
                compose.setContent {
                    MaterialTheme {
                        LinkTestPaymentDialog(LinkTestCommand(100, false), client, { report.set(it) }, {})
                    }
                }
                compose.waitUntil(10_000) {
                    compose.onAllNodesWithTag("linkTestCreate").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("テスト環境 · 実際の請求は発生しません").assertIsDisplayed()
                compose.onNodeWithTag("linkTestCreate").assertIsEnabled()
                assertEquals(listOf("setup"), actions.toList())
                compose.onNodeWithTag("linkTestCreate").performClick()
                compose.waitUntil(15_000) { report.get() != null || failure.get() != null }
                failure.get()?.let { throw AssertionError("Loopback bridge failed", it) }
                assertEquals(listOf("setup", "create", "status"), actions.toList())
                compose.onNodeWithTag("linkTestStatus").assertIsDisplayed()
                assertTrue(checkNotNull(report.get()).contains("承認済み・テスト用決済情報の取得に成功"))
            } finally {
                server.close()
                worker.join(2_000)
                runBlocking { settings.saveCodexConnectionSettings(original) }
            }
        }
    }

    @Test
    fun readsAndDisplaysTheApprovedRealTestRequest() = runBlocking<Unit> {
        assumeTrue("Pass -e reconcileLinkActual true",
            InstrumentationRegistry.getArguments().getString("reconcileLinkActual") == "true")
        val context = compose.activity.applicationContext
        val config = JSONObject(context.filesDir.resolve("reconcile-fixtures/link-actual.json").readText())
        val settings = SettingsPreferences(context)
        val original = settings.legacyServerSettings().codex.connection
        val url = config.getString("baseUrl")
        val report = AtomicReference<String?>()
        try {
            settings.saveCodexConnectionSettings(StrataConnectionSettings(url, config.getString("testKey")))
            val conversation = CodexConversation(UUID.randomUUID().toString()) { config.getString("conversation") }
            val client = LinkTestPaymentClient(settings, url) { conversation }
            val confirmed = client.status(config.getString("requestId"))
            assertEquals(100, confirmed.amount)
            assertEquals("approved", confirmed.status)
            assertTrue(confirmed.credentialVerified)
            compose.setContent {
                MaterialTheme {
                    LinkTestPaymentDialog(LinkTestCommand(100, true), client, { report.set(it) }, {})
                }
            }
            compose.waitUntil(60_000) { report.get() != null }
            compose.onNodeWithTag("linkTestStatus").assertIsDisplayed()
            assertTrue(checkNotNull(report.get()).contains("承認済み・テスト用決済情報の取得に成功"))
        } finally {
            settings.saveCodexConnectionSettings(original)
        }
    }

    private fun receipt(key: String, status: String, verified: Boolean) = JSONObject()
        .put("test_mode", true).put("request_id", key).put("amount", 100).put("currency", "jpy")
        .put("card_id", "card_fixture").put("brand", "visa").put("last4", "1234")
        .put("status", status).put("approval_deadline", System.currentTimeMillis() / 1000 + 120)
        .put("credential_verified", verified)
}
