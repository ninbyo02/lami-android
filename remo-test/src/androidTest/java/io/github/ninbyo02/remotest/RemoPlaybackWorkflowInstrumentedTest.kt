package io.github.ninbyo02.remotest

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.AtomicFile
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises one saved-row click per mode against loopback; it never contacts an actual Remo. */
@RunWith(AndroidJUnit4::class)
class RemoPlaybackWorkflowInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun savedSignalSendsOnePostInEachModeWithoutChangingItsOriginalData() = withSavedFixture { session ->
        val fixture = session.fixture
        val expectedShort = RemoSignal("us", 39, fixture.signal.data.take(78).toMutableList().apply {
            // Preserve all three captured frame bodies; their final OFF makes each period 45 ms.
            this[25] = 26_427
            this[51] = 26_498
            this[77] = 26_490
        })
        assertEquals(157, fixture.signal.data.size)
        assertEquals(135_000L, expectedShort.data.sumOf { it.toLong() })

        listOf(true to expectedShort, false to fixture.signal).forEach { (shortPress, expected) ->
            session.selectMode(shortPress)
            onMain {
                val send = fixtureSendButton(session.activity, fixture.name)
                assertTrue("送信前に保存行の送信ボタンが無効です。", send.isEnabled)
                assertTrue("保存行の送信クリックが処理されませんでした。", send.performClick())
            }

            val request = session.server.requests.poll(5, TimeUnit.SECONDS)
            requireNotNull(request) { "保存行のクリック後に loopback POST が届きませんでした。" }
            waitUntilIdle(session.activity, fixture.name)
            assertEquals("POST", request.method)
            assertEquals("/messages", request.path)
            assertEquals("curl", request.headers["x-requested-with"])
            // The expected data comes from the fixed capture, not the production normalizer.
            assertEquals("送信モード $shortPress の JSON", expected.toJson(), request.body)
            assertNull("1 回のクリックから複数の HTTP リクエストが発生しました。", session.server.requests.poll(200, TimeUnit.MILLISECONDS))
            assertEquals("送信によって保存済みの原信号が変わりました。", session.beforeSending, session.store.load())
            session.server.assertHealthy()
        }
    }

    @Test
    fun savedSendButtonStaysInPlaceWhileSendingAndRollingTheLog() = withSavedFixture { session ->
        session.selectMode(true)
        settleLayout()
        onMain {
            val scroll = outerScroll(session.activity)
            val send = fixtureSendButton(session.activity, session.fixture.name)
            val buttonPosition = IntArray(2).also(send::getLocationOnScreen)
            val scrollPosition = IntArray(2).also(scroll::getLocationOnScreen)
            // Keep the real saved-row button in the viewport, away from its top and bottom edges.
            scroll.scrollTo(0, scroll.scrollY + buttonPosition[1] - scrollPosition[1] - scroll.height / 2)
        }
        settleLayout()
        val initial = layoutSnapshot(session.activity, session.fixture.name)
        onMain {
            assertTrue("保存した信号の送信ボタンが画面内にありません。", fixtureSendButton(session.activity, session.fixture.name).getGlobalVisibleRect(android.graphics.Rect()))
        }

        // Each send adds two log entries; seven sends exercise removal at the twelve-entry cap.
        repeat(7) { index ->
            assertStableGeometry(initial, layoutSnapshot(session.activity, session.fixture.name), "${index + 1} 回目の送信前")
            val responseGate = session.server.holdNextResponse()
            try {
                onMain {
                    assertTrue("保存行の送信クリックが処理されませんでした。", fixtureSendButton(session.activity, session.fixture.name).performClick())
                }
                val request = session.server.requests.poll(5, TimeUnit.SECONDS)
                requireNotNull(request) { "保存行のクリック後に loopback POST が届きませんでした。" }
                assertEquals("POST", request.method)
                settleLayout()
                onMain { assertFalse("応答保留中に送信ボタンが有効です。", fixtureSendButton(session.activity, session.fixture.name).isEnabled) }
                assertStableGeometry(initial, layoutSnapshot(session.activity, session.fixture.name), "${index + 1} 回目の送信中")
            } finally {
                // Release the HTTP fixture even when an assertion fails, so cleanup can wait for idle.
                responseGate.countDown()
            }
            waitUntilIdle(session.activity, session.fixture.name)
            settleLayout()
            assertStableGeometry(initial, layoutSnapshot(session.activity, session.fixture.name), "${index + 1} 回目の送信完了後")
            assertEquals("送信によって保存済みの原信号が変わりました。", session.beforeSending, session.store.load())
            session.server.assertHealthy()
        }
    }

    private fun withSavedFixture(test: (SavedFixtureSession) -> Unit) {
        val target = instrumentation.targetContext
        val preferences = target.getSharedPreferences("remo_test", Context.MODE_PRIVATE)
        val store = RemoSignalStore(preferences)
        val hadHost = preferences.contains("host")
        val originalHost = preferences.getString("host", null)
        val hadMode = preferences.contains("short_press_playback")
        val originalMode = preferences.getBoolean("short_press_playback", true)
        val originalSignals = store.load()
        val diagnosticFile = File(target.filesDir, "remo-last-http-response.json")
        val originalDiagnostic = diagnosticFile.takeIf { it.isFile }?.readBytes()
        val fixture = SavedRemoSignal(UUID.randomUUID().toString(), "再生テスト ${UUID.randomUUID()}", capturedSignal())

        LoopbackServer().use { server ->
            var activity: RemoTestActivity? = null
            var hostWasSet = false
            var lastWrittenMode: Boolean? = null
            var primaryFailure: Throwable? = null
            try {
                store.save(originalSignals + fixture)
                val opened = instrumentation.startActivitySync(
                    Intent(target, RemoTestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                ) as RemoTestActivity
                activity = opened
                hostWasSet = true
                onMain {
                    views(opened.window.decorView).filterIsInstance<EditText>()
                        .single { it.contentDescription?.toString() == "RemoのIPアドレス" }
                        .setText(server.host)
                }
                val beforeSending = store.load()
                val session = SavedFixtureSession(opened, fixture, server, store, beforeSending) { shortPress ->
                    onMain {
                        val mode = views(opened.window.decorView).filterIsInstance<CheckBox>()
                            .single { it.text.toString() == "短押しで送信（音量ボタン向け）" }
                        if (mode.isChecked != shortPress) {
                            lastWrittenMode = shortPress
                            mode.isChecked = shortPress
                        }
                    }
                }
                test(session)
            } catch (error: Throwable) {
                primaryFailure = error
                throw error
            } finally {
                val cleanupActions = listOf<() -> Unit>(
                    {
                        activity?.let { opened ->
                            try {
                                waitUntilIdle(opened, fixture.name)
                            } finally {
                                onMain { opened.finish() }
                            }
                        }
                        instrumentation.waitForIdleSync()
                    },
                    {
                        // Remove only this test's UUID; preserve every current non-test entry.
                        val current = store.load()
                        if (current.any { it.id == fixture.id }) {
                            store.save(current.filterNot { it.id == fixture.id })
                        }
                    },
                    {
                        val editor = preferences.edit()
                        // A concurrent change to a different value belongs to the user, not this test.
                        if (hostWasSet && preferences.getString("host", null) == server.host) {
                            if (hadHost) editor.putString("host", originalHost) else editor.remove("host")
                        }
                        if (lastWrittenMode != null && preferences.getBoolean("short_press_playback", true) == lastWrittenMode) {
                            if (hadMode) editor.putBoolean("short_press_playback", originalMode)
                            else editor.remove("short_press_playback")
                        }
                        check(editor.commit()) { "テストで変更した接続先・送信モードを復元できませんでした。" }
                    },
                    {
                        // A unique Server header identifies this fixture's diagnostic write.
                        // Leave a concurrent response from another source untouched.
                        if (diagnosticFile.isFile && JSONObject(diagnosticFile.readText())
                                .optString("server") == server.marker) {
                            val atomic = AtomicFile(diagnosticFile)
                            if (originalDiagnostic == null) {
                                atomic.delete()
                            } else {
                                val output = atomic.startWrite()
                                try {
                                    output.write(originalDiagnostic)
                                    atomic.finishWrite(output)
                                } catch (error: Throwable) {
                                    atomic.failWrite(output)
                                    throw error
                                }
                            }
                        }
                    },
                )
                var cleanupFailure: Throwable? = null
                cleanupActions.forEach { action ->
                    runCatching(action).exceptionOrNull()?.let { error ->
                        if (cleanupFailure == null) cleanupFailure = error else cleanupFailure!!.addSuppressed(error)
                    }
                }
                cleanupFailure?.let { error ->
                    if (primaryFailure == null) throw error else primaryFailure.addSuppressed(error)
                }
            }
        }
    }

    private data class SavedFixtureSession(
        val activity: RemoTestActivity,
        val fixture: SavedRemoSignal,
        val server: LoopbackServer,
        val store: RemoSignalStore,
        val beforeSending: List<SavedRemoSignal>,
        val selectMode: (Boolean) -> Unit,
    )

    private data class LayoutSnapshot(
        val buttonScreenY: Int,
        val scrollY: Int,
        val contentHeight: Int,
        val statusHeight: Int,
        val statusLineHeight: Int,
        val statusLineCount: Int,
        val statusText: String,
        val focusedView: String,
    )

    private fun outerScroll(activity: RemoTestActivity): ScrollView =
        views(activity.window.decorView).filterIsInstance<ScrollView>().first()

    private fun layoutSnapshot(activity: RemoTestActivity, name: String): LayoutSnapshot = onMain {
        val scroll = outerScroll(activity)
        val position = IntArray(2).also(fixtureSendButton(activity, name)::getLocationOnScreen)
        val hostInput = views(activity.window.decorView).filterIsInstance<EditText>()
            .single { it.contentDescription?.toString() == "RemoのIPアドレス" }
        val connectionPanel = hostInput.parent as ViewGroup
        val status = (0 until connectionPanel.childCount).map(connectionPanel::getChildAt)
            .filterIsInstance<TextView>().last()
        val focus = activity.currentFocus
        LayoutSnapshot(
            position[1], scroll.scrollY, scroll.getChildAt(0).height,
            status.height, status.lineHeight, status.lineCount, status.text.toString(),
            focus?.let {
                "${it.javaClass.simpleName}(id=${it.id}, description=${it.contentDescription}, text=${(it as? TextView)?.text?.take(100)})"
            } ?: "none",
        )
    }

    private fun assertStableGeometry(expected: LayoutSnapshot, actual: LayoutSnapshot, phase: String) {
        val diagnostic = "$phase\nexpected: $expected\nactual: $actual"
        assertEquals("$diagnostic\n送信ボタンの画面上の位置が変わりました。", expected.buttonScreenY, actual.buttonScreenY)
        assertEquals("$diagnostic\n外側のスクロール位置が変わりました。", expected.scrollY, actual.scrollY)
        assertEquals("$diagnostic\n画面全体のコンテンツ高さが変わりました。", expected.contentHeight, actual.contentHeight)
    }

    private fun settleLayout() {
        instrumentation.waitForIdleSync()
        SystemClock.sleep(60)
        instrumentation.waitForIdleSync()
    }

    private fun waitUntilIdle(activity: RemoTestActivity, name: String) {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (onMain { fixtureSendButton(activity, name).isEnabled }) return
            SystemClock.sleep(25)
        }
        error("loopback 応答後も送信ボタンが有効に戻りませんでした。")
    }

    private fun fixtureSendButton(activity: RemoTestActivity, name: String): Button {
        val title = views(activity.window.decorView).filterIsInstance<TextView>()
            .single { it !is Button && it !is EditText && it.text.toString() == name }
        return views(title.parent as ViewGroup).filterIsInstance<Button>().single { it.text.toString() == "送信" }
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

    private class LoopbackServer : AutoCloseable {
        val requests = LinkedBlockingQueue<Request>()
        private val server = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        val host = "127.0.0.1:${server.localPort}"
        val marker = "RemoPlaybackLoopback/${UUID.randomUUID()}"
        private val failure = AtomicReference<Throwable?>()
        private val nextResponseGate = AtomicReference<CountDownLatch?>()
        private val thread = Thread({
            while (!server.isClosed) {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 2_000
                        val request = readRequest(socket.getInputStream())
                        val gate = nextResponseGate.getAndSet(null)
                        requests.put(request)
                        check(gate == null || gate.await(4, TimeUnit.SECONDS)) { "loopback 応答の保留が解除されませんでした。" }
                        socket.getOutputStream().apply {
                            write("HTTP/1.1 200 OK\r\nServer: $marker\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            flush()
                        }
                    }
                } catch (error: Throwable) {
                    if (!server.isClosed) failure.set(error)
                    break
                }
            }
        }, "remo-playback-ui-loopback").apply { isDaemon = true; start() }

        fun holdNextResponse(): CountDownLatch = CountDownLatch(1).also { gate ->
            check(nextResponseGate.compareAndSet(null, gate)) { "保留中の loopback 応答が残っています。" }
        }

        fun assertHealthy() {
            failure.get()?.let { throw AssertionError("loopback HTTP fixture が失敗しました。", it) }
        }

        override fun close() {
            server.close()
            thread.interrupt()
            thread.join(1_000)
            assertFalse("loopback HTTP fixture が停止しませんでした。", thread.isAlive)
            assertHealthy()
        }

        private fun readRequest(input: InputStream): Request {
            val firstLine = line(input).split(' ', limit = 3)
            require(firstLine.size == 3) { "Invalid loopback request line" }
            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = line(input)
                if (line.isEmpty()) break
                val separator = line.indexOf(':')
                require(separator > 0) { "Invalid loopback HTTP header" }
                headers[line.substring(0, separator).lowercase(java.util.Locale.ROOT)] = line.substring(separator + 1).trim()
            }
            val length = headers["content-length"]?.toInt() ?: 0
            require(length in 0..512 * 1024) { "Unexpected loopback request size" }
            val bytes = ByteArray(length)
            var offset = 0
            while (offset < length) {
                val count = input.read(bytes, offset, length - offset)
                require(count > 0) { "Truncated loopback request body" }
                offset += count
            }
            return Request(firstLine[0], firstLine[1], headers, bytes.toString(Charsets.UTF_8))
        }

        private fun line(input: InputStream): String {
            val text = StringBuilder()
            while (true) {
                val next = input.read()
                require(next != -1 && text.length < 8192) { "Incomplete loopback HTTP header" }
                if (next == '\n'.code) return text.toString().removeSuffix("\r")
                text.append(next.toChar())
            }
        }
    }

    private data class Request(val method: String, val path: String, val headers: Map<String, String>, val body: String)

    /** Six captured Sony12 frames; the fourth has a spurious 65535-us mark. */
    private fun capturedSignal() = RemoSignal("us", 39, listOf(
        2300,692,514,687,1114,688,504,693,515,687,1113,687,513,685,514,690,1103,693,513,689,586,613,513,688,579,26435,
        2302,692,557,647,1134,664,506,693,515,685,1114,688,566,634,514,685,1157,644,510,690,512,686,506,695,506,26503,
        2309,687,512,688,1113,688,505,696,613,584,1116,686,513,685,535,669,1112,685,539,663,505,694,583,616,514,26494,
        2329,670,514,686,1112,689,535,663,506,696,1111,689,511,74,65535,612,514,690,1100,697,534,666,514,688,511,690,512,26491,
        2314,685,506,693,1209,594,514,684,587,616,1108,689,514,690,509,687,1113,687,514,687,580,622,604,593,512,26496,
        2358,640,514,684,1114,687,513,688,506,693,1112,689,532,668,601,599,1112,688,543,657,515,689,501,694,514,
    ))
}
