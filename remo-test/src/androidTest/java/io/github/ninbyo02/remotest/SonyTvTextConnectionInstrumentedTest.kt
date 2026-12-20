package io.github.ninbyo02.remotest

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.infrared.InfraredRemoteJson
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.InfraredRemotesActivity
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import io.github.ninbyo02.lami.infrared.RemoteModel
import io.github.ninbyo02.lami.infrared.SonyTvConnection
import io.github.ninbyo02.lami.infrared.SonyTvConnectionStore
import io.github.ninbyo02.lami.infrared.appendSonyTvActions
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real Android Keystore, but every network request and text write stays on loopback. No speech UI. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class SonyTvTextConnectionInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun encryptedConnectionSettingsAndExplicitVoiceTextPreviewOnlyWriteToTheLoopbackTv() {
        val target = instrumentation.targetContext
        val preferences = target.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val credentialPreferences = target.getSharedPreferences("lami_sony_tv_connections", Context.MODE_PRIVATE)
        val store = InfraredRemoteStore(preferences)
        val connections = SonyTvConnectionStore(target)
        val baseline = store.load()
        val credentialBaseline = credentialPreferences.all.toMap()
        val hadSelection = preferences.contains(SELECTION_KEY)
        val originalSelection = preferences.getString(SELECTION_KEY, null)
        val fixture = IrRemoteDevice(UUID.randomUUID().toString(), "文字入力QA ${UUID.randomUUID()}", "テレビ",
            appendSonyTvActions(emptyList()).actions, RemoteModel.SONY_RMF_TX400J.id)
        val qaSecret = "qa-" + UUID.randomUUID().toString()
        val sendAttempts = AtomicInteger()
        var activity: InfraredRemotesActivity? = null
        var primaryFailure: Throwable? = null
        LoopbackTv().use { server ->
            val candidate = SonyTvConnection(server.host, qaSecret)
            val canonical = candidate.copy(host = "http://" + server.host)
            try {
                store.save(baseline + fixture, expected = baseline)
                check(preferences.edit().putString(SELECTION_KEY, fixture.id).commit())

                // Exercise the platform-backed cipher and a fresh store, not a JVM fake.
                connections.save(fixture.id, candidate)
                assertEquals(canonical, SonyTvConnectionStore(target).get(fixture.id))
                assertFalse("A plaintext QA secret reached private preferences.", credentialPreferences.all.values.any {
                    it.toString().contains(qaSecret)
                })
                val exported = InfraredRemoteJson.encode(store.load())
                assertFalse(exported.contains(qaSecret))
                assertFalse(exported.contains("preSharedKey"))
                connections.remove(fixture.id)
                assertNull(SonyTvConnectionStore(target).get(fixture.id))

                val learning = openActivity(learning = true, sendAttempts).also { activity = it }
                instrumentation.waitForIdleSync()
                onMain {
                    val settings = views(learning.window.decorView).filterIsInstance<Button>()
                        .single { it.tag == "remote-device-settings-toggle" }
                    assertTrue(settings.isShown && settings.isEnabled)
                    assertTrue(settings.performClick())
                }
                instrumentation.waitForIdleSync()
                onMain {
                    val configure = views(learning.window.decorView).filterIsInstance<Button>()
                        .single { it.text.toString() == "TV文字入力の接続設定" }
                    assertTrue(configure.isEnabled && configure.isShown)
                    assertTrue(configure.performClick())
                }
                instrumentation.waitForIdleSync()
                onMain {
                    popupInput(learning, "文字入力するTVのIPアドレス").setText(server.host)
                    popupInput(learning, "TVの事前共有キー").setText(qaSecret)
                    assertTrue(popupButton(learning, "接続確認").performClick())
                }
                val probe = requireNotNull(server.requests.poll(5, TimeUnit.SECONDS))
                assertEquals("getMethodTypes", probe.json.getString("method"))
                assertEquals("1.0", probe.json.getJSONArray("params").getString(0))
                assertRequestOriginAndKey(probe, qaSecret)
                waitUntil("文字入力APIの接続確認が完了しませんでした。") {
                    onMain { views(learning.window.decorView).filterIsInstance<TextView>().any {
                        it.text.toString().startsWith("TVの文字入力APIを確認しました。")
                    } }
                }
                onMain { assertTrue(popupButton(learning, "保存").performClick()) }
                instrumentation.waitForIdleSync()
                waitUntil("接続設定が保存されませんでした。") { SonyTvConnectionStore(target).get(fixture.id) == canonical }
                assertFalse(credentialPreferences.all.values.any { it.toString().contains(qaSecret) })
                finishActivity(learning)
                activity = null

                val operation = openActivity(learning = false, sendAttempts).also { activity = it }
                instrumentation.waitForIdleSync()
                val recognized = "猫の動画"
                val edited = "猫と犬の動画 🌤️"
                onMain {
                    InfraredRemotesActivity::class.java.getDeclaredMethod("handleVoiceText",
                        String::class.java, String::class.java, String::class.java).apply {
                        isAccessible = true
                        invoke(operation, recognized, fixture.id, "tv_text")
                    }
                }
                instrumentation.waitForIdleSync()
                onMain {
                    assertTrue(popupViews(operation).filterIsInstance<TextView>().any { it.text.toString() == "TVに文字を入力" })
                    val input = popupInput(operation, "TVへ入力する文字")
                    assertEquals(recognized, input.text.toString())
                    input.setText(edited)
                }
                assertNull("Preview opening unexpectedly wrote text.", server.requests.poll(150, TimeUnit.MILLISECONDS))
                try {
                    check(preferences.edit().putString(SELECTION_KEY, "changed-" + UUID.randomUUID()).commit())
                    onMain { assertTrue(popupButton(operation, "TVへ入力").performClick()) }
                    instrumentation.waitForIdleSync()
                    assertNull("A stale selection wrote text to the previous TV.", server.requests.poll(150, TimeUnit.MILLISECONDS))
                } finally {
                    check(preferences.edit().putString(SELECTION_KEY, fixture.id).commit())
                }
                onMain {
                    InfraredRemotesActivity::class.java.getDeclaredMethod("handleVoiceText",
                        String::class.java, String::class.java, String::class.java).apply {
                        isAccessible = true
                        invoke(operation, recognized, fixture.id, "tv_text")
                    }
                }
                instrumentation.waitForIdleSync()
                onMain { popupInput(operation, "TVへ入力する文字").setText(edited) }
                onMain { assertTrue(popupButton(operation, "TVへ入力").performClick()) }
                val write = requireNotNull(server.requests.poll(5, TimeUnit.SECONDS))
                assertRequestOriginAndKey(write, qaSecret)
                assertEquals("setTextForm", write.json.getString("method"))
                assertEquals("1.0", write.json.getString("version"))
                assertEquals(1, write.json.getJSONArray("params").length())
                assertEquals(edited, write.json.getJSONArray("params").getString(0))
                waitUntil("文字入力成功が操作画面に反映されませんでした。") {
                    onMain { views(operation.window.decorView).filterIsInstance<TextView>().any {
                        it.text.toString().startsWith("TVが文字入力を受け付けました。")
                    } }
                }
                assertNull("A text write triggered an Enter key or automatic retry.", server.requests.poll(250, TimeUnit.MILLISECONDS))
                assertEquals(2, server.requestCount.get())
                assertEquals(0, sendAttempts.get())
                baseline.forEach { old -> assertEquals(old, store.load().single { it.id == old.id }) }
                credentialBaseline.forEach { (key, value) -> assertEquals(value, credentialPreferences.all[key]) }
                server.assertHealthy()
            } catch (error: Throwable) {
                primaryFailure = error
                throw error
            } finally {
                val cleanups = listOf<() -> Unit>(
                    { activity?.let(::finishActivity) },
                    { assertEquals("A text-input QA test attempted infrared output.", 0, sendAttempts.get()) },
                    { connections.remove(fixture.id) },
                    {
                        val latest = store.load()
                        if (latest.any { it.id == fixture.id }) store.save(latest.filterNot { it.id == fixture.id }, expected = latest)
                    },
                    {
                        if (preferences.getString(SELECTION_KEY, null) == fixture.id) {
                            val edit = preferences.edit()
                            if (hadSelection) edit.putString(SELECTION_KEY, originalSelection) else edit.remove(SELECTION_KEY)
                            check(edit.commit())
                        }
                    },
                    { assertEquals("Fixture cleanup changed other credentials.", credentialBaseline, credentialPreferences.all) },
                )
                var cleanupFailure: Throwable? = null
                cleanups.forEach { cleanup -> runCatching(cleanup).exceptionOrNull()?.let { error ->
                    if (cleanupFailure == null) cleanupFailure = error else cleanupFailure!!.addSuppressed(error)
                } }
                cleanupFailure?.let { if (primaryFailure == null) throw it else primaryFailure!!.addSuppressed(it) }
            }
        }
    }

    private fun assertRequestOriginAndKey(request: Request, secret: String) {
        assertEquals("POST", request.method)
        assertEquals("/sony/appControl", request.path)
        assertEquals(secret, request.header("X-Auth-PSK"))
        assertEquals(request.body.toByteArray(Charsets.UTF_8).size.toString(), request.header("Content-Length"))
    }

    private fun openActivity(learning: Boolean, sendAttempts: AtomicInteger): InfraredRemotesActivity {
        val target = instrumentation.targetContext
        val opened = instrumentation.startActivitySync((if (learning) InfraredRemotesActivity.learningIntent(target)
            else InfraredRemotesActivity.operationIntent(target)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as InfraredRemotesActivity
        onMain {
            val fake: (RemoSignal) -> Unit = {
                sendAttempts.incrementAndGet()
                throw AssertionError("Text-input tests must not emit infrared.")
            }
            InfraredRemotesActivity::class.java.getDeclaredField("transmitSignal").apply { isAccessible = true; set(opened, fake) }
        }
        return opened
    }

    private fun finishActivity(activity: Activity) {
        onMain {
            popupViews(activity).filterIsInstance<Button>().firstOrNull {
                it.isShown && it.text.toString() == "キャンセル"
            }?.performClick()
            activity.finish()
        }
        instrumentation.waitForIdleSync()
    }
    private fun popupInput(activity: Activity, description: String) = popupViews(activity).filterIsInstance<EditText>()
        .single { it.contentDescription?.toString() == description }
    private fun popupButton(activity: Activity, label: String) = popupViews(activity).filterIsInstance<Button>()
        .single { it.text.toString() == label && it.isShown }
    private fun popupViews(activity: Activity) = WindowInspector.getGlobalWindowViews()
        .filterNot { it === activity.window.decorView }.flatMap(::views)
    private fun views(root: View): List<View> = buildList {
        add(root)
        if (root is ViewGroup) repeat(root.childCount) { addAll(views(root.getChildAt(it))) }
    }
    private fun waitUntil(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            SystemClock.sleep(25)
        }
        error(message)
    }
    private fun <T> onMain(action: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(action) }
        return checkNotNull(result).getOrThrow()
    }

    private data class Request(val method: String, val path: String, val headers: Map<String, String>, val body: String) {
        val json: JSONObject get() = JSONObject(body)
        fun header(name: String) = headers.entries.firstOrNull { it.key.equals(name, true) }?.value
    }

    private class LoopbackTv : AutoCloseable {
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val host = "127.0.0.1:${server.localPort}"
        val requests = LinkedBlockingQueue<Request>()
        val requestCount = AtomicInteger()
        private val failure = AtomicReference<Throwable?>()
        private val thread = Thread({
            while (!server.isClosed) {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 3_000
                        val request = readRequest(socket.getInputStream())
                        requests.put(request)
                        requestCount.incrementAndGet()
                        val id = request.json.getInt("id")
                        val reply = when (request.json.getString("method")) {
                            "getMethodTypes" -> """{"results":[["setTextForm",["string"],["int"],"1.0"]],"id":$id}"""
                            "setTextForm" -> """{"result":[0],"id":$id}"""
                            else -> error("Unexpected loopback method")
                        }.toByteArray(Charsets.UTF_8)
                        socket.getOutputStream().use { output ->
                            output.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                                "Content-Length: ${reply.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                            output.write(reply)
                        }
                    }
                } catch (_: IOException) {
                    if (!server.isClosed) failure.compareAndSet(null, AssertionError("Loopback connection failed"))
                } catch (error: Throwable) { failure.compareAndSet(null, error); break }
            }
        }, "sony-tv-text-native-loopback").apply { isDaemon = true; start() }

        fun assertHealthy() { assertNull("Loopback TV failed", failure.get()) }
        override fun close() { server.close(); thread.join(1_000) }

        private fun readRequest(input: InputStream): Request {
            val line = readLine(input).split(' ', limit = 3)
            require(line.size == 3)
            val headers = mutableMapOf<String, String>()
            while (true) {
                val header = readLine(input)
                if (header.isEmpty()) break
                val separator = header.indexOf(':')
                require(separator > 0)
                headers[header.substring(0, separator)] = header.substring(separator + 1).trim()
            }
            val length = headers.entries.first { it.key.equals("Content-Length", true) }.value.toInt()
            require(length in 0..32_768)
            val bytes = ByteArray(length)
            var count = 0
            while (count < length) {
                val read = input.read(bytes, count, length - count)
                require(read > 0)
                count += read
            }
            return Request(line[0], line[1], headers, bytes.toString(Charsets.UTF_8))
        }
        private fun readLine(input: InputStream): String {
            val value = StringBuilder()
            while (true) {
                val char = input.read()
                require(char >= 0 && value.length < 8192)
                if (char == '\n'.code) return value.toString().removeSuffix("\r")
                value.append(char.toChar())
            }
        }
    }

    private companion object { const val SELECTION_KEY = "selected_device_id" }
}
