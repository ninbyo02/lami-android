package io.github.ninbyo02.lami.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRouting
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.Closeable
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal fun AudioDeviceInfo.matchesSpeechDevice(other: AudioDeviceInfo): Boolean =
    id == other.id && type == other.type && address == other.address

internal fun AudioRouting.speechRoutedDevices(): List<AudioDeviceInfo> =
    if (Build.VERSION.SDK_INT >= 36) routedDevices else listOfNotNull(routedDevice)

/** The predicted output is used for consent; the player verifies the actual output before speech. */
internal class RoutedSpeechOutput private constructor(
    val context: Context,
    val device: AudioDeviceInfo,
    val usage: Int,
) {
    val attributes: AudioAttributes = attributes(usage)
    val label: String get() = when (device.type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> "本体スピーカー"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "受話口"
        else -> device.productName.toString().ifBlank { "外部音声出力" }
    }

    val headsetKey: String? get() = calendarHeadsetKey(device.type, device.address.orEmpty(), device.productName.toString(),
        if (device.type in attachedHeadsetTypes) HeadsetConnectionKeys.key(context, device) else null)

    fun sameDevice(other: RoutedSpeechOutput): Boolean = usage == other.usage && matches(other.device)

    fun matches(candidate: AudioDeviceInfo): Boolean = device.matchesSpeechDevice(candidate)

    fun isCurrent(): Boolean = current(context, usage)?.let(::sameDevice) == true

    companion object {
        fun attributes(usage: Int): AudioAttributes = AudioAttributes.Builder().setUsage(usage)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

        fun current(context: Context, usage: Int): RoutedSpeechOutput? = runCatching {
            val audio = context.getSystemService(AudioManager::class.java)
            val device = audio.getAudioDevicesForAttributes(attributes(usage)).singleOrNull()
                ?.takeIf { it.isSink } ?: return@runCatching null
            RoutedSpeechOutput(context.applicationContext, device, usage)
        }.getOrNull()
    }
}

private val attachedHeadsetTypes = setOf(AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET,
    AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE)
private val bluetoothAddress = Regex("(?:[0-9A-F]{2}:){5}[0-9A-F]{2}")

/** Bluetooth profiles of the same explicitly designated device may differ between chat and a call. */
internal fun calendarHeadsetKey(type: Int, address: String, productName: String, connectionKey: String? = null): String? = when (type) {
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
    AudioDeviceInfo.TYPE_BLE_HEADSET -> address.uppercase(Locale.ROOT).takeIf {
        bluetoothAddress.matches(it) && it != "00:00:00:00:00:00" && it != "02:00:00:00:00:00"
    }?.let { "bluetooth:$it" }
    AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> connectionKey?.let { "wired:$type:$it" }
    AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE ->
        connectionKey?.let { "usb:$it:$address:$productName" }
    else -> null
}

/** A jack or USB port does not identify the attached physical headphones across reconnections. */
private object HeadsetConnectionKeys {
    private var registered = false
    private val keys = mutableMapOf<Int, String>()
    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = synchronized(this@HeadsetConnectionKeys) {
            removedDevices.forEach { keys.remove(it.id) }
        }
    }

    @Synchronized fun key(context: Context, device: AudioDeviceInfo): String? = runCatching {
        val audio = context.getSystemService(AudioManager::class.java)
        if (!registered) {
            audio.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
            registered = true
        }
        if (audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).none { it.id == device.id }) return@runCatching null
        keys.getOrPut(device.id) { UUID.randomUUID().toString() }
    }.getOrNull()
}

/** One playback request owns this authorization, including synthesis, fallback and queued PCM. */
internal class SpeechOutputAuthorization(val output: RoutedSpeechOutput, private val onFailure: () -> Unit = {}) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SpeechOutputAuthorization>

    private val lock = Any()
    private var revoked = false
    private val listeners = mutableSetOf<() -> Unit>()
    private val audio = output.context.getSystemService(AudioManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val monitoring = AtomicBoolean(false)
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (removedDevices.any(output::matches) || !isCurrent()) fail()
        }
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (!isCurrent()) fail()
        }
    }
    private val checkRoute = object : Runnable {
        override fun run() {
            if (!isCurrent()) fail()
            else handler.postDelayed(this, 100L)
        }
    }

    init {
        try {
            audio.registerAudioDeviceCallback(devices, handler)
            monitoring.set(true)
            if (!isCurrent()) { fail(); stopMonitoring() } else handler.postDelayed(checkRoute, 100L)
        } catch (_: Exception) { fail() }
    }

    fun isCurrent(): Boolean = synchronized(lock) { !revoked } && output.isCurrent()

    fun ensureCurrent() {
        if (!isCurrent()) {
            fail()
            throw IllegalStateException("Speech output changed")
        }
    }

    fun actualDevices(routing: AudioRouting): List<AudioDeviceInfo> = routing.speechRoutedDevices()

    fun matchesActual(devices: List<AudioDeviceInfo>): Boolean =
        devices.singleOrNull()?.let(output::matches) == true

    fun onRevoked(listener: () -> Unit): Closeable {
        val callNow = synchronized(lock) {
            if (revoked) true else { listeners.add(listener); false }
        }
        if (callNow) listener()
        return Closeable { synchronized(lock) { listeners.remove(listener) } }
    }

    fun revoke() = end(failed = false)
    fun fail() = end(failed = true)

    private fun end(failed: Boolean) {
        val callbacks = synchronized(lock) {
            if (revoked) return
            revoked = true
            listeners.toList().also { listeners.clear() }
        }
        callbacks.forEach { runCatching(it) }
        stopMonitoring()
        if (failed) runCatching(onFailure)
    }

    private fun stopMonitoring() {
        handler.removeCallbacks(checkRoute)
        if (monitoring.compareAndSet(true, false)) runCatching { audio.unregisterAudioDeviceCallback(devices) }
    }
}
