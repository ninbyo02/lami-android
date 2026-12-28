package io.github.ninbyo02.lami.assistant

import android.Manifest
import android.content.Intent
import android.content.ComponentName
import android.provider.Settings
import android.content.pm.PackageManager
import android.content.DialogInterface
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Looper
import android.widget.TextView
import android.widget.EditText
import android.widget.Button
import android.widget.Switch
import android.widget.Spinner
import android.media.MediaRecorder
import android.view.View
import android.view.ViewGroup
import io.github.ninbyo02.lami.MainActivity
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BluetoothSetupActivityTest {
    @Test
    fun standbyScreen_createsWindowAndShowsControlsWithoutStartingService() {
        val controller = Robolectric.buildActivity(BluetoothAssistSetupActivity::class.java).setup()
        val activity = controller.get()
        assertFalse(activity.isFinishing)
        val labels = labels(activity.window.decorView)
        assertTrue(labels.contains("Bluetooth待機"))
        assertTrue(labels.contains("音声入力を開始"))
        assertTrue(labels.contains("マイク確認"))
        assertFalse(BluetoothAssistStandbyService.standbyRunning)
        controller.pause().stop().destroy()
    }

    @Test
    fun microphoneCheckOpensADeclaredActivityAndPairingOpensAndroidBluetoothSettings() {
        val controller = Robolectric.buildActivity(BluetoothAssistSetupActivity::class.java).setup()
        val activity = controller.get()
        val component = ComponentName(activity, BluetoothMicSetupActivity::class.java)
        assertEquals(component.className, activity.packageManager.getActivityInfo(component, 0).name)
        assertFalse(activity.packageManager.getActivityInfo(component, 0).exported)
        button(activity.window.decorView, "マイク確認")!!.performClick()
        assertEquals(component, shadowOf(activity).nextStartedActivity.component)
        button(activity.window.decorView, "ペアリング・接続")!!.performClick()
        assertEquals(Settings.ACTION_BLUETOOTH_SETTINGS, shadowOf(activity).nextStartedActivity.action)
        controller.pause().stop().destroy()
    }

    @Test
    fun confirmationRequiresExplicitStartBeforeAuthorizingVoiceInput() {
        val controller = Robolectric.buildActivity(BluetoothAssistSetupActivity::class.java,
            Intent().putExtra(BluetoothAssistSetupActivity.EXTRA_CONFIRM_VOICE_INPUT, true)).setup()
        val activity = controller.get()
        val dialog = checkNotNull(ShadowAlertDialog.getLatestAlertDialog())
        assertTrue(dialog.isShowing)
        assertNull(shadowOf(activity).nextStartedActivity)
        assertNull(shadowOf(activity).lastRequestedPermission)

        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()

        val launch = checkNotNull(shadowOf(activity).nextStartedActivity)
        assertEquals(MainActivity::class.java.name, launch.component?.className)
        assertEquals(true, AssistantLauncher.consumeLaunch(activity, launch)?.autoSubmit)
        assertNull(AssistantLauncher.consumeLaunch(activity, launch))
        controller.pause().stop().destroy()
    }

    @Test
    fun confirmationOnExistingScreenCanBeCancelledWithoutStartingVoiceInput() {
        val controller = Robolectric.buildActivity(BluetoothAssistSetupActivity::class.java).setup()
        val activity = controller.get()
        controller.newIntent(Intent().putExtra(BluetoothAssistSetupActivity.EXTRA_CONFIRM_VOICE_INPUT, true))
        val dialog = checkNotNull(ShadowAlertDialog.getLatestAlertDialog())
        assertTrue(dialog.isShowing)
        assertNull(shadowOf(activity).nextStartedActivity)

        dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()

        assertNull(shadowOf(activity).nextStartedActivity)
        assertNull(shadowOf(activity).lastRequestedPermission)
        controller.pause().stop().destroy()
    }

    @Test
    fun microphoneScreen_createsWindowWithoutRecordingOrRequestingPermission() {
        withMicrophoneScreen { activity ->
            assertFalse(activity.isFinishing)
            val labels = labels(activity.window.decorView)
            assertTrue(labels.contains("停止中"))
            assertTrue(labels.contains("録音 (5秒)"))
            assertTrue(labels.contains("接続切り替えを減らす (試験)"))
            assertTrue(labels.contains("通話接続を先に作る (10秒・試験)"))
            assertTrue(labels.contains("同じ接続で3回録音 (試験)"))
            assertTrue(labels.contains("会話接続を開始 (60秒・試験)"))
            assertTrue(switches(activity.window.decorView).none { it.isChecked })
            assertEquals("通話用", spinner(activity.window.decorView)?.selectedItem)
            assertEquals("0", editText(activity.window.decorView)?.text.toString())
            assertEquals(PackageManager.PERMISSION_DENIED, activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO))
            assertTrue(WakeWordStandby.interactiveMicrophoneUsers.value > 0)
        }
        assertEquals(0, WakeWordStandby.interactiveMicrophoneUsers.value)
    }

    @Test
    fun microphoneInputChoices_areMicrophoneSourcesNotCallCapture() {
        assertEquals(listOf(MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.VOICE_RECOGNITION),
            BluetoothMicInput.entries.map { it.source })
    }

    @Test
    fun invalidCut_doesNotRecordOrRequestPermission() {
        withMicrophoneScreen(headsetConnected = true) { activity ->
            val view = activity.window.decorView
            val cut = editText(view)!!
            val record = button(view, "録音 (5秒)")!!
            assertTrue(record.isEnabled)
            listOf("", "3001").forEach {
                cut.setText(it)
                record.performClick()
                assertTrue(cut.error != null)
                assertTrue(labels(view).contains("停止中"))
                assertNull(shadowOf(activity).lastRequestedPermission)
            }
        }
    }

    @Test
    fun validCut_isRememberedWithoutAutoRecordingOnNextVisit() {
        withMicrophoneScreen(headsetConnected = true) { activity ->
            val view = activity.window.decorView
            val record = button(view, "録音 (5秒)")!!
            assertTrue(record.isEnabled)
            editText(view)!!.setText("275")
            record.performClick()
        }
        withMicrophoneScreen { activity ->
            val view = activity.window.decorView
            assertEquals("275", editText(view)?.text.toString())
            assertTrue(labels(view).contains("停止中"))
            assertNull(shadowOf(activity).lastRequestedPermission)
        }
    }

    @Test
    fun repeatedTrial_usesUncutCommunicationInputAndRequiresPermission() {
        withMicrophoneScreen(headsetConnected = true) { activity ->
            val view = activity.window.decorView
            val cut = editText(view)!!
            val input = spinner(view)!!
            val reduceSwitching = switches(view).first { it.text.toString().startsWith("接続切り替え") }
            val repeat = button(view, "同じ接続で3回録音 (試験)")!!
            assertTrue(repeat.isEnabled)
            cut.setText("3000")
            input.setSelection(1)
            reduceSwitching.isChecked = true
            repeat.performClick()
            assertEquals("0", cut.text.toString())
            assertEquals("通話用", input.selectedItem)
            assertFalse(reduceSwitching.isChecked)
            assertTrue(shadowOf(activity).lastRequestedPermission != null)
            assertTrue(labels(view).contains("停止中"))
        }
    }

    @Test
    fun microphoneActionsFollowHeadsetAvailabilityWithoutRequestingPermission() {
        withMicrophoneScreen { activity ->
            val view = activity.window.decorView
            val record = button(view, "録音 (5秒)")!!
            val conversation = button(view, "会話接続を開始 (60秒・試験)")!!
            val audio = activity.getSystemService(AudioManager::class.java)
            val mainLooper = shadowOf(Looper.getMainLooper())

            assertFalse(record.isEnabled)
            assertFalse(conversation.isEnabled)

            connectPioneer(audio)
            mainLooper.idleFor(Duration.ofSeconds(1))
            assertTrue(record.isEnabled)
            assertTrue(conversation.isEnabled)

            shadowOf(audio).setAvailableCommunicationDevices(emptyList())
            mainLooper.idleFor(Duration.ofSeconds(1))
            assertFalse(record.isEnabled)
            assertFalse(conversation.isEnabled)
            assertFalse(button(view, "録音を再生")!!.isEnabled)
            assertTrue(labels(view).any { it.contains("通話音声 未接続") })
            assertTrue(labels(view).contains("停止中"))
            assertNull(shadowOf(activity).lastRequestedPermission)
        }
    }

    private fun withMicrophoneScreen(
        headsetConnected: Boolean = false,
        check: (BluetoothMicSetupActivity) -> Unit,
    ) {
        val controller = Robolectric.buildActivity(BluetoothMicSetupActivity::class.java).setup()
        val mainLooper = shadowOf(Looper.getMainLooper())
        try {
            val activity = controller.get()
            if (headsetConnected) connectPioneer(activity.getSystemService(AudioManager::class.java))
            mainLooper.idleFor(Duration.ofSeconds(1))
            check(activity)
        } finally {
            controller.pause().stop().destroy()
            mainLooper.idle()
        }
    }

    private fun connectPioneer(audio: AudioManager) {
        val media = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP).build()
        val port = ReflectionHelpers.getField<Any>(media, "mPort")
        ReflectionHelpers.setField(port, "mName", PioneerBluetoothConnection.DEVICE_NAME)
        val sco = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO).build()
        ReflectionHelpers.setField(ReflectionHelpers.getField<Any>(sco, "mPort"), "mRole", 2)
        shadowOf(audio).setOutputDevices(listOf(media, sco))
        shadowOf(audio).setAvailableCommunicationDevices(listOf(sco))
    }

    private fun editText(view: View): EditText? = when (view) {
        is EditText -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { editText(view.getChildAt(it)) }
        else -> null
    }

    private fun button(view: View, text: String): Button? = when (view) {
        is Button -> view.takeIf { it.text.toString() == text }
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { button(view.getChildAt(it), text) }
        else -> null
    }

    private fun labels(view: View): List<String> = when (view) {
        is TextView -> listOf(view.text.toString())
        is ViewGroup -> (0 until view.childCount).flatMap { labels(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun switches(view: View): List<Switch> = when (view) {
        is Switch -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { switches(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun spinner(view: View): Spinner? = when (view) {
        is Spinner -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { spinner(view.getChildAt(it)) }
        else -> null
    }
}
