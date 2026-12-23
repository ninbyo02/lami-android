package io.github.ninbyo02.lami.assistant

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibratorManager
import android.util.Log
import java.io.Closeable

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

/** Some classic headsets report their minimum call gain when the SCO link opens. */
internal fun wakeReplyScoVolumeTarget(
    callVolume: Int,
    minimum: Int,
    maximum: Int,
    mediaVolume: Int,
    mediaMaximum: Int,
): Int? {
    if (callVolume != minimum || maximum <= minimum || mediaVolume <= 0 || mediaMaximum <= 0) return null

    // Use the existing media volume as an upper bound and limit the temporary
    // correction to 40% of the call volume range.
    val mediaEquivalent = maximum * mediaVolume / mediaMaximum
    val ceiling = maximum * 4 / 10
    return minOf(mediaEquivalent, ceiling).takeIf { it > minimum }
}

/** Hold a bounded call-volume correction for the short reply on its verified SCO route. */
internal fun acquireWakeReplyScoVolume(audio: AudioManager, output: AudioDeviceInfo): Closeable? {
    if (output.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO) return null

    fun ownsRoute(): Boolean =
        audio.communicationDevice?.id == output.id &&
            (audio.mode == AudioManager.MODE_NORMAL || audio.mode == AudioManager.MODE_IN_COMMUNICATION)

    val stream = AudioManager.STREAM_VOICE_CALL
    return try {
        if (!ownsRoute() || audio.isStreamMute(stream) || audio.isStreamMute(AudioManager.STREAM_MUSIC)) return null

        val previous = audio.getStreamVolume(stream)
        val target = wakeReplyScoVolumeTarget(previous, audio.getStreamMinVolume(stream),
            audio.getStreamMaxVolume(stream), audio.getStreamVolume(AudioManager.STREAM_MUSIC),
            audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)) ?: return null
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
            Log.i(TAG, "wake_reply_sco_volume previous=$previous target=$target actual=${audio.getStreamVolume(stream)}")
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
