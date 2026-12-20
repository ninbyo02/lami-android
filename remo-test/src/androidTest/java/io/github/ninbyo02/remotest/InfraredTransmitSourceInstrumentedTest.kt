package io.github.ninbyo02.remotest

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.Spinner
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.github.ninbyo02.lami.infrared.*
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Every transport remains on loopback. No PHONE source is selected while an Activity is open. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class InfraredTransmitSourceInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun genericRemoSendPreservesTheRegisteredCarrierWithExactlyOnePost() =
        withFixture { fixture, server ->
            val activity = fixture.open(fixture.generic)
            onMain {
                assertTrue((tagged(activity, "infrared-transmit-source") as TextView).text.contains("Nature Remo"))
                val send = tagged(activity, "remote-action:${fixture.generic.actions.single().id}") as Button
                assertTrue(send.isEnabled)
                assertTrue(send.contentDescription.toString().contains("Nature Remo"))
                send.performClick(); send.performClick()
            }
            val request = requireNotNull(server.requests.poll(5, TimeUnit.SECONDS))
            assertPost(request)
            assertEquals(fixture.generic.actions.single().signal, RemoSignal.parse(request.body))
            fixture.idle(activity)
            assertNull("単発操作がHTTPで繰り返されました。", server.requests.poll(250, TimeUnit.MILLISECONDS))
            fixture.assertPreserved()
        }

    @Test fun remoLightingUsesSingleClicksAndExplicitLearningChannelConfigurationUsesTheSameSource() =
        withFixture { fixture, server ->
            val activity = fixture.open(fixture.lighting)
            onMain {
                val brighter = tagged(activity, "remote-lighting-operation:BRIGHTER") as Button
                assertTrue(brighter.isEnabled)
                assertFalse("Remoに長押し送信を割り当てています。", brighter.isLongClickable)
                assertFalse(brighter.performLongClick())
            }
            assertNull("長押し処理がHTTPを開始しました。", server.requests.poll(200, TimeUnit.MILLISECONDS))
            onMain { tagged(activity, "remote-lighting-operation:BRIGHTER").performClick() }
            assertEquals(PanasonicLightingOperation.BRIGHTER,
                identifyPanasonicLightingPreset(RemoSignal.parse(requireNotNull(server.requests.poll(5, TimeUnit.SECONDS)).body))?.operation)
            fixture.idle(activity)
            assertNull(server.requests.poll(250, TimeUnit.MILLISECONDS))
            fixture.finish()
            val learning = fixture.open(fixture.lighting, learning = true)
            onMain {
                val open = tagged(learning, "lighting-channel-settings-open")
                if (!open.isShown) tagged(learning, "remote-device-settings-toggle").performClick()
            }
            instrumentation.waitForIdleSync()
            onMain { tagged(learning, "lighting-channel-settings-open").performClick() }
            instrumentation.waitForIdleSync()
            assertNull("設定画面を開くだけで送信しました。", server.requests.poll(200, TimeUnit.MILLISECONDS))
            val configuration = fixture.lighting.actions.single {
                identifyPanasonicLightingPreset(it.signal)?.operation == PanasonicLightingOperation.CHANNEL_CONFIRM
            }
            onMain {
                val button = popupViews(learning).single { it.tag == "lighting-configuration-send:${configuration.id}" } as Button
                assertTrue(button.isEnabled && button.contentDescription.toString().contains("Nature Remo"))
                button.performClick()
            }
            val request = requireNotNull(server.requests.poll(5, TimeUnit.SECONDS))
            assertPost(request)
            assertEquals(PanasonicLightingOperation.CHANNEL_CONFIRM, identifyPanasonicLightingPreset(RemoSignal.parse(request.body))?.operation)
            fixture.idle(learning)
            fixture.assertPreserved()
        }

    @Test fun remoAcStateAndAuxiliarySendOnceAndQueuedSourceChangesRejectBothDestinations() =
        withFixture { fixture, server ->
            LoopbackRemo().use { other ->
                val activity = fixture.open(fixture.ac)
                onMain {
                    val cool = tagged(activity, "ac-operation:COOL") as Button
                    assertTrue(cool.isEnabled)
                    cool.performClick()
                }
                val cooling = requireNotNull(server.requests.poll(5, TimeUnit.SECONDS))
                assertPost(cooling)
                assertEquals(ToshibaAcMode.COOL, identifyToshibaAcState(RemoSignal.parse(cooling.body))?.mode)
                fixture.idle(activity)
                onMain { tagged(activity, "ac-operation:DIRECTION").performClick() }
                val direction = requireNotNull(server.requests.poll(5, TimeUnit.SECONDS))
                assertPost(direction)
                assertEquals(toshibaAcDirectionSignal(ToshibaAcDirection.TOP), RemoSignal.parse(direction.body))
                fixture.idle(activity)

                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val worker = InfraredRemotesActivity::class.java.getDeclaredField("worker")
                    .apply { isAccessible = true }.get(activity) as ExecutorService
                worker.submit { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                try {
                    onMain { tagged(activity, "ac-operation:DIRECTION").performClick() }
                    fixture.selectEndpoint(other.host)
                } finally { release.countDown() }
                fixture.idle(activity)
                assertNull("古い送信先へ送信しました。", server.requests.poll(300, TimeUnit.MILLISECONDS))
                assertNull("選択していない新しい送信先へ切り替えて送信しました。", other.requests.poll(300, TimeUnit.MILLISECONDS))
                onMain {
                    val status = tagged(activity, "remote-ui-status") as TextView
                    assertTrue(status.text.toString().contains("送信元"))
                }
                fixture.assertPreserved()
            }
        }

    private inner class Fixture(private val server: LoopbackRemo) {
        private val context = instrumentation.targetContext
        private val preferences = context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        private val sourcePreferences = context.getSharedPreferences(InfraredTransmitSettingsStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        private val store = InfraredRemoteStore(preferences)
        private val sourceStore = InfraredTransmitSettingsStore(sourcePreferences)
        private val baseline = store.load()
        private val originalStorage = preferences.getString(InfraredRemoteStore.STORAGE_KEY, null)
        private val hadSelection = preferences.contains("selected_device_id")
        private val selection = preferences.getString("selected_device_id", null)
        private val originalSource = sourcePreferences.getString(InfraredTransmitSettingsStore.STORAGE_KEY, null)
        private var writtenSource: String? = null
        val generic = IrRemoteDevice(UUID.randomUUID().toString(), "送信元テスト", "扇風機", listOf(
            IrRemoteAction(UUID.randomUUID().toString(), "単発", RemoSignal("us", 31, listOf(500, 600, 500)), IrPlaybackMode.ORIGINAL)))
        val lighting = IrRemoteDevice(UUID.randomUUID().toString(), "送信元テスト照明", "照明",
            PanasonicLightingOperation.values().map { IrRemoteAction(UUID.randomUUID().toString(), it.label,
                panasonicLightingSignal(it, 1, 38), IrPlaybackMode.ORIGINAL, signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE) },
            RemoteModel.PANASONIC_HK9488.id)
        val ac = IrRemoteDevice(UUID.randomUUID().toString(), "送信元テストエアコン", "エアコン",
            appendToshibaAcActions(emptyList()).actions, RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id)
        private val own = listOf(generic, lighting, ac)
        private val ids = own.map { it.id }.toSet()
        private var activity: InfraredRemotesActivity? = null

        fun setUp() {
            sourceStore.load() // Do not replace corrupted settings with a fixture default.
            selectEndpoint(server.host)
            val current = store.load()
            store.save(current + own, expected = current)
        }

        fun selectEndpoint(host: String) {
            sourceStore.save(InfraredTransmitSettings(InfraredTransmitSource.NATURE_REMO, host))
            writtenSource = sourcePreferences.getString(InfraredTransmitSettingsStore.STORAGE_KEY, null)
        }

        fun open(device: IrRemoteDevice, learning: Boolean = false): InfraredRemotesActivity {
            finish()
            check(sourceStore.load().source == InfraredTransmitSource.NATURE_REMO)
            check(preferences.edit().putString("selected_device_id", device.id).commit())
            val intent = if (learning) InfraredRemotesActivity.learningIntent(context) else InfraredRemotesActivity.operationIntent(context)
            val guardedRouter = InfraredTransmitRouter(
                loadSettings = sourceStore::load,
                phoneCapabilities = { throw AssertionError("Source tests must never query PHONE capabilities") },
                phoneTransmit = { throw AssertionError("Source tests must never emit physical infrared") },
                // The default Remo transport retains the production HTTP implementation.
            )
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            val callback = ActivityLifecycleCallback { created, stage ->
                if (created is InfraredRemotesActivity && stage == Stage.CREATED) {
                    InfraredRemotesActivity::class.java.getDeclaredField("transmitRouter\$delegate")
                        .apply { isAccessible = true }.set(created, lazyOf(guardedRouter))
                }
            }
            monitor.addLifecycleCallback(callback)
            val opened = try {
                instrumentation.startActivitySync(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as InfraredRemotesActivity
            } finally { monitor.removeLifecycleCallback(callback) }
            return opened.also {
                activity = it
                instrumentation.waitForIdleSync()
                waitUntil { onMain { it.hasWindowFocus() } }
            }
        }

        fun idle(activity: InfraredRemotesActivity) = waitUntil { onMain {
            views(activity.window.decorView).filterIsInstance<Spinner>()
                .single { it.contentDescription?.toString() == "操作する機器" }.isEnabled
        } }

        fun finish() {
            activity?.let { onMain { it.finish() } }
            activity = null
            instrumentation.waitForIdleSync()
        }

        fun assertPreserved() {
            val current = store.load()
            baseline.forEach { prior -> assertEquals(prior, current.single { it.id == prior.id }) }
            own.forEach { expected -> assertEquals(expected, current.single { it.id == expected.id }) }
        }

        fun cleanUp() {
            finish()
            val current = store.load()
            val remaining = current.filterNot { it.id in ids }
            if (remaining != current) store.save(remaining, expected = current)
            // Restore the original representation only if all non-fixture data stayed unchanged.
            if (remaining == baseline && preferences.getString(InfraredRemoteStore.STORAGE_KEY, null) == InfraredRemoteJson.encode(baseline)) {
                val editor = preferences.edit()
                if (originalStorage == null) editor.remove(InfraredRemoteStore.STORAGE_KEY) else editor.putString(InfraredRemoteStore.STORAGE_KEY, originalStorage)
                check(editor.commit())
            }
            if (preferences.getString("selected_device_id", null) in ids) {
                val editor = preferences.edit()
                if (hadSelection) editor.putString("selected_device_id", selection) else editor.remove("selected_device_id")
                check(editor.commit())
            }
            ToshibaAcStateStore(context).remove(ac.id)
            ToshibaAcAuxStateStore(context).remove(ac.id)
            if (sourcePreferences.getString(InfraredTransmitSettingsStore.STORAGE_KEY, null) == writtenSource) {
                val editor = sourcePreferences.edit()
                if (originalSource == null) editor.remove(InfraredTransmitSettingsStore.STORAGE_KEY)
                else editor.putString(InfraredTransmitSettingsStore.STORAGE_KEY, originalSource)
                check(editor.commit())
            }
        }
    }

    private fun withFixture(test: (Fixture, LoopbackRemo) -> Unit) {
        LoopbackRemo().use { server ->
            val fixture = Fixture(server)
            var primary: Throwable? = null
            try { fixture.setUp(); test(fixture, server) }
            catch (error: Throwable) { primary = error; throw error }
            finally { try { fixture.cleanUp() } catch (error: Throwable) {
                if (primary == null) throw error else primary.addSuppressed(error)
            } }
        }
    }

    private data class Request(val method: String, val path: String, val headers: Map<String, String>, val body: String)
    private class LoopbackRemo : AutoCloseable {
        private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        private val open = AtomicBoolean(true)
        val host = "http://127.0.0.1:${socket.localPort}"
        val requests = LinkedBlockingQueue<Request>()
        private val thread = Thread({
            while (open.get()) try {
                socket.accept().use { client ->
                    client.soTimeout = 5_000
                    val reader = client.getInputStream().bufferedReader(Charsets.UTF_8)
                    val first = reader.readLine().split(' ')
                    val headers = linkedMapOf<String, String>()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        val split = line.indexOf(':')
                        if (split > 0) headers[line.substring(0, split).lowercase(Locale.ROOT)] = line.substring(split + 1).trim()
                    }
                    val size = headers["content-length"]?.toIntOrNull() ?: 0
                    require(size in 0..1_048_576)
                    val body = CharArray(size)
                    var count = 0
                    while (count < size) { val n = reader.read(body, count, size - count); check(n > 0); count += n }
                    requests += Request(first[0], first[1], headers, String(body))
                    client.getOutputStream().apply { write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); flush() }
                }
            } catch (_: SocketException) { if (open.get()) throw IllegalStateException("Loopback socket failed") }
        }, "remo-source-loopback").apply { isDaemon = true; start() }
        override fun close() { open.set(false); socket.close(); thread.join(1_000) }
    }

    private fun assertPost(request: Request) {
        assertEquals("POST", request.method); assertEquals("/messages", request.path)
        assertEquals("curl", request.headers["x-requested-with"])
    }
    private fun tagged(activity: InfraredRemotesActivity, tag: String) = views(activity.window.decorView).single { it.tag == tag }
    private fun popupViews(activity: InfraredRemotesActivity) = (WindowInspector.getGlobalWindowViews() + activity.window.decorView).flatMap(::views).distinct()
    private fun views(view: View): List<View> = listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList()
    private fun waitUntil(condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 7_000
        while (!condition()) { if (SystemClock.elapsedRealtime() >= deadline) fail("送信元テストの処理が完了しません。"); SystemClock.sleep(15) }
    }
    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return checkNotNull(result).getOrThrow()
    }
}
