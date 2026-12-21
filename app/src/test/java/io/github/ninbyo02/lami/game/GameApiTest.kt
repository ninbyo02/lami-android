package io.github.ninbyo02.lami.game

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.github.ninbyo02.lami.util.LoopbackHtmlServer
import java.io.File
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class GameApiTest {
    private val id = "test-client-0123456789"
    private fun json(source: String) = JsonParser.parseString(source).asJsonObject
    private fun connect(game: HtmlGameSession) = game.browserRequest(json(
        """{"op":"connect","client":"$id","capabilities":[{"name":"move","description":"Move"}]}"""))
    private fun poll(game: HtmlGameSession) = game.browserRequest(json(
        """{"op":"poll","client":"$id","observation":{"x":2},"events":[{"type":"move"}]}"""))
    private fun status(game: GameApi, action: String) = game.getActionStatus(action)!!.get("status").asString

    @Test fun discoveryDispatchObservationResultAndEvents() {
        HtmlGameSession().use { game ->
            connect(game)
            assertEquals("move", game.getCapabilities()[0].asJsonObject.get("name").asString)
            val tools = GameAgentTools(game)
            val action = tools.invoke("execute", json("""{"action":"move","arguments":{"direction":"right"}}""")) as String
            val dispatched = poll(game).getAsJsonObject("action")
            assertEquals(action, dispatched.get("id").asString)
            assertEquals("right", dispatched.getAsJsonObject("arguments").get("direction").asString)
            assertFalse(poll(game).has("action"))
            assertEquals(2, game.observe().getAsJsonObject("state").get("x").asInt)
            assertEquals(2, game.getEvents().size())
            game.browserRequest(json("""{"op":"complete","client":"$id","id":"$action","status":"succeeded","result":{"x":2}}"""))
            assertEquals("succeeded", status(game, action))
        }
    }

    @Test fun rejectsUnknownActionsConcurrentActionsAndOtherTabsAndSupportsCancellation() {
        HtmlGameSession().use { game ->
            assertTrue(runCatching { game.execute("move", JsonObject()) }.isFailure)
            connect(game)
            assertTrue(runCatching { game.execute("shell", JsonObject()) }.isFailure)
            assertTrue(runCatching { game.browserRequest(json("""{"op":"poll","client":"other-client-012345","observation":{}}""")) }.isFailure)
            val queued = game.execute("move", JsonObject())
            assertTrue(runCatching { game.execute("move", JsonObject()) }.isFailure)
            assertTrue(game.cancel(queued))
            assertFalse(poll(game).has("action"))
            assertEquals("cancelled", status(game, queued))
            val running = game.execute("move", JsonObject())
            poll(game)
            assertTrue(game.cancel(running))
            assertEquals(running, poll(game).get("cancel").asString)
            game.browserRequest(json("""{"op":"complete","client":"$id","id":"$running","status":"cancelled","result":{}}"""))
            assertEquals("cancelled", status(game, running))
        }
    }

    @Test fun leaseExpiryAndStopDoNotReplayActions() {
        var clock = 0L
        val game = HtmlGameSession { clock }
        connect(game)
        val action = game.execute("move", JsonObject())
        poll(game)
        clock = 16_000
        assertFalse(game.observe().get("connected").asBoolean)
        assertEquals("failed", status(game, action))
        connect(game)
        assertFalse(poll(game).has("action"))
        game.close()
        assertFalse(game.observe().get("connected").asBoolean)
        assertTrue(runCatching { game.execute("move", JsonObject()) }.isFailure)
    }

    @Test fun gameEndpointRejectsCrossOriginAndNormalHtmlHasNoGameApi() {
        val game = HtmlGameSession()
        LoopbackHtmlServer(game = game, gameSdk = "/* sdk */").use { server ->
            val page = URL(server.register("<html>demo</html>"))
            val path = page.path.substringBeforeLast('/') + "/game-api"
            fun status(origin: String?, token: Boolean = true, target: String = path): String = Socket("127.0.0.1", server.port).use { sock ->
                sock.soTimeout = 3000
                val body = """{"op":"connect","client":"$id","capabilities":[{"name":"move","description":"Move"}]}"""
                val request = "POST $target HTTP/1.1\r\nHost: 127.0.0.1:${server.port}\r\n" +
                    (origin?.let { "Origin: $it\r\n" } ?: "") +
                    (if (token) "X-Lami-Game: 1\r\n" else "") +
                    "Content-Type: application/json\r\nContent-Length: ${body.toByteArray().size}\r\n\r\n$body"
                sock.getOutputStream().write(request.toByteArray())
                sock.getInputStream().bufferedReader().readLine()
            }
            val origin = "http://127.0.0.1:${server.port}"
            assertTrue(status("https://example.com").contains("403"))
            assertTrue(status(null).contains("403"))
            assertTrue(status(origin, false).contains("403"))
            assertTrue(status(origin, target = "/not-a-token/game-api").contains("405"))
            assertFalse(game.observe().get("connected").asBoolean)
            assertTrue(status(origin).contains("200"))
            assertTrue(game.observe().get("connected").asBoolean)
        }
        LoopbackHtmlServer().use { server ->
            val page = URL(server.register("<html>normal</html>"))
            val connection = URL(page, "lami-game.js").openConnection() as HttpURLConnection
            try { assertEquals(404, connection.responseCode) } finally { connection.disconnect() }
        }
    }

    @Test fun realBrowserPlaysBundledMazeThroughGameApi() {
        val chrome = listOf("/usr/bin/google-chrome", "/usr/bin/chromium", "/usr/bin/chromium-browser")
            .map(::File).firstOrNull { it.canExecute() }
        assumeTrue("Chrome/Chromium unavailable for host browser test", chrome != null)
        val assets = listOf(File("src/main/assets/game"), File("app/src/main/assets/game")).first { it.isDirectory }
        val profile = Files.createTempDirectory("lami-game-browser").toFile()
        val game = HtmlGameSession()
        try {
            LoopbackHtmlServer(game = game, gameSdk = File(assets, "lami-game.js").readText()).use { server ->
                val url = server.register(File(assets, "maze-demo.html").readText())
                val process = ProcessBuilder(chrome!!.absolutePath, "--headless=new", "--disable-gpu",
                    "--disable-background-networking", "--no-first-run", "--no-default-browser-check",
                    "--user-data-dir=${profile.absolutePath}", url)
                    .redirectErrorStream(true).redirectOutput(File(profile, "browser.log")).start()
                try {
                    fun awaitCondition(label: String, predicate: () -> Boolean) {
                        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
                        while (!predicate() && System.nanoTime() < until) {
                            if (!process.isAlive) fail("Browser exited: " + File(profile, "browser.log").readText().takeLast(2000))
                            Thread.sleep(50)
                        }
                        assertTrue(label, predicate())
                    }
                    awaitCondition("Browser connected and published state") { game.observe().getAsJsonObject("state").has("position") }
                    for (direction in listOf("down","down","right","right","down","down","right","right")) {
                        val action = game.execute("move", json("""{"direction":"$direction"}"""))
                        awaitCondition("Action $direction completed") { status(game, action) in setOf("succeeded","failed","cancelled") }
                        assertEquals(game.getActionStatus(action).toString(), "succeeded", status(game, action))
                    }
                    awaitCondition("Goal reached from browser DOM game state") {
                        game.observe().getAsJsonObject("state").get("won")?.asBoolean == true
                    }
                    assertEquals(8, game.observe().getAsJsonObject("state").get("steps").asInt)
                    println("LAMI Game API browser maze: connected, 8 successful moves, goal reached")
                } finally {
                    process.destroy()
                    if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly()
                }
            }
        } finally { profile.deleteRecursively() }
    }
}
