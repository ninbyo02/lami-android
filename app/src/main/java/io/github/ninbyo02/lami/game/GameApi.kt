package io.github.ninbyo02.lami.game

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.io.Closeable
import java.util.UUID

/** Engine-neutral, session-scoped operations. No arbitrary code or Android permissions. */
internal interface GameApi : Closeable {
    fun getCapabilities(): JsonArray
    fun observe(): JsonObject
    fun execute(action: String, arguments: JsonObject): String
    fun getActionStatus(id: String): JsonObject?
    fun getEvents(): JsonArray
    fun cancel(id: String): Boolean
}

/** First transport: one explicitly launched HTML page, one action at a time. */
internal class HtmlGameSession(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) : GameApi {
    private data class Action(val id: String, val name: String, val args: JsonObject,
                              var status: String = "queued", var result: JsonObject? = null)
    private var client: String? = null
    private var lastSeen = 0L
    private var closed = false
    private var capabilities = JsonArray()
    private var observation = JsonObject()
    private val events = ArrayDeque<JsonObject>()
    private val actions = LinkedHashMap<String, Action>()
    private val terminal = setOf("succeeded", "failed", "cancelled")
    private fun active() = actions.values.firstOrNull { it.status !in terminal }
    private fun expire() {
        if (client != null && now() - lastSeen > 15_000) {
            active()?.apply { status = "failed"; result = errorResult("Browser disconnected; action outcome unknown") }
            client = null
            capabilities = JsonArray()
            observation = JsonObject()
            events.clear()
        }
    }
    private fun connected() { expire(); check(!closed && client != null) { "No connected game" } }
    private fun errorResult(message: String) = JsonObject().apply { addProperty("message", message) }
    private fun string(obj: JsonObject, key: String): String {
        val value = obj.get(key)
        require(value?.isJsonPrimitive == true && value.asJsonPrimitive.isString) { "Missing string: $key" }
        return value.asString
    }

    /** Only the HTTP adapter may call this; all inputs are bounded before parsing. */
    @Synchronized fun browserRequest(body: JsonObject): JsonObject {
        check(!closed) { "Game closed" }
        expire()
        val id = string(body, "client")
        require(id.matches(Regex("[A-Za-z0-9-]{16,80}"))) { "Invalid client" }
        val op = string(body, "op")
        if (op == "connect") {
            require(client == null || client == id) { "Another tab is connected" }
            val offered = body.getAsJsonArray("capabilities")
            require(offered.size() in 1..32) { "Invalid capabilities" }
            val names = mutableSetOf<String>()
            for (element in offered) {
                val spec = element.asJsonObject
                val name = string(spec, "name")
                require(name.matches(Regex("[A-Za-z][A-Za-z0-9_]{0,39}")) && names.add(name)) { "Invalid action name" }
                require(string(spec, "description").length in 1..240) { "Invalid description" }
                require(spec.toString().length <= 2048) { "Capability too large" }
            }
            capabilities = offered.deepCopy()
            client = id
            lastSeen = now()
            return JsonObject().apply { addProperty("protocol", 1) }
        }
        connected()
        require(client == id) { "Wrong client" }
        val reply = JsonObject()
        when (op) {
            "poll" -> {
                val state = body.getAsJsonObject("observation")
                require(state.toString().length <= 16_384) { "Observation too large" }
                val incoming = body.getAsJsonArray("events") ?: JsonArray()
                require(incoming.size() <= 16 && incoming.all { it.isJsonObject && it.toString().length <= 2048 }) { "Invalid events" }
                observation = state.deepCopy()
                incoming.forEach { events.addLast(it.asJsonObject.deepCopy()) }
                while (events.size > 64) events.removeFirst()
                active()?.let { action ->
                    if (action.status == "queued") {
                        action.status = "running"
                        reply.add("action", JsonObject().apply {
                            addProperty("id", action.id); addProperty("name", action.name); add("arguments", action.args.deepCopy())
                        })
                    } else if (action.status == "cancel_requested") reply.addProperty("cancel", action.id)
                }
            }
            "complete" -> {
                val action = actions[string(body, "id")] ?: error("Unknown action")
                val status = string(body, "status")
                require(status in terminal && action.status in setOf("running", "cancel_requested")) { "Invalid completion" }
                val result = body.getAsJsonObject("result")
                require(result.toString().length <= 16_384) { "Result too large" }
                action.status = status
                action.result = result.deepCopy()
            }
            "disconnect" -> {
                active()?.apply { status = "failed"; result = errorResult("Disconnected; action outcome unknown") }
                client = null; capabilities = JsonArray(); observation = JsonObject(); events.clear()
            }
            else -> throw IllegalArgumentException("Unknown operation")
        }
        lastSeen = now()
        return reply
    }

    @Synchronized override fun getCapabilities(): JsonArray { expire(); return capabilities.deepCopy() }
    @Synchronized override fun observe(): JsonObject {
        expire()
        return JsonObject().apply { addProperty("connected", !closed && client != null); add("state", observation.deepCopy()) }
    }
    @Synchronized override fun execute(action: String, arguments: JsonObject): String {
        connected()
        require(capabilities.any { it.asJsonObject.get("name").asString == action }) { "Unsupported action" }
        require(arguments.toString().length <= 4096) { "Arguments too large" }
        check(active() == null) { "An action is already active" }
        val id = UUID.randomUUID().toString()
        actions[id] = Action(id, action, arguments.deepCopy())
        while (actions.size > 32) actions.remove(actions.keys.first())
        return id
    }
    @Synchronized override fun getActionStatus(id: String): JsonObject? {
        expire()
        return actions[id]?.let { action -> JsonObject().apply {
            addProperty("id", action.id); addProperty("name", action.name); addProperty("status", action.status)
            action.result?.let { add("result", it.deepCopy()) }
        } }
    }
    @Synchronized override fun getEvents(): JsonArray { expire(); return JsonArray().apply { events.forEach { add(it.deepCopy()) } } }
    @Synchronized override fun cancel(id: String): Boolean {
        expire()
        val action = actions[id] ?: return false
        when (action.status) {
            "queued" -> action.status = "cancelled"
            "running" -> action.status = "cancel_requested"
            else -> return false
        }
        return true
    }
    @Synchronized override fun close() {
        closed = true
        active()?.apply { status = "failed"; result = errorResult("Session closed; action outcome unknown") }
        client = null; capabilities = JsonArray(); observation = JsonObject(); events.clear()
    }
}

/** Narrow JSON dispatch boundary for future model tool registration; never forwards arbitrary JS. */
internal class GameAgentTools(private val api: GameApi) {
    fun invoke(operation: String, arguments: JsonObject = JsonObject()): Any? = when (operation) {
        "getCapabilities" -> api.getCapabilities()
        "observe" -> api.observe()
        "execute" -> api.execute(arguments.get("action").asString, arguments.getAsJsonObject("arguments") ?: JsonObject())
        "getActionStatus" -> api.getActionStatus(arguments.get("id").asString)
        "getEvents" -> api.getEvents()
        "cancel" -> api.cancel(arguments.get("id").asString)
        else -> throw IllegalArgumentException("Unsupported game operation")
    }
}
