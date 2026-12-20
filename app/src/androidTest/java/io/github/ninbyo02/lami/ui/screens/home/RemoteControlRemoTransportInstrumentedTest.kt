package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.hardware.ConsumerIrManager
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.Spinner
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.infrared.*
import io.github.ninbyo02.remotest.RemoLocalClient
import io.github.ninbyo02.remotest.RemoSignal
import io.github.ninbyo02.remotest.RemoDiagnostics
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject

/** Production Android adapter and HTTP client, isolated stores and no accessible phone emitter. */
@RunWith(AndroidJUnit4::class)
class RemoteControlRemoTransportInstrumentedTest {
    @Test fun openingAResultSelectsItsDeviceAndARequestedSourceChangeDoesNotTransmit() {
        assumeTrue(Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish")
        assumeTrue(InstrumentationRegistry.getArguments().getString("remoteActivitySandbox") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val registration = context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val routing = context.getSharedPreferences(InfraredTransmitSettingsStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val savedDevices = registration.getString(InfraredRemoteStore.STORAGE_KEY, null)
        val savedSelection = registration.getString("selected_device_id", null)
        val savedRouting = routing.getString(InfraredTransmitSettingsStore.STORAGE_KEY, null)
        val signal = panasonicLightingSignal(PanasonicLightingOperation.FULL_ON, 1, 38)
        val action = IrRemoteAction("full", "全灯", signal, IrPlaybackMode.ORIGINAL,
            signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)
        val devices = listOf(
            IrRemoteDevice("other-light", "書斎の照明", "照明", listOf(action.copy(id = "other-full"))),
            IrRemoteDevice("result-light", "リビング照明", "照明", listOf(action)),
        )
        LoopbackRemo(signal).use { remo ->
            val settings = InfraredTransmitSettingsStore(routing)
            try {
                val remotes = InfraredRemoteStore(registration)
                remotes.save(devices, expected = remotes.load())
                assertTrue(registration.edit().putString("selected_device_id", "other-light").commit())
                settings.save(InfraredTransmitSettings(InfraredTransmitSource.PHONE, remo.origin))
                val intent = InfraredRemotesActivity.operationIntent(context, deviceId = "result-light")
                ActivityScenario.launch<InfraredRemotesActivity>(intent).use { scenario ->
                    scenario.onActivity { activity ->
                        fun findDeviceSpinner(view: View): Spinner? =
                            if (view is Spinner && view.contentDescription == "操作する機器") view
                            else (view as? ViewGroup)?.let { group ->
                                (0 until group.childCount).firstNotNullOfOrNull { findDeviceSpinner(group.getChildAt(it)) }
                            }
                        assertTrue(findDeviceSpinner(activity.window.decorView)?.selectedItem.toString().contains("リビング照明"))
                        activity.window.decorView.findViewWithTag<Button>("infrared-transmit-source-change").performClick()
                    }
                    onView(withText("Nature Remo")).perform(click())
                    onView(withText("変更する")).perform(click())
                    runBlocking {
                        withTimeout(5_000) {
                            while (settings.load().source != InfraredTransmitSource.NATURE_REMO) delay(20)
                        }
                    }
                    assertTrue(remo.posts.isEmpty())
                    assertEquals(devices, InfraredRemoteStore(registration).load())
                }
            } finally {
                assertTrue(registration.edit().putString(InfraredRemoteStore.STORAGE_KEY, savedDevices)
                    .putString("selected_device_id", savedSelection).commit())
                assertTrue(routing.edit().putString(InfraredTransmitSettingsStore.STORAGE_KEY, savedRouting).commit())
            }
        }
    }

    @Test fun chatUsesTheSelectedRemoForOne35KhzSignalAndOneFactualReply() = runBlocking {
        Fixture().use { fixture ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val rows = CopyOnWriteArrayList<Message>()
            val ids = AtomicInteger()
            val calls = AtomicInteger()
            val replies = AtomicInteger()
            val finishes = AtomicInteger()
            val apiFactory: (() -> Boolean) -> RemoteControlApi = { active -> createAndroidRemoteControlApi(fixture.context, active) }
            val catalog = apiFactory { false }.catalog()
            assertTrue(catalog.ok)
            assertTrue("The phone has no emitter, but Remo supports this saved carrier.", catalog.devices.single().actions.single().canSend)
            val policy = RemoteControlConversationPolicy()
            val command = "ラミィ、照明を消灯にして"
            val route = policy.route(command, catalog.devices, nowMs = System.currentTimeMillis())
            assertTrue(route is RemoteControlConversationRoute.Operation)
            val plans = listOf(
                "{\"tool\":\"list_devices\",\"arguments\":{}}",
                "{\"tool\":\"list_actions\",\"arguments\":{\"device_id\":\"d1\"}}",
                "{\"tool\":\"press\",\"arguments\":{\"device_id\":\"d1\",\"operation_id\":\"a1\",\"device_revision\":\"r1\"}}",
            )
            val controller = InlineRemoteControlConversation(scope, apiFactory, newModel = {
                object : RemoteControlChatModel {
                    override suspend fun generate(prompt: String) = plans[calls.getAndIncrement()]
                    override suspend fun generateReply(prompt: String): String {
                        assertEquals(1, fixture.server.posts.size)
                        replies.incrementAndGet()
                        return "0"
                    }
                    override suspend fun finishSession() { finishes.incrementAndGet() }
                }
            }, messages = InlineRemoteControlMessagePorts(
                insertUser = { chat, text -> rows += Message(messageID = ids.incrementAndGet(), chatId = chat, message = text, isSendbyMe = true) },
                insertAssistant = { chat, text, metadata -> ids.incrementAndGet().also { id ->
                    rows += Message(messageID = id, chatId = chat, message = text, isSendbyMe = false, localSourceSummary = metadata)
                } },
                updateAssistant = { id, text, metadata ->
                    val index = rows.indexOfFirst { it.messageID == id }
                    rows[index] = rows[index].copy(message = text, localSourceSummary = metadata)
                },
            ), policy = policy)
            try {
                assertTrue(controller.submit(route, command, 1))
                withTimeout(15_000) { while (controller.state.value.busy) delay(10) }
                assertEquals(2, rows.size)
                val result = rows.single { !it.isSendbyMe }
                assertEquals(InlineRemoteControlPhase.COMPLETED, result.remoteControlCardMetadata()?.phase)
                assertEquals("Nature Remoが照明への消灯の送信要求を受け付けました。", result.message)
                assertEquals(3, calls.get()); assertEquals(1, replies.get()); assertEquals(1, finishes.get())
                assertEquals(fixture.signal, RemoSignal.parse(fixture.server.posts.single().body))
                assertEquals(0, fixture.context.irLookups.get())
                val diagnostic = JSONObject(File(fixture.context.filesDir, RemoDiagnostics.SEND_ATTEMPT_FILE).readText())
                assertEquals("http_accepted", diagnostic.getString("outcome"))
                assertEquals(200, diagnostic.getInt("http_status"))
                assertFalse(diagnostic.getBoolean("ir_output_verified"))
                assertFalse(diagnostic.getBoolean("appliance_receipt_verified"))
                val trace = diagnostic.getJSONObject("transport_trace")
                assertEquals(1, trace.getInt("connection_attempts"))
                assertTrue(trace.getBoolean("socket_write_completed"))
                assertEquals(200, trace.getInt("response_headers_http_status"))
                assertTrue(trace.isNull("failure_stage"))
                assertTrue(diagnostic.getLong("elapsed_ms") >= diagnostic.getLong("http_elapsed_ms") + 99)
                fixture.assertRegistrationUnchanged()
            } finally { controller.close(); scope.cancel() }
        }
    }

    @Test fun remoHeating27CUsesTheVerifiedSignalWithoutChangingSavedRegistration() {
        val heating = ToshibaAcState(power = true, mode = ToshibaAcMode.HEAT, temperatureC = 27.0)
        val registeredSignal = toshibaAcSignal(heating)
        val registration = IrRemoteDevice(
            UUID.randomUUID().toString(),
            "エアコン",
            "エアコン",
            listOf(IrRemoteAction(
                UUID.randomUUID().toString(), "暖房27℃", registeredSignal, IrPlaybackMode.ORIGINAL,
                signalSource = IrSignalSource.TOSHIBA_AC_COMPATIBLE,
            )),
            remoteModelId = RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id,
        )
        Fixture(registration).use { fixture ->
            val stateStore = ToshibaAcStateStore(fixture.context)
            stateStore.save(registration.id, ToshibaAcSavedState(heating.copy(power = false, mode = ToshibaAcMode.COOL)))
            val api = createAndroidRemoteControlApi(fixture.context) { true }
            val device = api.catalog().devices.single()
            assertEquals(true, device.typedAcCapabilities?.canSend)

            val request = newRemoteControlRequestId()
            val result = api.setAcMode(device.id, ToshibaAcMode.HEAT, request, device.revision)
            assertEquals(RemoteControlStatus.OK, result.status)
            assertTrue(result.emitted)
            assertEquals(InfraredTransmitSource.NATURE_REMO, result.transmitSource)
            assertEquals(heating, result.acState)
            assertEquals(heating, stateStore.get(device.id).lastSent)
            assertTrue(api.setAcMode(device.id, ToshibaAcMode.HEAT, request, device.revision).replayed)

            assertEquals(listOf("GET", "POST"), fixture.server.requests.map { it.method })
            val post = fixture.server.posts.single()
            val postedSignal = RemoSignal.parse(post.body)
            assertEquals(registeredSignal.copy(data = registeredSignal.data.dropLast(1)), postedSignal)
            assertEquals(299, postedSignal.pulseCount)
            assertEquals(280_121L, postedSignal.data.sumOf { it.toLong() })
            val verifiedDigest = "8095672b29540e943191e93062c9fbcc22668dd64eef71b2a1b17c9a1b5d4d45"
            val actualDigest = MessageDigest.getInstance("SHA-256").digest(post.body.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            assertEquals(verifiedDigest, actualDigest)
            val diagnostic = JSONObject(File(fixture.context.filesDir, RemoDiagnostics.SEND_ATTEMPT_FILE).readText())
            assertEquals("http_accepted", diagnostic.getString("outcome"))
            assertEquals(200, diagnostic.getInt("http_status"))
            assertEquals(299, diagnostic.getInt("signal_pulse_count"))
            assertEquals(280_121L, diagnostic.getLong("signal_duration_us"))
            assertEquals(verifiedDigest, diagnostic.getString("payload_sha256"))
            assertFalse(diagnostic.getBoolean("appliance_receipt_verified"))
            assertTrue(diagnostic.getLong("elapsed_ms") >= diagnostic.getLong("http_elapsed_ms") + 489)
            assertEquals(0, fixture.context.irLookups.get())
            fixture.assertRegistrationUnchanged()
        }
    }

    @Test fun firstPowerOnRecoversFromALostReadAndSendsTheCompleteHalfDegreeSignalOnce() {
        val heating = ToshibaAcState(true, ToshibaAcMode.HEAT, 27.5, ToshibaAcFan.QUIET)
        val canonical = toshibaAcSignal(heating)
        val device = IrRemoteDevice(UUID.randomUUID().toString(), "エアコン", "エアコン", emptyList(),
            RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id)
        Fixture(device).use { fixture ->
            fixture.server.dropFirstGetReply.set(true)
            fixture.server.emptyReceiveBuffer.set(true)
            val states = ToshibaAcStateStore(fixture.context)
            states.save(device.id, ToshibaAcSavedState(heating.copy(power = false)))
            val api = createAndroidRemoteControlApi(fixture.context) { true }
            val revision = api.catalog().devices.single().revision
            val request = newRemoteControlRequestId()
            val result = api.changeAcSettings(device.id, request, revision, start = true)
            assertTrue(result.ok && result.emitted)
            assertFalse(result.remoCloudAccepted)
            assertTrue(api.changeAcSettings(device.id, request, revision, start = true).replayed)
            assertEquals(listOf("GET", "GET", "POST"), fixture.server.requests.map { it.method })
            val post = fixture.server.posts.single()
            val posted = RemoSignal.parse(post.body)
            assertEquals(canonical.data, posted.data + 109455)
            assertEquals(299, posted.pulseCount)
            assertEquals(heating, states.get(device.id).lastSent)
            val diagnostic = JSONObject(File(fixture.context.filesDir, RemoDiagnostics.SEND_ATTEMPT_FILE).readText())
            assertEquals(200, diagnostic.getInt("http_status"))
            assertTrue(diagnostic.getLong("elapsed_ms") >= diagnostic.getLong("http_elapsed_ms") +
                canonical.data.sumOf { it.toLong() } / 1000 + 100)
            assertFalse(diagnostic.getBoolean("appliance_receipt_verified"))
            assertEquals(0, fixture.context.irLookups.get())
            fixture.assertRegistrationUnchanged()
        }
    }

    @Test fun diagnosticOnlyReadsAndAnIndeterminatePostIsNeverRetriedOrSentFromThePhone() {
        Fixture().use { fixture ->
            val diagnostic = RemoLocalClient(fixture.server.origin).diagnose()
            assertTrue(diagnostic.connected)
            assertEquals(1, fixture.server.requests.size)
            assertEquals("GET", fixture.server.requests.single().method)
            assertTrue(fixture.server.posts.isEmpty())

            fixture.server.rejectPosts.set(true)
            val api = createAndroidRemoteControlApi(fixture.context) { true }
            val device = api.catalog().devices.single()
            val request = newRemoteControlRequestId()
            val result = api.press(device.id, device.actions.single().id, request, device.revision)
            assertEquals(RemoteControlStatus.INDETERMINATE, result.status)
            assertTrue(result.emitted)
            val duplicate = createAndroidRemoteControlApi(fixture.context) { true }
                .press(device.id, device.actions.single().id, request, device.revision)
            assertTrue(duplicate.replayed)
            assertEquals(RemoteControlStatus.INDETERMINATE, duplicate.status)
            assertEquals(1, fixture.server.posts.size)
            val sendDiagnostic = JSONObject(File(fixture.context.filesDir, RemoDiagnostics.SEND_ATTEMPT_FILE).readText())
            assertEquals("failed_or_unconfirmed", sendDiagnostic.getString("outcome"))
            assertEquals(503, sendDiagnostic.getInt("http_status"))
            assertFalse(sendDiagnostic.getBoolean("automatic_retry"))
            assertEquals(InfraredTransmitSource.NATURE_REMO, fixture.settings.load().source)
            assertEquals(0, fixture.context.irLookups.get())
            fixture.assertRegistrationUnchanged()
        }
    }

    @Test fun changingSourceOrRemoEndpointRejectsAnOldCatalogWithoutAnyEmission() {
        Fixture().use { fixture -> LoopbackRemo(fixture.signal).use { other ->
            val api = createAndroidRemoteControlApi(fixture.context) { true }
            val original = api.catalog().devices.single()
            fixture.settings.save(InfraredTransmitSettings(InfraredTransmitSource.NATURE_REMO, other.origin))
            val changed = api.catalog().devices.single()
            assertNotEquals(original.revision, changed.revision)
            val stale = api.press(original.id, original.actions.single().id, newRemoteControlRequestId(), original.revision)
            assertEquals(RemoteControlStatus.CONFLICT, stale.status)
            assertFalse(stale.emitted)
            assertTrue(fixture.server.requests.isEmpty() && other.requests.isEmpty())

            fixture.settings.save(InfraredTransmitSettings())
            val phone = api.catalog().devices.single()
            assertNotEquals(changed.revision, phone.revision)
            assertFalse(phone.actions.single().canSend)
            val wrongSource = api.press(changed.id, changed.actions.single().id, newRemoteControlRequestId(), changed.revision)
            assertEquals(RemoteControlStatus.CONFLICT, wrongSource.status)
            assertFalse(wrongSource.emitted)
            assertTrue(fixture.server.requests.isEmpty() && other.requests.isEmpty())
            fixture.assertRegistrationUnchanged()
        } }
    }

    @Test fun aRefusedConnectionSendsNothingAndALostPostReplyIsNeverRetried() {
        Fixture().use { fixture ->
            fixture.server.close()
            val api = createAndroidRemoteControlApi(fixture.context) { true }
            val device = api.catalog().devices.single()
            val result = api.press(device.id, device.actions.single().id, newRemoteControlRequestId(), device.revision)
            assertEquals(RemoteControlStatus.TRANSMISSION_FAILED, result.status)
            assertFalse(result.emitted)
            assertTrue(result.message.contains("送信していません"))
            assertTrue(fixture.server.requests.isEmpty())
            assertFalse(File(fixture.context.filesDir, RemoDiagnostics.SEND_ATTEMPT_FILE).exists())
            fixture.assertRegistrationUnchanged()
        }
        Fixture().use { fixture ->
            fixture.server.dropPostReply.set(true)
            val api = createAndroidRemoteControlApi(fixture.context) { true }
            val device = api.catalog().devices.single()
            val request = newRemoteControlRequestId()
            val result = api.press(device.id, device.actions.single().id, request, device.revision)
            assertEquals(RemoteControlStatus.INDETERMINATE, result.status)
            assertTrue(api.press(device.id, device.actions.single().id, request, device.revision).replayed)
            assertEquals(1, fixture.server.posts.size)
            val record = JSONObject(File(fixture.context.filesDir, RemoDiagnostics.SEND_ATTEMPT_FILE).readText())
            val trace = record.getJSONObject("transport_trace")
            assertEquals("response_headers", trace.getString("failure_stage"))
            assertTrue(trace.getBoolean("socket_write_completed"))
            assertTrue(trace.isNull("response_headers_http_status"))
            assertFalse(record.getBoolean("automatic_retry"))
            assertEquals(0, fixture.context.irLookups.get())
            fixture.assertRegistrationUnchanged()
        }
    }

    @Test fun cancellationDuringTheConnectionCheckLeavesTheAcSettingsAndApplianceUntouched() {
        val initial = ToshibaAcSavedState(ToshibaAcState(false, ToshibaAcMode.HEAT, 27.5))
        val ac = IrRemoteDevice("cancel-ac", "エアコン", "エアコン", emptyList(), RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id)
        Fixture(ac).use { fixture ->
            val states = ToshibaAcStateStore(fixture.context)
            states.save(ac.id, initial)
            val active = AtomicBoolean(true)
            fixture.server.onGet = { active.set(false) }
            val api = createAndroidRemoteControlApi(fixture.context, active::get)
            val device = api.catalog().devices.single()
            val result = api.changeAcSettings(ac.id, newRemoteControlRequestId(), device.revision, start = true)
            assertEquals(RemoteControlStatus.REJECTED, result.status)
            assertFalse(result.emitted)
            assertEquals(listOf("GET"), fixture.server.requests.map { it.method })
            assertEquals(initial, states.get(ac.id))
        }
    }

    private class Fixture(registeredDevice: IrRemoteDevice? = null) : AutoCloseable {
        val context = NoIrContext(InstrumentationRegistry.getInstrumentation().targetContext)
        val signal = RemoSignal("us", 35, listOf(500, 500, 500, 500))
        val server = LoopbackRemo(signal)
        val settings = InfraredTransmitSettingsStore(context)
        private val devices = InfraredRemoteStore(context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE))
        private val registration = registeredDevice ?: IrRemoteDevice(UUID.randomUUID().toString(), "照明", "照明", listOf(
            IrRemoteAction(UUID.randomUUID().toString(), "消灯", signal, IrPlaybackMode.ORIGINAL)))
        init {
            devices.save(listOf(registration), expected = devices.load())
            settings.save(InfraredTransmitSettings(InfraredTransmitSource.NATURE_REMO, server.origin))
        }
        fun assertRegistrationUnchanged() = assertEquals(listOf(registration), devices.load())
        override fun close() { server.close(); context.deleteOwnedPreferences() }
    }

    /** A faulty fallback is physically incapable of reaching the handset's IR service. */
    private class NoIrContext(base: Context) : ContextWrapper(base) {
        private val namespace = "remo_output_fixture_${UUID.randomUUID().toString().replace('-', '_')}_"
        private val names = HashSet<String>()
        private val ownedFiles = File(base.filesDir, namespace)
        override fun getFilesDir(): File = ownedFiles.apply { mkdirs() }
        val irLookups = AtomicInteger()
        override fun getApplicationContext(): Context = this
        override fun getSystemServiceName(serviceClass: Class<*>): String? {
            if (serviceClass == ConsumerIrManager::class.java) { irLookups.incrementAndGet(); return null }
            return super.getSystemServiceName(serviceClass)
        }
        override fun getSystemService(name: String): Any? {
            if (name == Context.CONSUMER_IR_SERVICE) { irLookups.incrementAndGet(); return null }
            return super.getSystemService(name)
        }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val owned = namespace + name
            synchronized(names) { names += owned }
            return baseContext.getSharedPreferences(owned, mode)
        }
        fun deleteOwnedPreferences() = synchronized(names) {
            names.forEach { check(it.startsWith(namespace)); baseContext.deleteSharedPreferences(it) }
            ownedFiles.deleteRecursively()
        }
    }

    internal data class HttpRequest(val method: String, val path: String, val body: String)

    internal class LoopbackRemo(private val signal: RemoSignal) : AutoCloseable {
        private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        private val executor = Executors.newSingleThreadExecutor()
        val origin = "http://127.0.0.1:${socket.localPort}"
        val requests = CopyOnWriteArrayList<HttpRequest>()
        val posts get() = requests.filter { it.method == "POST" }
        val rejectPosts = AtomicBoolean()
        val dropPostReply = AtomicBoolean()
        val dropFirstGetReply = AtomicBoolean()
        val emptyReceiveBuffer = AtomicBoolean()
        @Volatile var onGet: () -> Unit = {}
        init { executor.submit {
            while (!socket.isClosed) try {
                socket.accept().use { client ->
                    client.soTimeout = 5_000
                    val input = DataInputStream(client.getInputStream())
                    val first = readLine(input).split(' ')
                    require(first.size == 3 && first[1] == "/messages")
                    var length = 0
                    while (true) {
                        val header = readLine(input)
                        if (header.isEmpty()) break
                        if (header.startsWith("content-length:", ignoreCase = true)) length = header.substringAfter(':').trim().toInt()
                    }
                    require(length in 0..524_288)
                    val body = ByteArray(length).also(input::readFully).toString(Charsets.UTF_8)
                    val request = HttpRequest(first[0], first[1], body)
                    requests += request
                    if (request.method == "POST" && dropPostReply.get()) return@use
                    val isGet = request.method == "GET"
                    if (isGet) {
                        onGet()
                        if (dropFirstGetReply.compareAndSet(true, false)) {
                            input.read() // Wait for the timed-out client to close this connection.
                            return@use
                        }
                    }
                    val status = when {
                        isGet && emptyReceiveBuffer.get() -> "404 Not Found"
                        !isGet && rejectPosts.get() -> "503 Service Unavailable"
                        else -> "200 OK"
                    }
                    val response = if (isGet && !emptyReceiveBuffer.get()) signal.toJson() else ""
                    val bytes = response.toByteArray(Charsets.UTF_8)
                    val headers = "HTTP/1.1 $status\r\n" +
                        "Server: Remo/test\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                    client.getOutputStream().apply { write(headers.toByteArray(Charsets.US_ASCII)); write(bytes); flush() }
                }
            } catch (_: IOException) { if (socket.isClosed) break }
        } }
        private fun readLine(input: DataInputStream): String {
            val text = StringBuilder()
            while (true) {
                val next = input.readUnsignedByte()
                if (next == 10) return text.toString().removeSuffix("\r")
                require(text.length < 4_096)
                text.append(next.toChar())
            }
        }
        override fun close() { socket.close(); executor.shutdownNow(); executor.awaitTermination(5, TimeUnit.SECONDS) }
    }
}
