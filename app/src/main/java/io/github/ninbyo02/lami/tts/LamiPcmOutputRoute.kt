package io.github.ninbyo02.lami.tts

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRouting
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.Closeable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** Applies the same private-output policy to every local PCM player. */
internal class LamiPcmOutputRoute(
    context: Context,
    private val track: AudioTrack,
    private val authorization: SpeechOutputAuthorization? = null,
) {
    private val app = context.applicationContext
    private val audio = app.getSystemService(AudioManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val failed = Channel<Unit>(Channel.CONFLATED)
    val failures: ReceiveChannel<Unit> get() = failed
    private val usbDevice = preferredChatSpeechUsbOutput(audio, androidVoice = false)
    private val requiredDevice = authorization?.output?.device ?: usbDevice
    private var revocation: Closeable? = null
    private var failure: String? = null
    private var closed = false
    private var routeVerified = false
    private var draining = false
    private var receiverRegistered = false
    private var deviceCallbackRegistered = false
    private var routingListenerRegistered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = synchronized(lock) {
            if (closed) return@synchronized
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                failLocked("Speech output became noisy")
            } else if ((usbDevice == null || authorization != null) && audio.ringerMode != AudioManager.RINGER_MODE_NORMAL) {
                failLocked("Speech output is blocked in silent/vibrate mode")
            }
        }
    }
    private val routingListener = AudioRouting.OnRoutingChangedListener { routing ->
        synchronized(lock) {
            if (!closed && requiredDevice != null) {
                val actual = actualDevices(routing)
                if (actual.isNotEmpty() && !matchesRequired(actual) ||
                    actual.isEmpty() && routeVerified && !draining) {
                    failLocked("Speech output route changed")
                }
            }
        }
    }
    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = synchronized(lock) {
            if (!closed && requiredDevice != null && removedDevices.any { it.id == requiredDevice.id }) {
                failLocked("Speech output disconnected")
            }
        }
    }

    init {
        try {
            app.registerReceiver(receiver, IntentFilter().apply {
                addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
                addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            }, Context.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
            track.addOnRoutingChangedListener(routingListener, handler)
            routingListenerRegistered = true
            if (requiredDevice != null) {
                audio.registerAudioDeviceCallback(deviceCallback, handler)
                deviceCallbackRegistered = true
            }
            revocation = authorization?.onRevoked { synchronized(lock) { failLocked("Speech output permission ended") } }
        } catch (error: Exception) {
            synchronized(lock) { unregisterLocked(); closed = true; failed.close() }
            throw error
        }
    }

    /** Returns only the silent preflight frames; the player accounts for this head offset. */
    suspend fun prepare(): Int {
        ensureAllowed()
        val device = requiredDevice ?: return 0
        mutate {
            if (!track.setPreferredDevice(device)) failLocked("Speech output rejected")
            checkHealthyLocked()
            track.setStartThresholdInFrames(1)
        }
        val silence = FloatArray(LamiPcmContract.SAMPLE_RATE / 200)
        val deadline = SystemClock.elapsedRealtime() + 1_000
        var written = 0
        var playing = false
        while (written < silence.size) {
            currentCoroutineContext().ensureActive()
            if (SystemClock.elapsedRealtime() >= deadline) abort("Speech output preflight write timed out")
            val count = mutate {
                track.write(silence, written, silence.size - written, AudioTrack.WRITE_NON_BLOCKING)
            }
            if (count < 0 || count > silence.size - written) abort("Speech output preflight write failed: $count")
            if (count == 0) {
                delay(5)
            } else {
                written += count
                // Even a very small native buffer can begin routing after its
                // first silence frame instead of filling up before play().
                if (!playing) {
                    mutate { track.play() }
                    playing = true
                }
            }
        }
        while (true) {
            currentCoroutineContext().ensureActive()
            val verified = mutate {
                val actual = actualDevices(track)
                if (actual.isNotEmpty()) {
                    if (!matchesRequired(actual)) failLocked("Speech output route changed")
                    checkHealthyLocked()
                    routeVerified = true
                    true
                } else false
            }
            if (verified) return written
            if (SystemClock.elapsedRealtime() >= deadline) abort("Speech output route unavailable")
            delay(5)
        }
    }

    fun ensureAllowed(): Unit = synchronized(lock) { ensureAllowedLocked() }

    fun <T> mutate(action: () -> T): T = synchronized(lock) {
        ensureAllowedLocked()
        action()
    }

    /** AudioTrack may report no routed device while its accepted EOS tail drains. */
    fun stopForEos(): Unit = synchronized(lock) {
        ensureAllowedLocked()
        draining = true
        track.stop()
    }

    fun close(release: () -> Unit): Unit = synchronized(lock) {
        if (!closed) {
            closed = true
            unregisterLocked()
            failed.close()
            release()
        }
    }

    private fun ensureAllowedLocked() {
        checkHealthyLocked()
        if (authorization != null && !authorization.isCurrent()) {
            failLocked("Speech output permission ended")
        }
        if (usbDevice == null || authorization != null) {
            if (audio.ringerMode != AudioManager.RINGER_MODE_NORMAL) {
                failLocked("Speech output is blocked in silent/vibrate mode")
            }
        }
        if (requiredDevice != null && audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).none { it.id == requiredDevice.id }) {
            failLocked("Speech output disconnected")
        } else if (requiredDevice != null && routeVerified) {
            val actual = actualDevices(track)
            if (!matchesRequired(actual) && !(draining && actual.isEmpty())) failLocked("Speech output route changed")
        }
        checkHealthyLocked()
    }

    private fun actualDevices(routing: AudioRouting): List<AudioDeviceInfo> =
        authorization?.actualDevices(routing) ?: listOfNotNull(routing.routedDevice)

    private fun matchesRequired(actual: List<AudioDeviceInfo>): Boolean =
        authorization?.matchesActual(actual) ?: (actual.singleOrNull()?.id == requiredDevice?.id)

    private fun checkHealthyLocked() {
        check(!closed) { "Speech output is closed" }
        failure?.let { throw IllegalStateException(it) }
    }

    private fun abort(reason: String): Nothing = synchronized(lock) {
        failLocked(reason)
        throw IllegalStateException(failure ?: reason)
    }

    private fun failLocked(reason: String) {
        if (closed || failure != null) return
        failure = reason
        // EOS stop still drains accepted audio. Mute regardless of playState,
        // and prevent a concurrent write or play from undoing this abort.
        runCatching { track.setVolume(0f) }
        runCatching { track.pause() }
        runCatching { track.flush() }
        authorization?.fail()
        failed.trySend(Unit)
    }

    private fun unregisterLocked() {
        revocation?.close()
        revocation = null
        if (receiverRegistered) runCatching { app.unregisterReceiver(receiver) }
        if (deviceCallbackRegistered) runCatching { audio.unregisterAudioDeviceCallback(deviceCallback) }
        if (routingListenerRegistered) runCatching { track.removeOnRoutingChangedListener(routingListener) }
        receiverRegistered = false
        deviceCallbackRegistered = false
        routingListenerRegistered = false
    }
}
