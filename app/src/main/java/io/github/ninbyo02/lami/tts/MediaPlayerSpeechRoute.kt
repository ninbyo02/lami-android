package io.github.ninbyo02.lami.tts

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRouting
import android.media.MediaPlayer
import android.os.Handler
import android.os.SystemClock
import androidx.annotation.MainThread
import java.io.Closeable

/** Keep synthesized speech muted until this player reports the selected output. */
@MainThread
internal class MediaPlayerSpeechRoute(
    context: Context,
    private val player: MediaPlayer,
    private val output: AudioDeviceInfo,
    private val handler: Handler,
    private val ensureAllowed: () -> Unit,
    private val onSpeechStarted: () -> Unit,
    private val onBlocked: (String) -> Unit,
) : Closeable {
    class Blocked(reason: String) : IllegalStateException(reason)

    private enum class Phase { WAITING_FOR_ROUTE, REWINDING, READY, SPEAKING, CLOSED }

    private val app = context.applicationContext
    private var phase = Phase.WAITING_FOR_ROUTE
    private var deadline = 0L
    private var noisyReceiverRegistered = false
    val speechStarted: Boolean get() = phase == Phase.SPEAKING

    private val poll = Runnable(::checkRoute)
    private val routingListener = AudioRouting.OnRoutingChangedListener { checkRoute() }
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                block(Blocked("Speech output became noisy"))
            }
        }
    }

    fun start() {
        runCatching {
            ensureAllowed()
            player.setVolume(0f, 0f)
            if (output.type != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE &&
                output.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER &&
                output.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE
            ) {
                // Mute on Android's disconnect warning before the route changes.
                app.registerReceiver(
                    noisyReceiver,
                    IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                    Context.RECEIVER_NOT_EXPORTED,
                )
                noisyReceiverRegistered = true
            }
            // Keep the route active even if a very short clip finishes while still muted.
            player.isLooping = true
            player.addOnRoutingChangedListener(routingListener, handler)
            player.setOnSeekCompleteListener {
                if (phase == Phase.REWINDING) {
                    phase = Phase.READY
                    checkRoute()
                }
            }
            deadline = SystemClock.uptimeMillis() + ROUTE_TIMEOUT_MS
            player.start()
        }.onFailure { block(it) }.onSuccess { checkRoute() }
    }

    private fun checkRoute() {
        if (phase == Phase.CLOSED) return
        runCatching {
            ensureAllowed()
            // Natural completion may clear the route before the completion listener runs.
            if (phase == Phase.SPEAKING && !player.isPlaying) return
            val actual = player.speechRoutedDevices()
            val matches = actual.singleOrNull()?.let(output::matchesSpeechDevice) == true
            if (!matches && (actual.isNotEmpty() || phase == Phase.SPEAKING)) {
                throw Blocked("Speech output route changed")
            }
            if (phase != Phase.SPEAKING && SystemClock.uptimeMillis() >= deadline) {
                throw Blocked("Speech output route verification timed out")
            }
            if (matches) when (phase) {
                Phase.WAITING_FOR_ROUTE -> {
                    phase = Phase.REWINDING
                    // Replay the part consumed by the muted probe, including the first syllable.
                    player.seekTo(0L, MediaPlayer.SEEK_CLOSEST)
                }
                Phase.READY -> {
                    player.isLooping = false
                    player.setVolume(1f, 1f)
                    phase = Phase.SPEAKING
                    onSpeechStarted()
                }
                else -> Unit
            }
            if (phase != Phase.CLOSED) {
                handler.removeCallbacks(poll)
                handler.postDelayed(poll, if (phase == Phase.SPEAKING) 50L else 10L)
            }
        }.onFailure { block(it) }
    }

    private fun block(failure: Throwable) {
        if (phase == Phase.CLOSED) return
        close()
        onBlocked(if (failure is Blocked) failure.message.orEmpty() else failure.javaClass.simpleName)
    }

    override fun close() {
        if (phase == Phase.CLOSED) return
        phase = Phase.CLOSED
        handler.removeCallbacks(poll)
        runCatching { player.setVolume(0f, 0f) }
        if (noisyReceiverRegistered) runCatching { app.unregisterReceiver(noisyReceiver) }
        runCatching { player.removeOnRoutingChangedListener(routingListener) }
        runCatching { player.setOnSeekCompleteListener(null) }
    }

    private companion object {
        const val ROUTE_TIMEOUT_MS = 1_000L
    }
}
