package io.github.ninbyo02.lami.assistant

import android.app.KeyguardManager
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyCharacterMap
import android.view.KeyEvent
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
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
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.ShadowAudioTrack
import org.robolectric.shadows.ShadowMediaSession
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [BluetoothConversationRouteTest.CallTrackShadow::class,
    BluetoothAssistStandbyServiceTest.StandbySessionShadow::class, BlockingButtonDiagnosticWriteShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class BluetoothAssistStandbyServiceTest {
    // The framework session is a binder-backed object; capture the callback the service installs.
    @Implements(MediaSession::class)
    class StandbySessionShadow : ShadowMediaSession() {
        lateinit var installedCallback: MediaSession.Callback
            private set

        @Implementation
        protected fun setCallback(callback: MediaSession.Callback, handler: Handler?) {
            installedCallback = callback
        }

        @Implementation
        protected fun setPlaybackState(state: PlaybackState?) = Unit

        @Implementation
        protected fun setActive(active: Boolean) = Unit

        @Implementation
        protected fun release() = Unit
    }

    private lateinit var controller: ServiceController<BluetoothAssistStandbyService>
    private lateinit var service: BluetoothAssistStandbyService
    private lateinit var callback: MediaSession.Callback

    @Before
    fun armStandby() {
        controller = Robolectric.buildService(BluetoothAssistStandbyService::class.java).create()
        service = controller.get()
        Settings.Secure.putString(service.contentResolver, "assistant", "${service.packageName}/.Assistant")
        val audio = service.getSystemService(AudioManager::class.java)
        val pioneer = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP).build()
        val port = ReflectionHelpers.getField<Any>(pioneer, "mPort")
        ReflectionHelpers.setField(port, "mName", "SE-MS7BT")
        ReflectionHelpers.setField(port, "mRole", 2)
        shadowOf(audio).setOutputDevices(listOf(pioneer))
        ShadowAudioTrack.setRoutedDevice(pioneer)

        service.onStartCommand(Intent(BluetoothAssistStandbyService.ACTION_START), 0, 1)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals("待機中", BluetoothAssistStandbyService.statusText)
        assertTrue(BluetoothAssistStandbyService.standbyRunningFlow.value)
        val session = ReflectionHelpers.getField<MediaSession>(service, "session")
        callback = Shadow.extract<StandbySessionShadow>(session).installedCallback
    }

    @After
    fun stopStandby() {
        controller.destroy()
        assertEquals(false, BluetoothAssistStandbyService.standbyRunningFlow.value)
    }

    @Test
    fun transportPlayCannotLaunchVoiceInputWhilePioneerIsConnected() {
        callback.onPlay()
        callback.onPause()

        assertNull(shadowOf(service).nextStartedActivity)
    }

    @Test
    fun virtualKeyShortPressOnlyOpensConfirmation() {
        assertConfirmationOnly(KeyCharacterMap.VIRTUAL_KEYBOARD)
    }

    @Test
    fun mediaKeyOpensConfirmationWhileDiagnosticWriteIsBlocked() {
        BlockingButtonDiagnosticWriteShadow.block("bluetooth-assist-buttons.txt").use { write ->
            callback.onPlay()
            write.awaitStart()

            assertConfirmationOnly(KeyCharacterMap.VIRTUAL_KEYBOARD)
            write.assertBlocked()
        }
    }

    @Test
    fun anotherInputDeviceShortPressCannotAuthorizeVoiceInput() {
        assertConfirmationOnly(72)
    }

    @Test
    fun lamiReplyPlaybackRetainsStandbyForAnotherShortPress() {
        val audio = shadowOf(service.getSystemService(AudioManager::class.java))
        val looper = shadowOf(Looper.getMainLooper())
        WakeWordStandby.pauseForPlayback().use {
            audio.setIsMusicActive(true)
            looper.idleFor(Duration.ofSeconds(1))
            assertTrue(BluetoothAssistStandbyService.standbyRunning)
        }
        looper.idleFor(Duration.ofSeconds(1))
        assertTrue(BluetoothAssistStandbyService.standbyRunning)
        audio.setIsMusicActive(false)
        looper.idleFor(Duration.ofSeconds(3))
        assertConfirmationOnly(KeyCharacterMap.VIRTUAL_KEYBOARD)
    }

    @Test
    fun temporaryAudioPortLossPausesButtonsAndRecoversWithoutRestartingStandby() {
        val audio = shadowOf(service.getSystemService(AudioManager::class.java))
        val looper = shadowOf(Looper.getMainLooper())
        audio.setOutputDevices(emptyList())
        looper.idleFor(Duration.ofSeconds(20))
        assertTrue(BluetoothAssistStandbyService.standbyRunning)
        assertEquals("Pioneerの再接続を待っています", BluetoothAssistStandbyService.statusText)
        sendKey(KeyEvent.ACTION_DOWN, KeyCharacterMap.VIRTUAL_KEYBOARD)
        sendKey(KeyEvent.ACTION_UP, KeyCharacterMap.VIRTUAL_KEYBOARD)
        assertNull(shadowOf(service).nextStartedActivity)

        val reconnected = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP).build()
        val port = ReflectionHelpers.getField<Any>(reconnected, "mPort")
        ReflectionHelpers.setField(port, "mName", "SE-MS7BT")
        ReflectionHelpers.setField(port, "mRole", 2)
        audio.setOutputDevices(listOf(reconnected))
        looper.idleFor(Duration.ofSeconds(1))
        assertEquals("待機中", BluetoothAssistStandbyService.statusText)
        assertConfirmationOnly(KeyCharacterMap.VIRTUAL_KEYBOARD)
    }

    @Test
    fun extendedDisconnectionEndsStandbyAfterReconnectWindow() {
        val audio = shadowOf(service.getSystemService(AudioManager::class.java))
        val looper = shadowOf(Looper.getMainLooper())
        audio.setOutputDevices(emptyList())
        looper.idleFor(Duration.ofSeconds(30))
        assertTrue(BluetoothAssistStandbyService.standbyRunning)
        looper.idleFor(Duration.ofSeconds(32))
        assertEquals(false, BluetoothAssistStandbyService.standbyRunning)
        assertEquals("Pioneerの接続が切れました", BluetoothAssistStandbyService.statusText)
    }

    @Test
    fun lockedDeviceDoesNotOpenConfirmation() {
        shadowOf(service.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        sendKey(KeyEvent.ACTION_DOWN, KeyCharacterMap.VIRTUAL_KEYBOARD)
        sendKey(KeyEvent.ACTION_UP, KeyCharacterMap.VIRTUAL_KEYBOARD)

        assertNull(shadowOf(service).nextStartedActivity)
    }

    private fun assertConfirmationOnly(deviceId: Int) {
        assertTrue(sendKey(KeyEvent.ACTION_DOWN, deviceId))
        assertNull(shadowOf(service).nextStartedActivity)
        assertTrue(sendKey(KeyEvent.ACTION_UP, deviceId))
        val intent = checkNotNull(shadowOf(service).nextStartedActivity)
        assertEquals(BluetoothAssistSetupActivity::class.java.name, intent.component?.className)
        assertTrue(intent.getBooleanExtra(BluetoothAssistSetupActivity.EXTRA_CONFIRM_VOICE_INPUT, false))
        assertNull(AssistantLauncher.consumeLaunch(service, intent))
        assertNull(shadowOf(service).nextStartedActivity)
    }

    private fun sendKey(action: Int, deviceId: Int): Boolean {
        val event = KeyEvent(100, if (action == KeyEvent.ACTION_DOWN) 100 else 200,
            action, KeyEvent.KEYCODE_MEDIA_PLAY, 0, 0, deviceId, 0)
        return callback.onMediaButtonEvent(Intent(Intent.ACTION_MEDIA_BUTTON)
            .putExtra(Intent.EXTRA_KEY_EVENT, event))
    }
}
