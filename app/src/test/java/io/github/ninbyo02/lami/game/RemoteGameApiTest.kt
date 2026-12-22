package io.github.ninbyo02.lami.game

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress

class RemoteGameApiTest {
    @Test fun publicHttpIsRejectedBeforeNetwork() {
        assertThrows(IllegalArgumentException::class.java) {
            RemoteGameApi.connect("http://192.168.1.10:8787", "a".repeat(64))
        }
    }

    @Test fun rpcMapsToSharedApiAndDoesNotRetry() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val session = "11111111-1111-1111-1111-111111111111"
        val token = "a".repeat(64)
        val ops = mutableListOf<String>()
        server.createContext("/v1/game") { exchange ->
            val body = JsonParser.parseString(exchange.requestBody.bufferedReader().readText()).asJsonObject
            val op = body.get("op").asString
            ops.add(op)
            val valid = exchange.requestHeaders.getFirst("Authorization") == "Bearer $token" &&
                (op == "connect" || body.get("session").asString == session)
            val value = when (op) {
                "connect" -> """{"protocol":1,"session":"$session"}"""
                "observe" -> """{"connected":true,"state":{}}"""
                "getCapabilities", "getEvents" -> "[]"
                "execute" -> body.get("id").toString()
                "getActionStatus" -> """{"status":"succeeded"}"""
                "cancel", "close" -> "true"
                else -> "null"
            }
            val bytes = """{"result":$value}""".toByteArray()
            exchange.sendResponseHeaders(if (valid) 200 else 401, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            RemoteGameApi.connect("http://127.0.0.1:${server.address.port}", token).use { api ->
                assertTrue(api.observe().get("connected").asBoolean)
                assertEquals(0, api.getCapabilities().size())
                val id = api.execute("move", JsonObject())
                assertEquals("succeeded", api.getActionStatus(id)?.get("status")?.asString)
                assertTrue(api.cancel(id))
                assertEquals(0, api.getEvents().size())
            }
            assertEquals(listOf("connect","observe","getCapabilities","execute","getActionStatus","cancel","getEvents","close"), ops)
        } finally { server.stop(0) }
    }
}
