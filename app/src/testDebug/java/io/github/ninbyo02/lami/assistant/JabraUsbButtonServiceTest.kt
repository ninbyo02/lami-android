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
import android.provider.Settings
import android.view.KeyEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [
    BlockingButtonDiagnosticWriteShadow::class,
    JabraUsbButtonServiceTest.ConnectionShadow::class,
    JabraUsbButtonServiceTest.RequestShadow::class,
])
class JabraUsbButtonServiceTest {
    @Implements(UsbDeviceConnection::class)
    class ConnectionShadow {
        @Implementation
        protected fun claimInterface(usbInterface: UsbInterface, force: Boolean): Boolean = true

        @Implementation
        protected fun controlTransfer(
            requestType: Int, request: Int, value: Int, index: Int, buffer: ByteArray, length: Int, timeout: Int,
        ): Int = -1

        @Implementation
        protected fun releaseInterface(usbInterface: UsbInterface): Boolean {
            released.countDown()
            return true
        }

        @Implementation
        protected fun close() = closed.countDown()

        companion object {
            val released = CountDownLatch(1)
            val closed = CountDownLatch(1)
        }
    }

    @Implements(UsbRequest::class)
    class RequestShadow {
        @Implementation
        protected fun cancel(): Boolean = false

        @Implementation
        protected fun close() = Unit
    }

    @Test
    fun forwardsKeysAndReleasesTheClaimedInterfaceWhileDiagnosticWriteIsBlocked() {
        val controller = Robolectric.buildService(JabraUsbButtonService::class.java).create()
        val service = controller.get()
        val audio = shadowOf(service.getSystemService(AudioManager::class.java))
        audio.setIsMusicActive(true)
        Settings.Secure.putString(service.contentResolver, "assistant", "${service.packageName}/.Assistant")
        shadowOf(service.getSystemService(UsbManager::class.java)).addOrUpdateUsbDevice(jabraDevice(), true)

        try {
            BlockingButtonDiagnosticWriteShadow.block("jabra-usb-buttons.txt").use { write ->
                dispatchPrevious(service, down = true)
                write.awaitStart()
                dispatchPrevious(service, down = false)
                assertEquals(
                    listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP),
                    audio.dispatchedMediaKeyEvents.map { it.action },
                )

                // A failed descriptor read after the interface is claimed must still release the USB resources.
                service.onStartCommand(Intent(JabraUsbButtonService.ACTION_START), 0, 1)
                assertTrue("USB interface was not released", ConnectionShadow.released.await(5, TimeUnit.SECONDS))
                assertTrue("USB connection was not closed", ConnectionShadow.closed.await(5, TimeUnit.SECONDS))
                val worker = checkNotNull(ReflectionHelpers.getField<Thread?>(service, "worker"))
                worker.join(5_000)
                assertFalse("The USB reader did not exit", worker.isAlive)
                write.assertBlocked()
            }
        } finally {
            controller.destroy()
        }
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
}
