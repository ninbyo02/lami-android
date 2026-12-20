package io.github.ninbyo02.remotest

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.AtomicFile
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.InfraredRemotesActivity
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Learning UI regression tests. All HTTP stays on loopback; no infrared send button is used. */
@RunWith(AndroidJUnit4::class)
class InfraredReceiveWaitInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val signal = RemoSignal("us", 38, listOf(9000, 4500, 560, 560, 560, 1690, 560))

    @Test
    fun emptyRemoResponsesKeepWaitingAndAcquireWithoutAnotherClick() {
        LoopbackServer(
            listOf(Response(404, ""), Response(200, "null"), Response(200, "{}"), Response(200, signal.toJson())),
        ).use { server ->
            withFixture(server) { activity, store, fixture ->
                settleLayout()
                val initialLayout = learningLayout(activity)
                onMain {
                    assertFalse(button(activity, SAVE).isEnabled)
                    click(activity, LEARN)
                }
                assertLearningRequest(requireNotNull(server.requests.poll(5, TimeUnit.SECONDS)))
                settleLayout()
                assertEquals("受信待ちで取得ボタンや画面の位置が変わりました。", initialLayout, learningLayout(activity))
                repeat(3) {
                    assertLearningRequest(requireNotNull(server.requests.poll(5, TimeUnit.SECONDS)))
                }
                waitUntil("空の応答の後に、追加クリックなしで信号を取得できませんでした。") {
                    onMain { button(activity, SAVE).isEnabled }
                }
                onMain {
                    assertTrue(texts(activity).contains("38 kHz / 7区間"))
                    assertTrue("登録前に保存可否とスマホ送信の診断が表示されません。", texts(activity).any {
                        it.contains("保存できます") && it.contains("スマホ送信の入力条件")
                    })
                    assertFalse(button(activity, CANCEL).isEnabled)
                    assertTrue(button(activity, LEARN).isEnabled)
                }
                settleLayout()
                assertEquals("取得完了後に取得ボタンや画面の位置が変わりました。", initialLayout, learningLayout(activity))
                assertNull("取得成功後も HTTP の再試行が続いています。", server.requests.poll(250, TimeUnit.MILLISECONDS))
                assertTrue(store.load().single { it.id == fixture.id }.actions.isEmpty())
                server.assertHealthy()
            }
        }
    }

    @Test
    fun cancellingAnInFlightReceiveDoesNotAcceptItsLateSignal() {
        val gate = CountDownLatch(1)
        LoopbackServer(listOf(Response(200, signal.toJson(), gate, allowDisconnect = true))).use { server ->
            withFixture(server) { activity, store, fixture ->
                onMain { click(activity, LEARN) }
                assertLearningRequest(requireNotNull(server.requests.poll(5, TimeUnit.SECONDS)))
                onMain {
                    assertFalse(button(activity, SAVE).isEnabled)
                    click(activity, CANCEL)
                }
                waitUntil("受信中止の表示が出ませんでした。") {
                    onMain { texts(activity).contains(CANCELLED) }
                }
                gate.countDown()
                assertNotNull("保留した応答の処理が終了しませんでした。", server.responsesCompleted.poll(5, TimeUnit.SECONDS))
                // Allow the worker result and main-thread callback to settle after the late response.
                SystemClock.sleep(250)
                instrumentation.waitForIdleSync()
                onMain {
                    assertTrue("遅れて届いた信号が中止表示を置き換えました。", texts(activity).contains(CANCELLED))
                    assertFalse("中止後の信号で登録ボタンが有効になりました。", button(activity, SAVE).isEnabled)
                    assertTrue(button(activity, LEARN).isEnabled)
                    assertFalse(button(activity, CANCEL).isEnabled)
                    assertFalse(texts(activity).contains("38 kHz / 7区間"))
                }
                assertNull("中止後も HTTP の再試行が続いています。", server.requests.poll(250, TimeUnit.MILLISECONDS))
                assertTrue(store.load().single { it.id == fixture.id }.actions.isEmpty())
                server.assertHealthy()
            }
        }
    }

    @Test
    fun aNonRemo404StopsOnceAndExposesItsHttpDetails() {
        LoopbackServer(listOf(Response(404, "not a Remo endpoint")), remo = false).use { server ->
            withFixture(server) { activity, store, fixture ->
                onMain { click(activity, LEARN) }
                assertLearningRequest(requireNotNull(server.requests.poll(5, TimeUnit.SECONDS)))
                waitUntil("Remo 以外の 404 がエラー表示になりませんでした。") {
                    onMain { texts(activity).contains(FAILED) && button(activity, LEARN).isEnabled }
                }
                onMain {
                    assertFalse(button(activity, SAVE).isEnabled)
                    assertFalse(button(activity, CANCEL).isEnabled)
                    assertFalse("取得中の表示が残りました。", texts(activity).any { it.contains("取得中") })
                    assertTrue(button(activity, DETAILS).isEnabled)
                    click(activity, DETAILS)
                }
                instrumentation.waitForIdleSync()
                if (Build.VERSION.SDK_INT >= 29) {
                    onMain {
                        val popupTexts = WindowInspector.getGlobalWindowViews()
                            .filterNot { it === activity.window.decorView }
                            .flatMap(::views).filterIsInstance<TextView>().map { it.text.toString() }
                        assertTrue("詳細画面に HTTP 404 がありません。$popupTexts", popupTexts.any {
                            it.replace(" ", "").contains("HTTP404")
                        })
                        WindowInspector.getGlobalWindowViews().flatMap(::views).filterIsInstance<Button>()
                            .singleOrNull { it.text.toString() == "閉じる" }?.performClick()
                    }
                }
                assertNull("Remo 以外の 404 を繰り返し取得しています。", server.requests.poll(750, TimeUnit.MILLISECONDS))
                assertTrue(store.load().single { it.id == fixture.id }.actions.isEmpty())
                server.assertHealthy()
            }
        }
    }

    @Test
    fun onlyTheExactIncompleteRemoPrefixRecoversAndOtherMalformedJsonStillFails() {
        val validGate = CountDownLatch(1)
        LoopbackServer(listOf(
            Response(200, "{\"format\":\"us\",\"freq\":38,\"data\":["),
            Response(200, signal.toJson(), validGate),
        )).use { server ->
            withFixture(server) { activity, store, fixture ->
                val parserHistory = File(instrumentation.targetContext.filesDir, "remo-last-read-error.json")
                val previousParserHistory = parserHistory.takeIf { it.isFile }?.readBytes()
                onMain { click(activity, LEARN) }
                repeat(2) { assertLearningRequest(requireNotNull(server.requests.poll(5, TimeUnit.SECONDS))) }
                waitUntil("未完了データを読み直している段階が表示されません。") {
                    onMain { texts(activity).any { it.contains("Remoに接続済み・信号を再確認中") } && !button(activity, SAVE).isEnabled }
                }
                validGate.countDown()
                waitUntil("未完了データの後に追加操作なしで取得できません。") { onMain { button(activity, SAVE).isEnabled } }
                assertNull("取得後もGETを繰り返しています。", server.requests.poll(250, TimeUnit.MILLISECONDS))
                val latest = JSONObject(File(instrumentation.targetContext.filesDir, RemoDiagnostics.RECEIVE_ATTEMPT_FILE).readText())
                assertEquals("success", latest.getString("outcome"))
                assertEquals("http://${server.host}/messages", latest.getString("endpoint"))
                assertEquals(200, latest.getInt("http_status"))
                assertFalse(latest.getBoolean("new_button_press_verified"))
                assertArrayEquals("復旧した未完了応答が前の解析エラー履歴を上書きしました。", previousParserHistory,
                    parserHistory.takeIf { it.isFile }?.readBytes())
                assertTrue(store.load().single { it.id == fixture.id }.actions.isEmpty())
                server.assertHealthy()
            }
        }

        // A pulse value makes this a different malformed response: never repair or retry it.
        val malformed = "{\"format\":\"us\",\"freq\":38,\"data\":[500,"
        LoopbackServer(listOf(Response(200, malformed))).use { server ->
            withFixture(server) { activity, store, fixture ->
                onMain { click(activity, LEARN) }
                assertLearningRequest(requireNotNull(server.requests.poll(5, TimeUnit.SECONDS)))
                waitUntil("別の不正JSONがエラーとして表示されません。") {
                    onMain { button(activity, LEARN).isEnabled && texts(activity).any { it.contains("JSON") } }
                }
                onMain { assertFalse(button(activity, SAVE).isEnabled); assertTrue(button(activity, DETAILS).isEnabled) }
                assertNull("別の不正JSONを自動で取得し直しました。", server.requests.poll(750, TimeUnit.MILLISECONDS))
                val latest = JSONObject(File(instrumentation.targetContext.filesDir, RemoDiagnostics.RECEIVE_ATTEMPT_FILE).readText())
                assertEquals("failure", latest.getString("outcome"))
                assertEquals("INVALID_RESPONSE", latest.getString("error_kind"))
                assertEquals(malformed, latest.getString("body"))
                assertTrue(store.load().single { it.id == fixture.id }.actions.isEmpty())
                server.assertHealthy()
            }
        }
    }

    @Test
    fun aReadTimeoutRecoversThenCancellationRetainsItsOwnDiagnosticDespiteTheLateResponse() {
        val validGate = CountDownLatch(1)
        val lateGate = CountDownLatch(1)
        LoopbackServer(listOf(
            Response(200, signal.toJson(), allowDisconnect = true, delayMillis = 6_000),
            Response(200, signal.toJson(), validGate),
            Response(200, signal.toJson(), lateGate, allowDisconnect = true),
        )).use { server ->
            withFixture(server) { activity, store, fixture ->
                val parserHistory = File(instrumentation.targetContext.filesDir, "remo-last-read-error.json")
                val previousParserHistory = parserHistory.takeIf { it.isFile }?.readBytes()
                onMain { click(activity, LEARN) }
                assertLearningRequest(requireNotNull(server.requests.poll(5, TimeUnit.SECONDS)))
                // The first response deliberately exceeds the real client's five-second timeout.
                assertLearningRequest(requireNotNull(server.requests.poll(8, TimeUnit.SECONDS)))
                waitUntil("通信の再確認中の段階が表示されません。") {
                    onMain { texts(activity).any { it.contains("通信を再確認中") } && !button(activity, SAVE).isEnabled }
                }
                validGate.countDown()
                waitUntil("タイムアウト後に追加操作なしで信号を取得できません。") { onMain { button(activity, SAVE).isEnabled } }
                val latestFile = File(instrumentation.targetContext.filesDir, RemoDiagnostics.RECEIVE_ATTEMPT_FILE)
                assertEquals("success", JSONObject(latestFile.readText()).getString("outcome"))
                assertNull(server.requests.poll(200, TimeUnit.MILLISECONDS))
                assertEquals(0, requireNotNull(server.responsesCompleted.poll(2, TimeUnit.SECONDS)))
                assertEquals(1, requireNotNull(server.responsesCompleted.poll(2, TimeUnit.SECONDS)))

                onMain { click(activity, "取り直す") }
                instrumentation.waitForIdleSync()
                onMain { click(activity, LEARN) }
                assertLearningRequest(requireNotNull(server.requests.poll(5, TimeUnit.SECONDS)))
                onMain { click(activity, CANCEL); assertFalse(button(activity, SAVE).isEnabled) }
                val cancelledBytes = latestFile.readBytes()
                val cancelled = JSONObject(cancelledBytes.toString(Charsets.UTF_8))
                assertEquals("cancelled", cancelled.getString("outcome"))
                assertEquals("CANCELLED", cancelled.getString("error_kind"))
                assertEquals("http://${server.host}/messages", cancelled.getString("endpoint"))
                lateGate.countDown()
                assertEquals(2, requireNotNull(server.responsesCompleted.poll(5, TimeUnit.SECONDS)))
                SystemClock.sleep(250)
                instrumentation.waitForIdleSync()
                assertArrayEquals("遅い応答が取消の診断を置き換えました。", cancelledBytes, latestFile.readBytes())
                assertArrayEquals("通信失敗が前の解析エラー履歴を上書きしました。", previousParserHistory,
                    parserHistory.takeIf { it.isFile }?.readBytes())
                onMain { assertFalse(button(activity, SAVE).isEnabled); assertTrue(texts(activity).contains(CANCELLED)) }
                assertNull("取消後もGETを繰り返しました。", server.requests.poll(250, TimeUnit.MILLISECONDS))
                assertTrue(store.load().single { it.id == fixture.id }.actions.isEmpty())
                server.assertHealthy()
            }
        }
    }

    private fun withFixture(
        server: LoopbackServer,
        test: (InfraredRemotesActivity, InfraredRemoteStore, IrRemoteDevice) -> Unit,
    ) {
        val target = instrumentation.targetContext
        val preferences = target.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val store = InfraredRemoteStore(preferences)
        val hadHost = preferences.contains("host")
        val originalHost = preferences.getString("host", null)
        val hadSelection = preferences.contains("selected_device_id")
        val originalSelection = preferences.getString("selected_device_id", null)
        val fixture = IrRemoteDevice(UUID.randomUUID().toString(), "受信待ちテスト ${UUID.randomUUID()}", "照明")
        val diagnosticSnapshots = listOf("remo-last-http-response.json", "remo-last-read-error.json",
            RemoDiagnostics.RECEIVE_ATTEMPT_FILE).associate { name ->
            val file = File(target.filesDir, name)
            file to file.takeIf { it.isFile }?.readBytes()
        }
        var activity: InfraredRemotesActivity? = null
        var primaryFailure: Throwable? = null
        try {
            // Let a fresh install perform its ordinary legacy import before appending a fixture.
            val initial = openActivity().also { activity = it }
            instrumentation.waitForIdleSync()
            onMain { initial.finish() }
            instrumentation.waitForIdleSync()
            val baseline = store.load()
            store.save(baseline + fixture, expected = baseline)
            check(preferences.edit().putString("selected_device_id", fixture.id).commit())
            val opened = openActivity().also { activity = it }
            instrumentation.waitForIdleSync()
            onMain {
                views(opened.window.decorView).filterIsInstance<Button>().single { it.tag == "remote-learning-connection-toggle" }.performClick()
                input(opened, "学習用RemoのIPアドレス").setText(server.host)
                input(opened, "登録するボタン名").setText("受信待ちを検証するボタン")
                views(opened.window.decorView).filterIsInstance<Button>().single { it.tag == "remote-learning-next" }.performClick()
            }
            instrumentation.waitForIdleSync()
            test(opened, store, fixture)
            baseline.forEach { prior ->
                assertEquals("既存の機器が変更されました。", prior, store.load().single { it.id == prior.id })
            }
        } catch (error: Throwable) {
            primaryFailure = error
            throw error
        } finally {
            server.releaseHeldResponses()
            val cleanup = listOf<() -> Unit>(
                {
                    activity?.let { current -> onMain { current.finish() } }
                    instrumentation.waitForIdleSync()
                    server.awaitIdle()
                },
                {
                    // Reload now, removing only this UUID and preserving any new non-test device.
                    val current = store.load()
                    if (current.any { it.id == fixture.id }) store.save(current.filterNot { it.id == fixture.id }, expected = current)
                },
                {
                    val editor = preferences.edit()
                    if (preferences.getString("host", null) == server.host) {
                        if (hadHost) editor.putString("host", originalHost) else editor.remove("host")
                    }
                    if (preferences.getString("selected_device_id", null) == fixture.id) {
                        if (hadSelection) editor.putString("selected_device_id", originalSelection)
                        else editor.remove("selected_device_id")
                    }
                    check(editor.commit()) { "テスト用の接続先・機器選択を復元できませんでした。" }
                },
                {
                    diagnosticSnapshots.forEach { (file, original) ->
                        // A cancelled/transport-only attempt has no Server header but retains its endpoint.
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
                if (primaryFailure == null) throw error else primaryFailure.addSuppressed(error)
            }
        }
    }

    private fun assertLearningRequest(request: Request) {
        assertEquals("GET", request.method)
        assertEquals("/messages", request.path)
        assertEquals("curl", request.headers["x-requested-with"])
    }

    private fun settleLayout() {
        instrumentation.waitForIdleSync()
        SystemClock.sleep(60)
        instrumentation.waitForIdleSync()
    }

    private fun learningLayout(activity: Activity): LearningLayout = onMain {
        val footer = views(activity.window.decorView).single { it.tag == "remote-learning-actions" }
        val position = IntArray(2).also(footer::getLocationOnScreen)
        LearningLayout(position[1], footer.height)
    }

    // The card content intentionally changes between preparation, receive, and review.
    // The user's primary action remains at the same fixed footer position.
    private data class LearningLayout(val footerScreenY: Int, val footerHeight: Int)

    private fun openActivity(): InfraredRemotesActivity {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (activity is InfraredRemotesActivity && stage == Stage.CREATED) {
                val forbidden: (RemoSignal) -> Unit = { error("Receive UI tests must never transmit infrared") }
                InfraredRemotesActivity::class.java.getDeclaredField("transmitSignal").apply { isAccessible = true }.set(activity, forbidden)
            }
        }
        monitor.addLifecycleCallback(callback)
        val activity = try { instrumentation.startActivitySync(
            InfraredRemotesActivity.learningIntent(instrumentation.targetContext).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as InfraredRemotesActivity } finally { monitor.removeLifecycleCallback(callback) }
        instrumentation.waitForIdleSync()
        onMain {
            val method = views(activity.window.decorView).filterIsInstance<android.widget.Spinner>()
                .single { it.contentDescription?.toString() == "ボタンの登録方法" }
            method.setSelection((0 until method.count).single {
                method.getItemAtPosition(it).toString() == "Remoで学習して登録"
            })
        }
        instrumentation.waitForIdleSync()
        return activity
    }

    private fun input(activity: Activity, description: String) = views(activity.window.decorView)
        .filterIsInstance<EditText>().single { it.contentDescription?.toString() == description }

    private fun button(activity: Activity, label: String) = views(activity.window.decorView)
        .filterIsInstance<Button>().single { it.text.toString() == label }

    private fun texts(activity: Activity) = views(activity.window.decorView)
        .filterIsInstance<TextView>().map { it.text.toString() }

    private fun click(activity: Activity, label: String) {
        val button = button(activity, label)
        assertTrue("「$label」が非表示です。", button.isShown)
        assertTrue("「$label」が無効です。", button.isEnabled)
        assertTrue("「$label」のクリックが処理されませんでした。", button.performClick())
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

    private data class Response(
        val status: Int,
        val body: String,
        val gate: CountDownLatch? = null,
        val allowDisconnect: Boolean = false,
        val delayMillis: Long = 0,
    )

    private class LoopbackServer(private val responses: List<Response>, remo: Boolean = true) : AutoCloseable {
        val requests = LinkedBlockingQueue<Request>()
        val responsesCompleted = LinkedBlockingQueue<Int>()
        private val server = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        val host = "127.0.0.1:${server.localPort}"
        val marker = if (remo) "Remo/receive-wait-${UUID.randomUUID()}" else "Other/${UUID.randomUUID()}"
        private val failure = AtomicReference<Throwable?>()
        private val activeSocket = AtomicReference<Socket?>()
        private val thread = Thread({
            var index = 0
            while (!server.isClosed) {
                try {
                    server.accept().use { socket ->
                        activeSocket.set(socket)
                        try {
                            socket.soTimeout = 2_000
                            val requestLine = line(socket.getInputStream()).split(' ', limit = 3)
                            require(requestLine.size == 3)
                            val headers = mutableMapOf<String, String>()
                            while (true) {
                                val header = line(socket.getInputStream())
                                if (header.isEmpty()) break
                                val separator = header.indexOf(':')
                                require(separator > 0)
                                headers[header.substring(0, separator).lowercase(Locale.ROOT)] =
                                    header.substring(separator + 1).trim()
                            }
                            requests.put(Request(requestLine[0], requestLine[1], headers))
                            val response = responses.getOrNull(index) ?: Response(500, "unexpected extra request")
                            if (response.delayMillis > 0) Thread.sleep(response.delayMillis)
                            check(response.gate?.await(4, TimeUnit.SECONDS) != false) {
                                "保留した loopback 応答が解除されませんでした。"
                            }
                            try {
                                val body = response.body.toByteArray(Charsets.UTF_8)
                                socket.getOutputStream().apply {
                                    write(("HTTP/1.1 ${response.status} Fixture\r\nServer: $marker\r\n" +
                                        "Content-Type: application/json\r\nContent-Length: ${body.size}\r\n" +
                                        "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                                    write(body)
                                    flush()
                                }
                            } catch (error: IOException) {
                                if (!response.allowDisconnect) throw error
                            }
                            responsesCompleted.put(index++)
                        } finally {
                            activeSocket.compareAndSet(socket, null)
                        }
                    }
                } catch (error: Throwable) {
                    if (!server.isClosed) failure.set(error)
                    break
                }
            }
        }, "infrared-receive-wait-loopback").apply { isDaemon = true; start() }

        fun releaseHeldResponses() = responses.forEach { it.gate?.countDown() }

        fun awaitIdle() {
            val deadline = SystemClock.elapsedRealtime() + 2_000
            while (activeSocket.get() != null && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(10)
            check(activeSocket.get() == null) { "loopback 応答の後処理が終了しませんでした。" }
            assertHealthy()
        }

        fun assertHealthy() {
            failure.get()?.let { throw AssertionError("loopback HTTP fixture が失敗しました。", it) }
        }

        override fun close() {
            releaseHeldResponses()
            server.close()
            activeSocket.get()?.close()
            thread.interrupt()
            thread.join(1_000)
            assertFalse("loopback HTTP fixture が終了しませんでした。", thread.isAlive)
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

    private companion object {
        const val LEARN = "信号を取得"
        const val SAVE = "選択した機器にボタンを登録"
        const val CANCEL = "受信待ちを中止"
        const val DETAILS = "受信の詳しい状況"
        const val CANCELLED = "受信待ちを中止しました。"
        const val FAILED = "受信データを取得できませんでした。"
    }
}
