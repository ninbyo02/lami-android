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
    private var blockedByAudioMode = false
    private var closed = false
    private var deviceCallbackRegistered = false
    private var routeListenerRegistered = false
    private var modeListenerRegistered = false
    private val routeTimeout = Runnable {
        if (!closed && requestedDevice != null) {
            releaseRequest()
            publishFailure("音声経路を切り替えられませんでした。")
        }
    }
    private val routeListener = AudioManager.OnCommunicationDeviceChangedListener { refreshSelectedRoute() }
    private val modeListener = AudioManager.OnModeChangedListener {
        val mode = runCatching { audio?.mode }.getOrNull() ?: return@OnModeChangedListener
        val blocked = !mayUseMicrophone(mode)
        if (blockedByAudioMode != blocked) updateRequest()
    }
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
                audio.addOnModeChangedListener(context.mainExecutor, modeListener)
                modeListenerRegistered = true
                audio.registerAudioDeviceCallback(deviceCallback, handler)
                deviceCallbackRegistered = true
                updateRequest()
            }
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Unable to watch the audio route", failure)
            publishUnavailable("この端末の音声経路を取得できませんでした。")
        }
    }

    private fun updateRequest() {
        val manager = audio ?: return
        if (closed) return
        try {
            blockedByAudioMode = !mayUseMicrophone(manager.mode)
            if (blockedByAudioMode) {
                releaseRequest()
                publishUnavailable("通話が終わってからマイクを利用できます。")
                return
            }
            val devices = manager.availableCommunicationDevices
            val target = selectLiveConversationOutput(devices, manager.communicationDevice, preference)
            if (target == null) {
                releaseRequest()
                when (preference) {
                    LiveConversationMicPreference.AUTO -> publishPhoneMicrophone(manager)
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
                publishPhoneMicrophone(manager)
                return
            }
            if (target.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER && devices.none { it.isHeadset }) {
                // Built-in ASR needs no communication device. The TTS player routes its own output.
                releaseRequest()
                publishPhoneMicrophone(manager)
                return
            }
            if (requestedDevice?.id == target.id) {
                refreshSelectedRoute()
                return
            }
            releaseRequest()
            if (manageCommunicationMode && manager.mode == AudioManager.MODE_NORMAL) {
                ownsCommunicationMode = true
                manager.mode = AudioManager.MODE_IN_COMMUNICATION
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
        val manager = audio ?: return
        val target = requestedDevice ?: return
        if (closed) return
        try {
            if (!mayUseMicrophone(manager.mode)) {
                updateRequest()
                return
            }
            val outputs = manager.availableCommunicationDevices
            if (outputs.none { it.id == target.id }) {
                updateRequest()
                return
            }
            val microphone = if (manager.communicationDevice?.id == target.id) {
                selectLiveConversationInput(target, outputs,
                    manager.getDevices(AudioManager.GET_DEVICES_INPUTS).asList())
            } else null
            if (microphone != null) {
                handler.removeCallbacks(routeTimeout)
                val label = if (target.isHeadset) routeName(target) else microphoneName(microphone)
                mutableStatus.value = ChatLiveConversationAudioRouteStatus(label, true,
                    headset = target.isHeadset, bluetoothInputType = target.bluetoothInputType,
                    preferredCaptureDevice = microphone)
                return
            }
            mutableStatus.value = ChatLiveConversationAudioRouteStatus("${routeName(target)} に接続中", false)
            if (!handler.hasCallbacks(routeTimeout)) handler.postDelayed(routeTimeout, ROUTE_TIMEOUT_MS)
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Unable to confirm the audio input", failure)
            releaseRequest()
            publishFailure("マイクの音声経路を確認できませんでした。")
        }
    }

    private fun mayUseMicrophone(mode: Int): Boolean = mode == AudioManager.MODE_NORMAL ||
        (mode == AudioManager.MODE_IN_COMMUNICATION && ownsCommunicationMode)

    private fun publishPhoneMicrophone(manager: AudioManager, warning: String? = null) {
        val microphone = runCatching { manager.getDevices(AudioManager.GET_DEVICES_INPUTS).asList().builtInMicrophone() }
            .getOrNull()
        if (microphone == null) {
            publishUnavailable("端末のマイクを選択できませんでした。")
        } else {
            mutableStatus.value = ChatLiveConversationAudioRouteStatus(microphoneName(microphone), true,
                error = warning, preferredCaptureDevice = microphone)
        }
    }

    private fun publishFailure(message: String) {
        val manager = audio
        if (preference == LiveConversationMicPreference.AUTO && manager != null &&
            runCatching { mayUseMicrophone(manager.mode) }.getOrDefault(false)) {
            publishPhoneMicrophone(manager, message)
        } else {
            publishUnavailable(message)
        }
    }

    private fun publishUnavailable(message: String) {
        mutableStatus.value = ChatLiveConversationAudioRouteStatus(preference.displayName, false, message)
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
        if (modeListenerRegistered) {
            runCatching { audio?.removeOnModeChangedListener(modeListener) }
                .onFailure { Log.w(TAG, "Unable to remove the audio mode listener", it) }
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

private fun selectLiveConversationInput(
    output: AudioDeviceInfo,
    outputs: List<AudioDeviceInfo>,
    inputs: List<AudioDeviceInfo>,
): AudioDeviceInfo? {
    if (output.isPhone) return inputs.builtInMicrophone()
    val inputsOfSameType = inputs.filter { it.type == output.type }
    val address = output.routingAddress()
    if (address != null) {
        inputsOfSameType.singleOrNull { address.equals(it.routingAddress(), ignoreCase = true) }?.let { return it }
    }
    // Some devices expose anonymous ports. Infer a pair only if each side has a single candidate.
    return inputsOfSameType.singleOrNull()?.takeIf {
        outputs.count { candidate -> candidate.type == output.type } == 1 &&
            (address == null || it.routingAddress() == null)
    }
}

private fun AudioDeviceInfo.routingAddress(): String? = address.orEmpty().trim().takeUnless {
    it.isEmpty() || it == "00:00:00:00:00:00" || it == "02:00:00:00:00:00"
}

private fun List<AudioDeviceInfo>.builtInMicrophone(): AudioDeviceInfo? =
    firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }

private fun microphoneName(device: AudioDeviceInfo): String =
    if (device.type == AudioDeviceInfo.TYPE_BUILTIN_MIC) "端末のマイク" else routeName(device)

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
