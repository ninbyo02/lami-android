package io.github.ninbyo02.lami.api.ssh

import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.test.platform.app.InstrumentationRegistry
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import io.github.ninbyo02.lami.api.bearerToken
import io.github.ninbyo02.lami.api.serverHttpClient
import io.github.ninbyo02.lami.db.AppDatabase
import io.github.ninbyo02.lami.ui.screens.settings.ServerProfiles
import io.github.ninbyo02.lami.ui.screens.settings.ServerSetupRegistration
import io.github.ninbyo02.lami.ui.screens.settings.ServerSetupService
import io.github.ninbyo02.lami.ui.screens.settings.registerSshSetup
import io.github.ninbyo02.lami.ui.screens.settings.verifyServerSetupServices
import io.github.ninbyo02.lami.viewmodels.CodexExecutionSettings
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import io.github.ninbyo02.lami.viewmodels.StrataConnectionSettings
import io.github.ninbyo02.lami.viewmodels.prepareCodexRequest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class SshGatewayInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext.applicationContext
    private val arguments get() = InstrumentationRegistry.getArguments()
    private val profiles get() = ServerProfiles(AppDatabase.getDatabase(context))
    private val http = serverHttpClient(connectTimeoutMs = 5_000, readTimeoutMs = 65_000)

    @Test
    fun registersQrAndUsesAllServices() = runBlocking {
        assumeTrue(arguments.getString("lamiSshLiveTest") == "1")
        SshTunnels.initialize(context)
        val file = context.filesDir.resolve("lami-ssh-pairing.png")
        val bitmap = requireNotNull(BitmapFactory.decodeFile(file.path))
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        bitmap.recycle()
        val qr = MultiFormatReader()
            .decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(width, height, pixels)))).text
        val pairing = requireNotNull(parseSshPairing(qr))
        val setup = registerSshSetup(pairing)
        val verified = verifyServerSetupServices(setup, setup.services)
        assertEquals(setup.services.map { it.provider }, verified.map { it.provider })
        assertTrue(verified.any { it.provider == RemoteProvider.OLLAMA })
        profiles.registerFromSetup(setup, verified)
        if (arguments.getString("lamiSshGenerate") == "1") generateReplies(setup.bridge, verified)
    }

    @Test
    fun reconnectsAfterScreenOffAndWifiCycleUsingTheSavedRegistration() = runBlocking {
        assumeTrue(arguments.getString("lamiSshLiveTest") == "1")
        val group = profiles.groups.first().single { isSshServerHost(it.host.address) }
        val bridge = StrataConnectionSettings(group.host.codexUrl, group.host.codexKey, exactApiPath = true)
        val services = group.connections.map { endpoint ->
            ServerSetupService(
                RemoteProvider.fromStorage(endpoint.provider),
                StrataConnectionSettings(endpoint.url, endpoint.apiKey.orEmpty(), exactApiPath = true),
            )
        }
        val setup = ServerSetupRegistration(
            group.host.name, group.host.address, bridge, services,
        )
        suspend fun checkServices() {
            assertEquals(services.map { it.provider }, verifyServerSetupServices(setup, services).map { it.provider })
        }
        checkServices()
        if (arguments.getString("lamiSshChangeAndroidState") != "1") return@runBlocking

        val power = requireNotNull(context.getSystemService(PowerManager::class.java))
        val initiallyInteractive = power.isInteractive
        val connectivity = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
        assertTrue("The device needs Wi-Fi enabled before this test", wifiEnabled())
        try {
            shell("input keyevent KEYCODE_SLEEP")
            waitUntil("Screen did not turn off") { !power.isInteractive }
            SystemClock.sleep(15_000)
            shell("input keyevent KEYCODE_WAKEUP")
            waitUntil("Screen did not wake") { power.isInteractive }
            checkServices()
            shell("svc wifi disable")
            waitUntil("Wi-Fi did not turn off") { !wifiEnabled() }
            SystemClock.sleep(3_000)
            shell("svc wifi enable")
            waitUntil("Wi-Fi and the default network did not return") {
                wifiEnabled() && connectivity.activeNetwork?.let {
                    connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                } == true
            }
            checkServices()
        } finally {
            shell("svc wifi enable")
            shell(if (initiallyInteractive) "input keyevent KEYCODE_WAKEUP" else "input keyevent KEYCODE_SLEEP")
        }
    }

    private fun generateReplies(bridge: StrataConnectionSettings, services: List<ServerSetupService>) {
        val ollama = services.single { it.provider == RemoteProvider.OLLAMA }
        val messages = JSONArray().put(JSONObject().put("role", "user")
            .put("content", "接続確認です。ツールを使わず、2 + 3 の答えを数字一文字だけで返してください。"))
        val direct = JSONObject().put("model", "llama3.2:1b").put("messages", messages)
            .put("stream", false).put("keep_alive", 0)
            .put("options", JSONObject().put("num_ctx", 2048).put("num_predict", 12).put("num_gpu", 0).put("temperature", 0))
        val ollamaReply = request(ollama.connection.baseUrl + "/api/chat", ollama.connection.apiKey, direct)
        assertTrue(ollamaReply.getBoolean("done"))
        assertTrue(ollamaReply.getJSONObject("message").getString("content").isNotBlank())

        val body = JSONObject().put("model", "lfm2.5-thinking:latest").put("messages", messages).put("stream", true)
        val endpoint = prepareCodexRequest(
            body, ollama.provider,
            ollama.provider.toOpenAiCompatibleConfig(ollama.connection.baseUrl, ollama.connection),
            CodexExecutionSettings(true, bridge), conversationId = null,
        )
        val request = chatRequest(endpoint.baseUrl + "chat/completions", endpoint.defaultApiKey, body)
        http.newCall(request).execute().use { response ->
            assertEquals("Codex HTTP status", 200, response.code)
            val stream = requireNotNull(response.body).source()
            var answered = false
            var finished = false
            while (!finished) {
                val line = stream.readUtf8Line() ?: break
                if (!line.startsWith("data: ")) continue
                val data = line.removePrefix("data: ").trim()
                if (data == "[DONE]") {
                    finished = true
                    break
                }
                val event = JSONObject(data)
                assertTrue("Codex reported a generation error", !event.has("error"))
                val delta = event.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")
                answered = answered || delta?.optString("content")?.isNotBlank() == true
            }
            assertTrue("Codex returned a completed assistant response", answered && finished)
        }
    }

    private fun chatRequest(url: String, token: String?, json: JSONObject): Request =
        Request.Builder().url(url).bearerToken(token)
            .post(json.toString().toRequestBody("application/json".toMediaType())).build()

    private fun request(url: String, token: String?, json: JSONObject): JSONObject =
        http.newCall(chatRequest(url, token, json)).execute().use { response ->
            assertEquals("HTTP status", 200, response.code)
            JSONObject(requireNotNull(response.body).string())
        }

    private fun wifiEnabled(): Boolean =
        Settings.Global.getInt(context.contentResolver, Settings.Global.WIFI_ON, 0) == 1

    private fun shell(command: String) {
        val descriptor = instrumentation.uiAutomation.executeShellCommand(command)
        android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() }
    }

    private fun waitUntil(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 25_000
        while (!condition() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(150)
        assertTrue(message, condition())
    }
}
