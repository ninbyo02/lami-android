package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.MainThread
import io.github.ninbyo02.lami.ui.screens.settings.LiveConversationMicPreference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class ChatLiveConversationAudioRouteStatus(
    val label: String,
    val canListen: Boolean,
    val error: String? = null,
    val headset: Boolean = false,
    val bluetoothInputType: Int? = null,
    val preferredCaptureDevice: AudioDeviceInfo? = null,
)

/** Scope a communication-device request to a visible live conversation. */
@MainThread
internal class ChatLiveConversationAudioRoute private constructor(
    context: Context,
    private val preference: LiveConversationMicPreference,
    private val manageCommunicationMode: Boolean,
    private val useVoiceRecognitionOnPhone: Boolean,
) : AutoCloseable {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val mutableStatus = MutableStateFlow(ChatLiveConversationAudioRouteStatus("自動", false))
    val status: StateFlow<ChatLiveConversationAudioRouteStatus> = mutableStatus.asStateFlow()

    private var requestedDevice: AudioDeviceInfo? = null
    private var ownsCommunicationMode = false
    private var closed = false
    private var deviceCallbackRegistered = false
    private var routeListenerRegistered = false
    private val routeTimeout = Runnable {
        if (!closed && requestedDevice != null) {
            releaseRequest()
            publishFailure("音声経路を切り替えられませんでした。")
        }
    }
    private val routeListener = AudioManager.OnCommunicationDeviceChangedListener { refreshSelectedRoute() }
    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = updateRequest()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = updateRequest()
    }

    init {
        try {
            if (audio == null) {
                publishFailure("この端末の音声経路を取得できませんでした。")
            } else {
                audio.addOnCommunicationDeviceChangedListener(context.mainExecutor, routeListener)
                routeListenerRegistered = true
                audio.registerAudioDeviceCallback(deviceCallback, handler)
                deviceCallbackRegistered = true
                updateRequest()
            }
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Unable to watch the audio route", failure)
            publishFailure("この端末の音声経路を取得できませんでした。")
        }
    }

    private fun updateRequest() {
        val manager = audio ?: return
        if (closed) return
        try {
            val devices = manager.availableCommunicationDevices
            val target = selectLiveConversationOutput(devices, manager.communicationDevice, preference)
            if (target == null) {
                releaseRequest()
                when (preference) {
                    LiveConversationMicPreference.AUTO -> publishDefault()
                    LiveConversationMicPreference.HEADSET -> publishFailure("マイク付きヘッドセットを接続してください。")
                    LiveConversationMicPreference.PHONE -> publishFailure("端末の音声経路を選択できませんでした。")
                }
                return
            }
            if (useVoiceRecognitionOnPhone && target.isPhone) {
                // HAAS screen sharing uses half-duplex VOICE_RECOGNITION capture.
                // A communication-device request can switch the vendor microphone
                // processing to call mode even when the selected input is the phone.
                releaseRequest()
                val microphone = manager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
                if (microphone == null) {
                    publishFailure("端末のマイクを選択できませんでした。")
                } else {
                    mutableStatus.value = ChatLiveConversationAudioRouteStatus(routeName(target), true,
                        preferredCaptureDevice = microphone)
                }
                return
            }
            if (target.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER && devices.none { it.isHeadset }) {
                // Built-in ASR needs no communication device. The TTS player routes its own output.
                releaseRequest()
                mutableStatus.value = ChatLiveConversationAudioRouteStatus(routeName(target), true)
                return
            }
            if (requestedDevice?.id == target.id) {
                refreshSelectedRoute()
                return
            }
            releaseRequest()
            if (manageCommunicationMode && manager.mode == AudioManager.MODE_NORMAL) {
                manager.mode = AudioManager.MODE_IN_COMMUNICATION
                ownsCommunicationMode = true
            }
            if (!manager.setCommunicationDevice(target)) {
                releaseRequest()
                publishFailure("音声経路を切り替えられませんでした。")
                return
            }
            requestedDevice = target
            refreshSelectedRoute()
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Unable to select the communication device", failure)
            releaseRequest()
            publishFailure("音声経路を切り替えられませんでした。")
        }
    }

    private fun refreshSelectedRoute() {
        if (closed) return
        val target = requestedDevice ?: return
        handler.removeCallbacks(routeTimeout)
        val current = runCatching { audio?.communicationDevice }.getOrNull()
        if (current?.id == target.id) {
            mutableStatus.value = ChatLiveConversationAudioRouteStatus(routeName(target), true,
                headset = target.isHeadset, bluetoothInputType = target.bluetoothInputType)
        } else {
            mutableStatus.value = ChatLiveConversationAudioRouteStatus("${routeName(target)} に接続中", false)
            handler.postDelayed(routeTimeout, ROUTE_TIMEOUT_MS)
        }
    }

    private fun publishDefault() {
        mutableStatus.value = ChatLiveConversationAudioRouteStatus(defaultRouteLabel(), true,
            headset = runCatching { audio?.communicationDevice?.isHeadset == true }.getOrDefault(false))
    }

    private fun publishFailure(message: String) {
        mutableStatus.value = if (preference == LiveConversationMicPreference.AUTO) {
            ChatLiveConversationAudioRouteStatus(defaultRouteLabel(), true, message)
        } else {
            ChatLiveConversationAudioRouteStatus(preference.displayName, false, message)
        }
    }

    private fun defaultRouteLabel(): String {
        val current = runCatching { audio?.communicationDevice }.getOrNull()
        return "自動（${current?.let(::routeName) ?: "Android"}）"
    }

    private fun releaseRequest() {
        handler.removeCallbacks(routeTimeout)
        val manager = audio ?: return
        if (requestedDevice != null) {
            requestedDevice = null
            runCatching { manager.clearCommunicationDevice() }
                .onFailure { Log.w(TAG, "Unable to clear the communication device", it) }
        }
        if (ownsCommunicationMode) {
            ownsCommunicationMode = false
            runCatching { manager.mode = AudioManager.MODE_NORMAL }
                .onFailure { Log.w(TAG, "Unable to reset communication mode", it) }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        if (routeListenerRegistered) {
            runCatching { audio?.removeOnCommunicationDeviceChangedListener(routeListener) }
                .onFailure { Log.w(TAG, "Unable to remove the communication route listener", it) }
        }
        if (deviceCallbackRegistered) {
            runCatching { audio?.unregisterAudioDeviceCallback(deviceCallback) }
                .onFailure { Log.w(TAG, "Unable to unregister the audio device callback", it) }
        }
        releaseRequest()
    }

    companion object {
        private const val TAG = "LiveConversationAudio"
        private const val ROUTE_TIMEOUT_MS = 30_000L

        fun open(
            context: Context,
            preference: LiveConversationMicPreference,
            manageCommunicationMode: Boolean = true,
            useVoiceRecognitionOnPhone: Boolean = false,
        ): ChatLiveConversationAudioRoute =
            ChatLiveConversationAudioRoute(context, preference, manageCommunicationMode, useVoiceRecognitionOnPhone)
    }
}

internal fun selectLiveConversationOutput(
    devices: List<AudioDeviceInfo>,
    currentDevice: AudioDeviceInfo?,
    preference: LiveConversationMicPreference,
): AudioDeviceInfo? {
    val current = devices.firstOrNull { it.id == currentDevice?.id }
    val headset = current?.takeIf { it.isHeadset } ?: devices.firstOrNull { it.isHeadset }
    val phone = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        ?: current?.takeIf { it.isPhone }
        ?: devices.firstOrNull { it.isPhone }
    return when (preference) {
        LiveConversationMicPreference.AUTO -> headset ?: phone
        LiveConversationMicPreference.HEADSET -> headset
        LiveConversationMicPreference.PHONE -> phone
    }
}

private val AudioDeviceInfo.isHeadset: Boolean
    get() = when (type) {
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> true
        else -> false
    }

private val AudioDeviceInfo.bluetoothInputType: Int?
    get() = type.takeIf { it == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it == AudioDeviceInfo.TYPE_BLE_HEADSET }

private val AudioDeviceInfo.isPhone: Boolean
    get() = type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER || type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE

private fun routeName(device: AudioDeviceInfo): String = when (device.type) {
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "本体スピーカー"
    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "受話口"
    else -> device.productName.toString().ifBlank { "ヘッドセット" }
}
