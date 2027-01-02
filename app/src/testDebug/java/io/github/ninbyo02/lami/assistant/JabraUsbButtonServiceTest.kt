package io.github.ninbyo02.lami.assistant

import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import android.media.AudioManager
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowUsbManager
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [34], shadows = [
    BlockingButtonDiagnosticWriteShadow::class,
    JabraUsbButtonServiceTest.UsbManagerShadow::class,
    JabraUsbButtonServiceTest.ConnectionShadow::class,
    JabraUsbButtonServiceTest.RequestShadow::class,
])
class JabraUsbButtonServiceTest {
    @Implements(UsbManager::class)
    class UsbManagerShadow : ShadowUsbManager() {
        val connections = LinkedBlockingQueue<TestConnection>()

        @Implementation
        override fun openDevice(device: UsbDevice): UsbDeviceConnection {
            val next = checkNotNull(connections.poll()) { "Unexpected USB open" }
            next.record("open")
            return Shadow.newInstanceOf(UsbDeviceConnection::class.java).also {
                Shadow.extract<ConnectionShadow>(it).connection = next
            }
        }
    }

    @Implements(UsbDeviceConnection::class)
    class ConnectionShadow {
        lateinit var connection: TestConnection

        @Implementation
        protected fun claimInterface(usbInterface: UsbInterface, force: Boolean): Boolean {
            connection.record("claim")
            return true
        }

        @Implementation
        protected fun controlTransfer(
            requestType: Int, request: Int, value: Int, index: Int, buffer: ByteArray, length: Int, timeout: Int,
        ): Int {
            if (connection.failDescriptor) return -1
            descriptor.copyInto(buffer)
            return descriptor.size
        }

        @Implementation
        protected fun requestWait(timeout: Long): UsbRequest? {
            connection.reading.countDown()
            check(connection.returnFromRead.await(10, TimeUnit.SECONDS)) { "Read did not resume" }
            throw TimeoutException()
        }

        @Implementation
        protected fun releaseInterface(usbInterface: UsbInterface): Boolean {
            connection.releasing.countDown()
            check(connection.finishRelease.await(10, TimeUnit.SECONDS)) { "Release did not resume" }
            connection.record("release")
            return connection.releaseSucceeds
        }

        @Implementation
        protected fun close() {
            connection.record("close")
            connection.closed.countDown()
        }
    }

    @Implements(UsbRequest::class)
    class RequestShadow {
        private var connection: TestConnection? = null
        private var number = 0

        @Implementation
        protected fun initialize(device: UsbDeviceConnection, endpoint: UsbEndpoint): Boolean {
            val current = Shadow.extract<ConnectionShadow>(device).connection
            connection = current
            number = ++current.requests
            current.record("initialize $number")
            return current.failRequest != number
        }

        @Implementation
        protected fun queue(buffer: ByteBuffer): Boolean = true

        @Implementation
        protected fun cancel(): Boolean {
            connection?.record("cancel $number")
            return true
        }

        @Implementation
        protected fun close() {
            connection?.record("close $number")
        }
    }

    class TestConnection(
        val name: String,
        private val events: MutableList<String>,
        val failDescriptor: Boolean,
        val failRequest: Int?,
        val releaseSucceeds: Boolean,
    ) {
        val reading = CountDownLatch(1)
        val returnFromRead = CountDownLatch(1)
        val releasing = CountDownLatch(1)
        val finishRelease = CountDownLatch(1)
        val closed = CountDownLatch(1)
        var requests = 0
        private var owner: Thread? = null

        fun record(event: String) {
            val thread = Thread.currentThread()
            if (event == "open") owner = thread
            assertTrue("$event must stay on the USB owner thread", owner === thread)
            events.add("$name: $event")
        }
    }

    private val events = CopyOnWriteArrayList<String>()
    private val connections = mutableListOf<TestConnection>()
    private val services = mutableListOf<ServiceController<JabraUsbButtonService>>()

    @After
    fun stopReaders() {
        services.forEach { it.destroy() }
        connections.forEach {
            it.returnFromRead.countDown()
            it.finishRelease.countDown()
        }
        finishReaderTasks()
    }

    @Test
    fun restartsAfterStopWhileReadIsStillPending() {
        val first = connection("first")
        val replacement = connection("replacement")
        val service = createService(first, replacement).get()
        start(service, 1)
        await(first.reading, "The first reader did not start")

        stop(service, 2)
        start(service, 3)
        first.returnFromRead.countDown()

        assertRestartAfterRelease(first, replacement)
        assertFalse(shadowOf(service).isStoppedBySelf)

        stop(service, 4)
        replacement.finishRelease.countDown()
        replacement.returnFromRead.countDown()
        finishReaderTasks()
        assertEquals(4, shadowOf(service).stopSelfResultId)
    }

    @Test
    fun stopCancelsAStartQueuedBehindThePreviousReader() {
        val first = connection("first")
        val replacement = connection("replacement")
        val service = createService(first, replacement).get()
        start(service, 1)
        await(first.reading, "The first reader did not start")

        stop(service, 2)
        start(service, 3)
        stop(service, 4)
        first.finishRelease.countDown()
        first.returnFromRead.countDown()

        finishReaderTasks()
        assertEquals(0L, first.closed.count)
        assertFalse(events.contains("replacement: open"))
        assertEquals(4, shadowOf(service).stopSelfResultId)
    }

    @Test
    fun resumesAfterAudioModeReturnsToNormal() {
        val first = connection("first")
        val replacement = connection("replacement")
        val service = createService(first, replacement).get()
        val audio = service.getSystemService(AudioManager::class.java)
        start(service, 1)
        pauseForAudioMode(first, audio)

        assertFalse(events.contains("replacement: open"))
        assertFalse(shadowOf(service).isStoppedBySelf)
        audio.mode = AudioManager.MODE_NORMAL
        shadowOf(Looper.getMainLooper()).idle()

        await(replacement.reading, "The reader did not resume when audio returned to normal")
        assertTrue(events.indexOf("first: close") < events.indexOf("replacement: open"))
        assertDiagnostic(service, "Paused for audio mode; system HID restored")
        assertDiagnostic(service, "Resuming after audio mode returned to normal")
    }

    @Test
    fun normalAudioModeDuringReleaseDoesNotOpenUsbUntilCleanupCompletes() {
        val first = connection("first")
        val replacement = connection("replacement")
        val service = createService(first, replacement).get()
        val audio = service.getSystemService(AudioManager::class.java)
        start(service, 1)
        await(first.reading, "The first reader did not start")
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        first.returnFromRead.countDown()
        await(first.releasing, "The first reader did not relinquish HID")

        audio.mode = AudioManager.MODE_NORMAL
        shadowOf(Looper.getMainLooper()).idle()

        assertRestartAfterRelease(first, replacement)
    }

    @Test
    fun manualStopWhilePausedPreventsAutomaticResume() {
        val first = connection("first")
        val replacement = connection("replacement")
        val service = createService(first, replacement).get()
        val audio = service.getSystemService(AudioManager::class.java)
        start(service, 1)
        pauseForAudioMode(first, audio)

        stop(service, 2)
        audio.mode = AudioManager.MODE_NORMAL
        finishReaderTasks()

        assertFalse(events.contains("replacement: open"))
        assertEquals(2, shadowOf(service).stopSelfResultId)
    }

    @Test
    fun detachingWhilePausedRequiresANewStartEvenIfUsbAddressIsReused() {
        val first = connection("first")
        val replacement = connection("replacement")
        val service = createService(first, replacement).get()
        val audio = service.getSystemService(AudioManager::class.java)
        val manager = service.getSystemService(UsbManager::class.java)
        val device = manager.deviceList.values.single()
        start(service, 1)
        pauseForAudioMode(first, audio)

        val usb = shadowOf(manager)
        usb.removeUsbDevice(device)
        service.sendBroadcast(Intent(UsbManager.ACTION_USB_DEVICE_DETACHED).putExtra(UsbManager.EXTRA_DEVICE, device))
        shadowOf(Looper.getMainLooper()).idle()
        usb.addOrUpdateUsbDevice(jabraDevice(), true)
        audio.mode = AudioManager.MODE_NORMAL
        finishReaderTasks()

        assertFalse(events.contains("replacement: open"))
        assertEquals(1, shadowOf(service).stopSelfResultId)
        assertDiagnostic(service, "Stopped: USB disconnected")
    }

    @Test
    fun restartsAfterDetachEvenWhenReleaseFailsAndUsbAddressIsReused() {
        val first = connection("first", releaseSucceeds = false)
        val replacement = connection("replacement")
        val service = createService(first, replacement).get()
        val manager = service.getSystemService(UsbManager::class.java)
        val usb = shadowOf(manager)
        start(service, 1)
        await(first.reading, "The first reader did not start")

        usb.removeUsbDevice(manager.deviceList.values.single())
        first.returnFromRead.countDown()
        await(first.releasing, "The detached interface was not released")
        usb.addOrUpdateUsbDevice(jabraDevice(), true)
        start(service, 2)

        assertRestartAfterRelease(first, replacement)
        assertFalse(shadowOf(service).isStoppedBySelf)
        assertDiagnostic(service, "Stopped: USB disconnected")
    }

    @Test
    fun reportsReleaseFailureWhileDeviceRemainsAttached() {
        val first = connection("first", releaseSucceeds = false)
        val service = createService(first).get()
        start(service, 1)
        await(first.reading, "The reader did not start")

        stop(service, 2)
        first.finishRelease.countDown()
        first.returnFromRead.countDown()

        finishReaderTasks()
        assertEquals(0L, first.closed.count)
        assertEquals(2, shadowOf(service).stopSelfResultId)
        assertDiagnostic(service, "Stopped: HID release failed")
    }

    @Test
    fun closesBothRequestsAfterPartialInitializationAndRestarts() {
        val first = connection("first", failRequest = 2)
        val replacement = connection("replacement")
        val service = createService(first, replacement).get()
        start(service, 1)
        await(first.releasing, "The partially initialized interface was not released")
        assertEquals(1L, first.reading.count)

        start(service, 2)

        assertRestartAfterRelease(first, replacement)
        assertFalse(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun recreatedServiceWaitsForDestroyedServiceToReleaseUsb() {
        val first = connection("first")
        val replacement = connection("replacement")
        val controller = createService(first)
        start(controller.get(), 1)
        await(first.reading, "The first reader did not start")

        controller.destroy()
        services.remove(controller)
        val newService = createService(replacement).get()
        start(newService, 1)
        first.returnFromRead.countDown()

        assertRestartAfterRelease(first, replacement)
        assertFalse(shadowOf(newService).isStoppedBySelf)
    }

    @Test
    fun forwardsKeysAndReleasesTheClaimedInterfaceWhileDiagnosticWriteIsBlocked() {
        val first = connection("first", failDescriptor = true)
        first.finishRelease.countDown()
        val service = createService(first).get()
        val audio = shadowOf(service.getSystemService(AudioManager::class.java))
        audio.setIsMusicActive(true)

        BlockingButtonDiagnosticWriteShadow.block("jabra-usb-buttons.txt").use { write ->
            dispatchPrevious(service, down = true)
            write.awaitStart()
            dispatchPrevious(service, down = false)
            assertEquals(
                listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP),
                audio.dispatchedMediaKeyEvents.map { it.action },
            )

            start(service, 1)
            await(first.closed, "The failed descriptor read did not close USB")
            finishReaderTasks()
            assertEquals(1, shadowOf(service).stopSelfResultId)
            write.assertBlocked()
        }
    }

    private fun connection(
        name: String,
        failDescriptor: Boolean = false,
        failRequest: Int? = null,
        releaseSucceeds: Boolean = true,
    ) = TestConnection(name, events, failDescriptor, failRequest, releaseSucceeds).also { connections.add(it) }

    private fun createService(vararg usbConnections: TestConnection): ServiceController<JabraUsbButtonService> {
        val controller = Robolectric.buildService(JabraUsbButtonService::class.java).create()
        services.add(controller)
        val service = controller.get()
        Settings.Secure.putString(service.contentResolver, "assistant", "${service.packageName}/.Assistant")
        val manager = service.getSystemService(UsbManager::class.java)
        shadowOf(manager).addOrUpdateUsbDevice(jabraDevice(), true)
        Shadow.extract<UsbManagerShadow>(manager).connections.addAll(usbConnections.toList())
        return controller
    }

    private fun start(service: JabraUsbButtonService, id: Int) {
        service.onStartCommand(Intent(JabraUsbButtonService.ACTION_START), 0, id)
    }

    private fun stop(service: JabraUsbButtonService, id: Int) {
        service.onStartCommand(Intent(JabraUsbButtonService.ACTION_STOP), 0, id)
    }

    private fun assertRestartAfterRelease(first: TestConnection, replacement: TestConnection) {
        await(first.releasing, "The old reader did not reach release")
        assertFalse(events.contains("${replacement.name}: open"))
        first.finishRelease.countDown()
        await(replacement.reading, "The replacement reader did not start")
        assertEquals(
            listOf("cancel 1", "close 1", "cancel 2", "close 2", "release", "close"),
            events.filter { it.startsWith("${first.name}: ") }.takeLast(6).map { it.substringAfter(": ") },
        )
        assertTrue(events.indexOf("${first.name}: close") < events.indexOf("${replacement.name}: open"))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun pauseForAudioMode(connection: TestConnection, audio: AudioManager) {
        await(connection.reading, "The reader did not start")
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        shadowOf(Looper.getMainLooper()).idle()
        connection.finishRelease.countDown()
        connection.returnFromRead.countDown()
        await(connection.closed, "The reader kept the interface during communication")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (JabraUsbButtonService.statusText != JabraUsbButtonService.STATUS_PAUSED_FOR_AUDIO &&
            System.nanoTime() < deadline) {
            Thread.sleep(5)
        }
        assertEquals(JabraUsbButtonService.STATUS_PAUSED_FOR_AUDIO, JabraUsbButtonService.statusText)
    }

    private fun await(latch: CountDownLatch, message: String) {
        assertTrue(message, latch.await(5, TimeUnit.SECONDS))
    }

    private fun assertDiagnostic(service: JabraUsbButtonService, message: String) {
        val diagnostics = ButtonDiagnosticLog.forFile(service, "jabra-usb-buttons.txt").snapshot()
        assertTrue("Missing diagnostic: $message", diagnostics.any { it.endsWith(" $message") })
    }

    private fun finishReaderTasks() {
        val executor = ReflectionHelpers.getStaticField<ExecutorService>(JabraUsbButtonService::class.java, "usbExecutor")
        executor.submit {}.get(5, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun dispatchPrevious(service: JabraUsbButtonService, down: Boolean) {
        ReflectionHelpers.callInstanceMethod<Unit>(
            service, "dispatch", from(JabraUsbKey::class.java, JabraUsbKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS, down)),
        )
    }

    private fun jabraDevice(): UsbDevice {
        val endpoint = ReflectionHelpers.callConstructor(
            UsbEndpoint::class.java, from(Int::class.java, 0x81),
            from(Int::class.java, UsbConstants.USB_ENDPOINT_XFER_INT),
            from(Int::class.java, 8), from(Int::class.java, 1),
        )
        val intf = ReflectionHelpers.callConstructor(
            UsbInterface::class.java, from(Int::class.java, 3), from(Int::class.java, 0),
            from(String::class.java, "Jabra HID"), from(Int::class.java, UsbConstants.USB_CLASS_HID),
            from(Int::class.java, 0), from(Int::class.java, 0),
        )
        ReflectionHelpers.setField(intf, "mEndpoints", arrayOf(endpoint))
        return Shadow.newInstanceOf(UsbDevice::class.java).apply {
            ReflectionHelpers.setField(this, "mName", "/dev/bus/usb/001/002")
            ReflectionHelpers.setField(this, "mVendorId", 0x0b0e)
            ReflectionHelpers.setField(this, "mProductId", 0x2e41)
            ReflectionHelpers.setField(this, "mInterfaces", arrayOf(intf))
        }
    }

    private companion object {
        // Captured from HID interface 3 of the verified Jabra Evolve2 40 SE.
        val descriptor: ByteArray by lazy {
            checkNotNull(JabraUsbButtonServiceTest::class.java.getResourceAsStream(
                "/jabra-evolve2-40-se-hid-report-descriptor.hex",
            )).bufferedReader().use { it.readLines().joinToString("").hexToByteArray() }
        }
    }
}
