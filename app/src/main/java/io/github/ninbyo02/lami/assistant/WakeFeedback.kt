package io.github.ninbyo02.lami.assistant

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibratorManager
import android.util.Log
import java.io.Closeable
import kotlin.math.roundToInt

private const val TAG = "LamiWakeWord"

/** Wake confirmation is notification feedback; Android applies the notification vibration settings. */
internal fun requestWakeHaptic(context: Context): Boolean = try {
    val vibrator = context.getSystemService(VibratorManager::class.java)?.defaultVibrator
    if (vibrator?.hasVibrator() == true) {
        vibrator.vibrate(
            VibrationEffect.createOneShot(70L, VibrationEffect.DEFAULT_AMPLITUDE),
            VibrationAttributes.createForUsage(VibrationAttributes.USAGE_NOTIFICATION),
        )
        true
    } else false
} catch (failure: RuntimeException) {
    Log.w(TAG, "wake_haptic_failed type=${failure.javaClass.simpleName}")
    false
}

internal data class WakeReplyMediaVolume(val level: Int, val maximum: Int, val muted: Boolean)

/** Read the TTS volume before selecting the command microphone's communication route. */
internal fun readWakeReplyMediaVolume(audio: AudioManager): WakeReplyMediaVolume? = try {
    val stream = AudioManager.STREAM_MUSIC
    WakeReplyMediaVolume(audio.getStreamVolume(stream), audio.getStreamMaxVolume(stream), audio.isStreamMute(stream))
} catch (failure: RuntimeException) {
    Log.w(TAG, "wake_reply_media_volume_unavailable type=${failure.javaClass.simpleName}")
    null
}

/** Classic Bluetooth uses separate hardware volume ranges for media and voice communication. */
internal fun wakeReplyScoVolumeTarget(
    callVolume: Int,
    minimum: Int,
    maximum: Int,
    mediaVolume: Int,
    mediaMaximum: Int,
): Int? {
    if (maximum <= minimum || callVolume !in minimum..maximum ||
        mediaMaximum <= 0 || mediaVolume !in 1..mediaMaximum) return null

    val mediaEquivalent = (maximum * mediaVolume.toDouble() / mediaMaximum)
        .roundToInt().coerceIn(minimum, maximum)
    return mediaEquivalent.takeIf { it != callVolume }
}

/** Match the media volume for the reply, then restore the user's call volume. */
internal fun acquireWakeReplyScoVolume(
    audio: AudioManager,
    output: AudioDeviceInfo,
    mediaVolume: WakeReplyMediaVolume?,
): Closeable? {
    if (output.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO) return null
    if (mediaVolume == null || mediaVolume.muted) return null

    fun ownsRoute(): Boolean =
        audio.communicationDevice?.id == output.id &&
            (audio.mode == AudioManager.MODE_NORMAL || audio.mode == AudioManager.MODE_IN_COMMUNICATION)

    val stream = AudioManager.STREAM_VOICE_CALL
    return try {
        if (!ownsRoute() || audio.isStreamMute(stream)) return null

        val previous = audio.getStreamVolume(stream)
        val target = wakeReplyScoVolumeTarget(previous, audio.getStreamMinVolume(stream),
            audio.getStreamMaxVolume(stream), mediaVolume.level, mediaVolume.maximum) ?: return null
        val restore = Closeable {
            // Leave a volume adjustment made by the user or a route change alone.
            runCatching {
                if (ownsRoute() && audio.getStreamVolume(stream) == target) {
                    audio.setStreamVolume(stream, previous, 0)
                    Log.i(TAG, "wake_reply_sco_volume_restored volume=$previous")
                }
            }.onFailure {
                Log.w(TAG, "wake_reply_sco_volume_restore_failed type=${it.javaClass.simpleName}")
            }
        }
        try {
            audio.setStreamVolume(stream, target, 0)
            Log.i(TAG, "wake_reply_sco_volume media=${mediaVolume.level}/${mediaVolume.maximum} previous=$previous target=$target actual=${audio.getStreamVolume(stream)}")
            restore
        } catch (failure: RuntimeException) {
            restore.close()
            throw failure
        }
    } catch (failure: RuntimeException) {
        Log.w(TAG, "wake_reply_sco_volume_failed type=${failure.javaClass.simpleName}")
        null
    }
}
