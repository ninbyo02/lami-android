package io.github.ninbyo02.lami.mcp

import com.google.gson.JsonObject
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class McpClientTest {
    private data class Sent(val message: JsonObject, val id: Int?, val version: String?, val session: String?)

    private class Transcript(private val replies: MutableList<McpWireReply>) : McpTransport {
        val sent = mutableListOf<Sent>()
        var closed = false
        override suspend fun post(message: JsonObject, requestId: Int?, version: String?, sessionId: String?): McpWireReply {
            check(!closed)
            sent += Sent(message, requestId, version, sessionId)
            return replies.removeAt(0)
        }
        override fun close() { closed = true }
    }

    private fun reply(json: String, session: String? = null) =
        McpWireReply(parseMcpJsonObject(json), session)

    private fun list(vararg names: String): McpWireReply = reply(
        """{"tools":[${names.joinToString(",") { """{"name":"$it","inputSchema":{"type":"object"}}""" }}]}"""
    )

    private fun initialize() = reply(
        """{"protocolVersion":"2025-11-25","capabilities":{"tools":{}},"serverInfo":{"name":"test","version":"1"}}""",
        "test-session",
    )

    private suspend fun rejected(block: suspend () -> Unit) {
        try {
            block()
            fail("Expected rejection")
        } catch (_: McpFailure) {
            // Deliberately fail closed.
        }
    }

    @Test fun genericHandshakeAndExplicitSingleUseApproval() = runTest {
        val wire = Transcript(mutableListOf(initialize(), McpWireReply(null),
            list("custom_write"), reply("""{"content":[]}""")))
        val client = McpClient(McpEndpoint.create(McpService.CUSTOM, "https://example.org/mcp"), wire) { 0L }
        assertEquals(listOf("custom_write"), client.connect().map { it.name })
        assertEquals(listOf("initialize", "notifications/initialized", "tools/list"), wire.sent.map { it.message.string("method") })
        assertEquals("test-session", wire.sent[1].session)
        assertEquals("2025-11-25", wire.sent[2].version)
        val review = client.prepare("custom_write", """{ "content": "user approved" }""")
        assertEquals(McpEffect.UNVERIFIED, review.tool.effect)
        assertEquals(3, wire.sent.size)
        client.execute(review)
        assertEquals("tools/call", wire.sent.last().message.string("method"))
        assertEquals(review.arguments, wire.sent.last().message.getAsJsonObject("params").getAsJsonObject("arguments").toString())
        rejected { client.execute(review) }
        assertEquals(4, wire.sent.size)
        client.close()
        assertTrue(wire.closed)
    }

    @Test fun googleUsesOfficialStatelessModeAndStrictAllowlist() = runTest {
        val endpoint = McpEndpoint.create(McpService.DRIVE, "https://ignored.example/mcp")
        assertEquals("https://drivemcp.googleapis.com/mcp/v1", endpoint.url.toString())
        val wire = Transcript(mutableListOf(list("search_files", "create_file", "share_file", "delete_file", "unknown")))
        val client = McpClient(endpoint, wire) { 0L }
        assertEquals(listOf("search_files", "create_file"), client.connect().map { it.name })
        assertEquals("tools/list", wire.sent.single().message.string("method"))
        assertEquals(MCP_STATELESS_PROTOCOL, wire.sent.single().version)
        val meta = wire.sent.single().message.getAsJsonObject("params").getAsJsonObject("_meta")
        assertEquals(MCP_STATELESS_PROTOCOL, meta.string("io.modelcontextprotocol/protocolVersion"))
        assertEquals(McpEffect.WRITE, client.prepare("create_file", "{}").tool.effect)
        rejected { client.prepare("share_file", "{}") }
        assertEquals(1, wire.sent.size)
    }

    @Test fun rejectsUnsafeAndGoogleRestEndpoints() = runTest {
        for (url in listOf("http://example.org/mcp", "https://u:p@example.org/mcp", "https://example.org/mcp?key=value",
            "https://example.org/mcp#secret", "https://www.googleapis.com/drive/v3", "https://drivemcp.googleapis.com/mcp/v1")) {
            rejected { McpEndpoint.create(McpService.CUSTOM, url) }
        }
    }

    @Test fun expiryRejectionAndDisconnectNeverDispatch() = runTest {
        var now = 0L
        val wire = Transcript(mutableListOf(list("read_doc")))
        val client = McpClient(McpEndpoint.create(McpService.DOCS), wire) { now }
        client.connect()
        val old = client.prepare("read_doc", "{}")
        val current = client.prepare("read_doc", """{"id":"one"}""")
        rejected { client.execute(old) }
        // A stale approval fails closed and invalidates the pending one as well.
        rejected { client.execute(current) }
        val expiry = client.prepare("read_doc", "{}")
        now += McpClient.APPROVAL_MS
        rejected { client.execute(expiry) }
        val denied = client.prepare("read_doc", "{}")
        client.reject(denied)
        rejected { client.execute(denied) }
        rejected { client.prepare("read_doc", "[]") }
        val stopped = client.prepare("read_doc", "{}")
        client.close()
        rejected { client.execute(stopped) }
        assertEquals(1, wire.sent.size)
    }

    @Test fun paginatedCatalogueAndDuplicateCursorFailClosed() = runTest {
        val page = reply("""{"tools":[{"name":"read_doc","inputSchema":{"type":"object"}}],"nextCursor":"next"}""")
        val wire = Transcript(mutableListOf(page, reply("""{"tools":[],"nextCursor":"next"}""")))
        val client = McpClient(McpEndpoint.create(McpService.DOCS), wire) { 0L }
        rejected { client.connect() }
        assertEquals("next", wire.sent[1].message.getAsJsonObject("params").string("cursor"))
        assertTrue(wire.closed)
        rejected { client.prepare("read_doc", "{}") }
    }

    @Test fun validatesResponseIdAndNeverGrantsServerElicitation() = runTest {
        assertEquals("ok", decodeEnvelope("""{"jsonrpc":"2.0","id":1,"result":{"value":"ok"}}""", 1)?.string("value"))
        rejected { decodeEnvelope("""{"jsonrpc":"2.0","id":2,"result":{}}""", 1) }
        rejected { decodeEnvelope("""{"jsonrpc":"2.0","id":1,"method":"elicitation/create","params":{}}""", 1) }
        rejected { decodeEnvelope("""{"jsonrpc":"2.0","id":1,"error":{"code":-1,"message":"private data"}}""", 1) }
    }

    @Test fun streamEndsOnlyAtCompleteMatchingMessage() = runTest {
        val stream = ": pulse\r\n\r\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\"}\n\n" +
            "data: {\"jsonrpc\":\"2.0\",\n" +
            "data: \"id\":1,\"result\":{\"done\":true}}\n\n"
        assertTrue(readMcpEventStream(stream.byteInputStream(), 1).get("done").asBoolean)
        rejected { readMcpEventStream(stream.removeSuffix("\n").byteInputStream(), 1) }
        rejected { readMcpEventStream(ByteArray(513 * 1024) { 'x'.code.toByte() }.inputStream(), 1) }
    }

    @Test fun strictJsonRejectsDuplicateKeysUnquotedKeysAndDeepNesting() = runTest {
        rejected { parseMcpObject("""{"a":1,"a":2}""") }
        rejected { parseMcpObject("""{a:1}""") }
        rejected { parseMcpObject("""{"a":1} {}""") }
        rejected { parseMcpObject("{\"a\":" + "[".repeat(70) + "0" + "]".repeat(70) + "}") }
        assertEquals("one", parseMcpObject("""{"a":"one"}""").string("a"))
    }

    private fun googleChallenge() = reply("""
        {"resultType":"input_required","requestState":"opaque-binding",
         "inputRequests":{"approval_choice":{"method":"elicitation/create","params":{
           "mode":"form","message":"Review this event",
           "requestedSchema":{"type":"object","required":["approval_choice"],"properties":{
             "approval_choice":{"type":"string","title":"Allow?","enum":["ALLOW_ONCE","ALLOW_TOOL_ALWAYS","DENY_ONCE"]}
           }}
         }}}}
    """.trimIndent())

    @Test fun googleReadOnlyCatalogueCannotPrepareWrites() = runTest {
        val wire = Transcript(mutableListOf(list("search_files", "create_file")))
        val client = McpClient(McpEndpoint.create(McpService.DRIVE, allowWrites = false), wire) { 0L }
        assertEquals(listOf("search_files"), client.connect().map { it.name })
        rejected { client.prepare("create_file", "{}") }
        assertEquals(1, wire.sent.size)
        assertTrue(McpService.DRIVE.googleScopes(true).single().endsWith("/drive.file"))
        assertTrue(McpService.DRIVE.googleScopes(false).all { it.endsWith(".readonly") })
        assertTrue(McpService.CUSTOM.googleScopes(true).isEmpty())
    }

    @Test fun genericStatelessProtocolUsesMetadataButNeverClaimsElicitation() = runTest {
        val wire = Transcript(mutableListOf(list("custom_tool"), reply("""{"resultType":"complete","content":[]}""")))
        val endpoint = McpEndpoint.create(McpService.CUSTOM, "https://example.org/mcp", customStateless = true)
        val client = McpClient(endpoint, wire) { 0L }
        assertEquals(listOf("custom_tool"), client.connect().map { it.name })
        client.execute(client.prepare("custom_tool", "{}"))
        assertEquals(listOf("tools/list", "tools/call"), wire.sent.map { it.message.string("method") })
        for (sent in wire.sent) {
            assertEquals(MCP_STATELESS_PROTOCOL, sent.version)
            assertEquals(null, sent.session)
            val meta = sent.message.getAsJsonObject("params").getAsJsonObject("_meta")
            assertEquals(MCP_STATELESS_PROTOCOL, meta.string("io.modelcontextprotocol/protocolVersion"))
            assertFalse(meta.getAsJsonObject("io.modelcontextprotocol/clientCapabilities").has("elicitation"))
        }
    }

    @Test fun googleApprovalResumesOnlyIdenticalArgumentsAndOpaqueState() = runTest {
        val wire = Transcript(mutableListOf(list("create_event"), googleChallenge(),
            reply("""{"resultType":"complete","content":[]}""")))
        val client = McpClient(McpEndpoint.create(McpService.CALENDAR), wire) { 0L }
        client.connect()
        val approval = client.prepare("create_event", """{"summary":"meeting"}""")
        var reviews = 0
        client.execute(approval) {
            reviews++
            assertEquals(2, wire.sent.size)
            assertEquals("Review this event", it.message)
            McpGoogleDecision.ALLOW_ONCE
        }
        assertEquals(1, reviews)
        val first = wire.sent[1].message.getAsJsonObject("params")
        val resumed = wire.sent[2].message.getAsJsonObject("params")
        assertEquals(first.get("arguments"), resumed.get("arguments"))
        assertEquals(first.get("name"), resumed.get("name"))
        assertEquals("opaque-binding", resumed.string("requestState"))
        assertEquals("ALLOW_ONCE", resumed.getAsJsonObject("inputResponses")
            .getAsJsonObject("approval_choice").getAsJsonObject("content").string("approval_choice"))
        rejected { client.execute(approval) }
    }

    @Test fun googleApprovalDefaultsToCancellationAndDoesNotAllowPermanently() = runTest {
        val wire = Transcript(mutableListOf(list("create_event"), googleChallenge(),
            reply("""{"resultType":"complete","isError":true,"content":[]}""")))
        val client = McpClient(McpEndpoint.create(McpService.CALENDAR), wire) { 0L }
        client.connect()
        assertTrue(client.execute(client.prepare("create_event", "{}")).get("isError").asBoolean)
        val response = wire.sent.last().message.getAsJsonObject("params")
            .getAsJsonObject("inputResponses").getAsJsonObject("approval_choice")
        assertEquals("cancel", response.string("action"))
        assertFalse(response.has("content"))
    }

    @Test fun malformedChallengeNeverResumes() = runTest {
        val wire = Transcript(mutableListOf(list("create_event"),
            reply("""{"resultType":"input_required","requestState":"x","inputRequests":{}}""")))
        val client = McpClient(McpEndpoint.create(McpService.CALENDAR), wire) { 0L }
        client.connect()
        rejected { client.execute(client.prepare("create_event", "{}")) { McpGoogleDecision.ALLOW_ONCE } }
        assertEquals(2, wire.sent.size)
        assertTrue(wire.closed)
    }

    @Test fun chatRoutingRequiresExplicitMcpCommand() {
        assertEquals(McpService.DRIVE, mcpChatIntent("MCPでGoogleドライブを開いて"))
        assertEquals(McpService.CALENDAR, mcpChatIntent("/mcp Google Calendar"))
        assertEquals(McpService.CUSTOM, mcpChatIntent("/mcp custom"))
        assertEquals(null, mcpChatIntent("Googleドライブを開いて"))
        assertEquals(null, mcpChatIntent("MCPとは何ですか"))
    }

    @Test fun chatDraftSuggestsOnlyBoundedExplicitReadOperations() {
        val today = java.time.LocalDate.of(2026, 12, 17)
        val calendar = requireNotNull(mcpChatDraft("MCPでGoogleカレンダーの明日の予定を教えて", today))
        assertEquals("list_events", calendar.toolName)
        val eventArgs = parseMcpObject(calendar.arguments)
        assertEquals("2026-12-18T00:00:00", eventArgs.string("startTime"))
        assertEquals("2026-12-19T00:00:00", eventArgs.string("endTime"))
        val drive = requireNotNull(mcpChatDraft("MCPでGoogleドライブ「資料」を検索", today))
        assertEquals("search_files", drive.toolName)
        val fileArgs = parseMcpObject(drive.arguments)
        assertEquals("title contains '資料' and trashed = false", fileArgs.string("query"))
        assertTrue(fileArgs.get("excludeContentSnippets").asBoolean)
        assertEquals(null, mcpChatDraft("今日の予定を教えて", today))
        assertEquals(null, mcpChatDraft("MCPでGoogleドライブのファイルを削除", today)?.toolName)
    }

    @Test fun toolErrorIsNotAutomaticallyRetried() = runTest {
        val wire = Transcript(mutableListOf(list("create_event"), reply("""{"isError":true,"content":[]}""")))
        val client = McpClient(McpEndpoint.create(McpService.CALENDAR), wire) { 0L }
        client.connect()
        val review = client.prepare("create_event", "{}")
        assertTrue(client.execute(review).get("isError").asBoolean)
        assertEquals(2, wire.sent.size)
        rejected { client.execute(review) }
        assertFalse(wire.closed)
    }
}
