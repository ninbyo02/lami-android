package io.github.ninbyo02.remotest

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.ConsumerIrManager
import android.os.Bundle
import android.os.SystemClock
import android.util.AtomicFile
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Spinner
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.InfraredRemotesActivity
import io.github.ninbyo02.lami.infrared.IrPlaybackMode
import io.github.ninbyo02.lami.infrared.PhoneInfraredSender
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Locale
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Registration and capability checks only. This test never clicks an infrared send button. */
@RunWith(AndroidJUnit4::class)
class InfraredRegistrationInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val signal = RemoSignal("us", 38, listOf(9000, 4500, 560, 560, 560, 1690, 560))

    @Test
    fun registersLightingActionFromLoopbackAndRestoresItWithoutTransmitting() {
        val target = instrumentation.targetContext
        val preferences = target.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val store = InfraredRemoteStore(preferences)
        val hadHost = preferences.contains("host")
        val originalHost = preferences.getString("host", null)
        val hadSelection = preferences.contains("selected_device_id")
        val originalSelection = preferences.getString("selected_device_id", null)
        val fixtureName = "登録テスト ${UUID.randomUUID()}"
        val diagnosticSnapshots = listOf("remo-last-http-response.json", RemoDiagnostics.RECEIVE_ATTEMPT_FILE).associate { name ->
            val file = File(target.filesDir, name)
            file to file.takeIf { it.isFile }?.readBytes()
        }
        var fixtureId: String? = null
        var activity: InfraredRemotesActivity? = null
        var operationActivity: InfraredRemotesActivity? = null
        var primaryFailure: Throwable? = null

        LoopbackServer(signal.toJson()).use { server ->
            try {
                recordReadOnlyCapabilities()
                val operation = openActivity().also { operationActivity = it }
                instrumentation.waitForIdleSync()
                // Keep the operation screen on the back stack while another screen changes the store.
                val monitor = instrumentation.addMonitor(InfraredRemotesActivity::class.java.name, null, false)
                val opened = withoutInfrared {
                    try {
                        onMain { operation.startActivity(InfraredRemotesActivity.learningIntent(operation)) }
                        requireNotNull(monitor.waitForActivityWithTimeout(5_000)) {
                            "機器の登録・学習画面を開けませんでした。"
                        } as InfraredRemotesActivity
                    } finally {
                        instrumentation.removeMonitor(monitor)
                    }
                }.also { activity = it }
                instrumentation.waitForIdleSync()
                // Opening an empty grouped store may legitimately import the user's old signals.
                val baseline = store.load()
                onMain {
                    click(opened, "機器を管理")
                    click(opened, "新しい機器を追加")
                    input(opened, "新しい機器名").setText(fixtureName)
                    select(spinner(opened, "新しい機器の種類"), "照明")
                    click(opened, "機器を登録")
                }
                instrumentation.waitForIdleSync()
                val registered = store.load().single { it.name == fixtureName }
                fixtureId = registered.id
                assertEquals("照明", registered.category)
                assertTrue(registered.actions.isEmpty())
                onMain {
                    select(spinner(opened, "ボタンの登録方法"), "Remoで学習して登録")
                }
                instrumentation.waitForIdleSync()
                onMain {
                    click(opened, "接続設定")
                    assertTrue(input(opened, "学習用RemoのIPアドレス").isShown)
                    input(opened, "学習用RemoのIPアドレス").setText(server.host)
                    input(opened, "登録するボタン名").setText("電源")
                    click(opened, "次へ：信号を取得")
                }
                instrumentation.waitForIdleSync()
                onMain {
                    click(opened, "信号を取得")
                }
                val request = requireNotNull(server.requests.poll(5, TimeUnit.SECONDS)) {
                    "学習操作から loopback HTTP リクエストが届きませんでした。"
                }
                assertEquals("GET", request.method)
                assertEquals("/messages", request.path)
                assertEquals("curl", request.headers["x-requested-with"])
                waitUntil("信号を取得しても登録ボタンが有効になりませんでした。") {
                    onMain { button(opened, "選択した機器にボタンを登録").isEnabled }
                }
                onMain {
                    click(opened, "信号と送信設定の詳細")
                    views(opened.window.decorView).filterIsInstance<CheckBox>()
                        .single { it.text.toString() == "短押しで送信" }
                        .apply { assertTrue(isShown); isChecked = false }
                    click(opened, "選択した機器にボタンを登録")
                }
                instrumentation.waitForIdleSync()
                val saved = store.load().single { it.id == fixtureId }
                assertEquals(fixtureName, saved.name)
                assertEquals("照明", saved.category)
                assertEquals("電源", saved.actions.single().name)
                assertEquals(signal, saved.actions.single().signal)
                assertEquals(IrPlaybackMode.ORIGINAL, saved.actions.single().playbackMode)
                baseline.forEach { prior -> assertEquals(prior, store.load().single { it.id == prior.id }) }

                onMain { opened.finish() }
                activity = null
                instrumentation.waitForIdleSync()
                val sendDescription = "${fixtureName}の電源をスマホから送信"
                waitUntil("学習画面から戻っても、新規機器とボタンが操作画面に反映されませんでした。") {
                    onMain {
                        spinner(operation, "操作する機器").selectedItem.toString() == "$fixtureName（照明）" &&
                            views(operation.window.decorView).filterIsInstance<Button>().any {
                                it.contentDescription?.toString() == sendDescription
                            }
                    }
                }
                onMain { operation.finish() }
                operationActivity = null
                instrumentation.waitForIdleSync()
                val reopened = openActivity().also { activity = it }
                instrumentation.waitForIdleSync()
                onMain { select(spinner(reopened, "操作する機器"), "$fixtureName（照明）") }
                instrumentation.waitForIdleSync()
                assertNotNull(onMain {
                    views(reopened.window.decorView).filterIsInstance<Button>()
                        .singleOrNull { it.contentDescription?.toString() == sendDescription }
                })
                assertEquals(saved, store.load().single { it.id == fixtureId })
                // Learning issued exactly one GET; no POST or other network action was performed.
                assertNull(server.requests.poll(200, TimeUnit.MILLISECONDS))
                server.assertHealthy()
            } catch (error: Throwable) {
                primaryFailure = error
                throw error
            } finally {
                val cleanup = listOf<() -> Unit>(
                    {
                        activity?.let { current -> onMain { current.finish() } }
                        operationActivity?.let { current -> onMain { current.finish() } }
                        instrumentation.waitForIdleSync()
                    },
                    {
                        val current = store.load()
                        val remaining = current.filterNot {
                            it.name == fixtureName && (fixtureId == null || it.id == fixtureId)
                        }
                        if (remaining.size != current.size) store.save(remaining, expected = current)
                    },
                    {
                        if (preferences.getString("host", null) == server.host) {
                            val editor = preferences.edit()
                            if (hadHost) editor.putString("host", originalHost) else editor.remove("host")
                            check(editor.commit()) { "学習用の接続先を復元できませんでした。" }
                        }
                    },
                    {
                        if (fixtureId != null && preferences.getString("selected_device_id", null) == fixtureId) {
                            val editor = preferences.edit()
                            if (hadSelection) editor.putString("selected_device_id", originalSelection)
                            else editor.remove("selected_device_id")
                            check(editor.commit()) { "機器選択を復元できませんでした。" }
                        }
                    },
                    {
                        diagnosticSnapshots.forEach { (file, original) ->
                            val recorded = file.takeIf { it.isFile }?.let { JSONObject(it.readText()) }
                            if (recorded != null && (recorded.optString("server") == server.marker ||
                                    recorded.optString("endpoint") == "http://${server.host}/messages")) {
                                val atomic = AtomicFile(file)
                                if (original == null) atomic.delete()
                                else {
                                    val output = atomic.startWrite()
                                    try {
                                        output.write(original)
                                        atomic.finishWrite(output)
                                    } catch (error: Throwable) {
                                        atomic.failWrite(output)
                                        throw error
                                    }
                                }
                            }
                        }
                    },
                )
                var cleanupFailure: Throwable? = null
                cleanup.forEach { action ->
                    runCatching(action).exceptionOrNull()?.let { error ->
                        if (cleanupFailure == null) cleanupFailure = error else cleanupFailure!!.addSuppressed(error)
                    }
                }
                cleanupFailure?.let { error ->
                    if (primaryFailure == null) throw error else primaryFailure!!.addSuppressed(error)
                }
            }
        }
    }

    private fun recordReadOnlyCapabilities() {
        val target = instrumentation.targetContext
        val feature = target.packageManager.hasSystemFeature(PackageManager.FEATURE_CONSUMER_IR)
        val capabilities = PhoneInfraredSender(target).capabilities()
        if (!feature) assertFalse(capabilities.hasEmitter)
        val manager = target.getSystemService(ConsumerIrManager::class.java)
        runCatching { feature && manager != null && manager.hasIrEmitter() }.onSuccess { emitter ->
            assertEquals("送信機の検出が Android の状態と一致しません。", emitter, capabilities.hasEmitter)
        }
        if (capabilities.problem == null) {
            assertTrue(capabilities.hasEmitter)
            assertTrue(capabilities.carrierRangesHz.isNotEmpty())
            assertTrue(capabilities.carrierRangesHz.all { it.first > 0 && !it.isEmpty() })
        }
        instrumentation.sendStatus(0, Bundle().apply {
            putString("phone_ir_capabilities", "feature=$feature; emitter=${capabilities.hasEmitter}; " +
                "ranges=${capabilities.carrierRangesHz}; problem=${capabilities.problem}")
        })
    }

    private fun openActivity() = withoutInfrared {
        instrumentation.startActivitySync(
            InfraredRemotesActivity.operationIntent(instrumentation.targetContext)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as InfraredRemotesActivity
    }

    private fun <T> withoutInfrared(action: () -> T): T {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (activity is InfraredRemotesActivity && stage == Stage.CREATED) {
                val forbidden: (RemoSignal) -> Unit = { error("Registration UI tests must never transmit infrared") }
                InfraredRemotesActivity::class.java.getDeclaredField("transmitSignal")
                    .apply { isAccessible = true }.set(activity, forbidden)
            }
        }
        monitor.addLifecycleCallback(callback)
        return try { action() } finally { monitor.removeLifecycleCallback(callback) }
    }

    private fun input(activity: Activity, description: String) = views(activity.window.decorView)
        .filterIsInstance<EditText>().single { it.contentDescription?.toString() == description }

    private fun spinner(activity: Activity, description: String) = views(activity.window.decorView)
        .filterIsInstance<Spinner>().single { it.contentDescription?.toString() == description }

    private fun button(activity: Activity, label: String) = views(activity.window.decorView)
        .filterIsInstance<Button>().single { it.text.toString() == label }

    private fun click(activity: Activity, label: String) {
        val button = button(activity, label)
        assertTrue("「$label」が非表示です。", button.isShown)
        assertTrue("「$label」が無効です。", button.isEnabled)
        assertTrue("「$label」のクリックが処理されませんでした。", button.performClick())
    }

    private fun select(spinner: Spinner, value: String) {
        val index = (0 until spinner.count).single { spinner.getItemAtPosition(it).toString() == value }
        spinner.setSelection(index)
    }

    private fun waitUntil(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            SystemClock.sleep(25)
        }
        error(message)
    }

    private fun views(root: View): List<View> = buildList {
        add(root)
        if (root is ViewGroup) repeat(root.childCount) { addAll(views(root.getChildAt(it))) }
    }

    private fun <T> onMain(action: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(action) }
        return checkNotNull(result).getOrThrow()
    }

    private class LoopbackServer(private val body: String) : AutoCloseable {
        val requests = LinkedBlockingQueue<Request>()
        private val server = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        val host = "127.0.0.1:${server.localPort}"
        val marker = "InfraredRegistrationLoopback/${UUID.randomUUID()}"
        private val failure = AtomicReference<Throwable?>()
        private val thread = Thread({
            while (!server.isClosed) {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 2_000
                        val input = socket.getInputStream()
                        val requestLine = line(input).split(' ', limit = 3)
                        require(requestLine.size == 3)
                        val headers = mutableMapOf<String, String>()
                        while (true) {
                            val header = line(input)
                            if (header.isEmpty()) break
                            val separator = header.indexOf(':')
                            require(separator > 0)
                            headers[header.substring(0, separator).lowercase(Locale.ROOT)] = header.substring(separator + 1).trim()
                        }
                        requests.put(Request(requestLine[0], requestLine[1], headers))
                        val response = body.toByteArray(Charsets.UTF_8)
                        socket.getOutputStream().apply {
                            write(("HTTP/1.1 200 OK\r\nServer: $marker\r\nContent-Type: application/json\r\n" +
                                "Content-Length: ${response.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                            write(response)
                            flush()
                        }
                    }
                } catch (error: Throwable) {
                    if (!server.isClosed) failure.set(error)
                    break
                }
            }
        }, "infrared-registration-loopback").apply { isDaemon = true; start() }

        fun assertHealthy() {
            failure.get()?.let { throw AssertionError("loopback fixture が失敗しました。", it) }
        }

        override fun close() {
            server.close()
            thread.interrupt()
            thread.join(1_000)
            assertFalse("loopback fixture が終了しませんでした。", thread.isAlive)
            assertHealthy()
        }

        private fun line(input: InputStream): String {
            val value = StringBuilder()
            while (true) {
                val next = input.read()
                require(next != -1 && value.length < 8192)
                if (next == '\n'.code) return value.toString().removeSuffix("\r")
                value.append(next.toChar())
            }
        }
    }

    private data class Request(val method: String, val path: String, val headers: Map<String, String>)
}
