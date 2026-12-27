package io.github.ninbyo02.lami.tts

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** Use the media profile of the Bluetooth device that Android is already routing to. */
internal fun bluetoothSpeechMediaOutput(
    audio: AudioManager,
    wakeHeadset: AudioDeviceInfo? = null,
): AudioDeviceInfo? = runCatching {
    val media = audio.getAudioDevicesForAttributes(
        RoutedSpeechOutput.attributes(AudioAttributes.USAGE_MEDIA),
    ).singleOrNull()
    if (wakeHeadset == null && media?.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) return@runCatching media
    val communication = wakeHeadset ?: media ?: return@runCatching null
    if (communication.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO) return@runCatching null
    val outputs = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
    val a2dp = outputs.filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
    val address = calendarHeadsetKey(communication.type, communication.address.orEmpty(), "")
    val matchingAddress = a2dp.singleOrNull {
        address != null && calendarHeadsetKey(it.type, it.address.orEmpty(), "") == address
    }
    val matchingName = a2dp.singleOrNull {
        communication.productName.isNotBlank() &&
            communication.productName.toString().equals(it.productName.toString(), ignoreCase = true)
    }
    // Some vendors report an all-zero SCO address and a generic port name.
    // Use the sole pair of classic audio ports when Android exposes both profiles.
    matchingAddress ?: matchingName ?: a2dp.singleOrNull()
        ?.takeIf { outputs.count { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO } == 1 }
}.getOrNull()

internal fun AudioTrack.isOnBluetoothMediaOutput(output: AudioDeviceInfo): Boolean =
    routedDevice?.let { it.id == output.id && it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP } == true

/** Submit silence until the A2DP route and its playback head have both settled. */
internal suspend fun prepareBluetoothMediaPcm(
    track: AudioTrack,
    output: AudioDeviceInfo,
    firstPcmReady: () -> Boolean,
    onPlaying: () -> Unit,
): Int {
    check(track.setPreferredDevice(output)) { "Bluetoothのメディア出力を選択できませんでした" }
    track.setStartThresholdInFrames(1)
    val silence = FloatArray(LamiPcmContract.SAMPLE_RATE / 50)
    val reserve = silence.size * 3
    val readiness = PcmRouteReadiness()
    val deadline = SystemClock.elapsedRealtime() + 2_400L
    var submitted = 0
    while (true) {
        currentCoroutineContext().ensureActive()
        val now = SystemClock.elapsedRealtime()
        val head = track.playbackHeadPosition.toUInt().toLong()
        val ready = readiness.observe(output.id.takeIf { track.isOnBluetoothMediaOutput(output) }, head, now, 350L)
        if (ready && firstPcmReady()) return submitted
        check(ready || now < deadline) { "Bluetoothのメディア出力に切り替えられませんでした" }
        if (submitted - head < reserve) {
            val count = track.write(silence, 0, silence.size, AudioTrack.WRITE_NON_BLOCKING)
            check(count >= 0) { "Bluetooth出力の準備に失敗しました" }
            if (count > 0 && submitted == 0) {
                track.play()
                onPlaying()
            }
            submitted += count
        }
        delay(10L)
    }
}

/** A route reported before its mixer is running can still move or be muted. */
internal class PcmRouteReadiness {
    private var previousRoute: Int? = null
    private var stableSinceMs = 0L
    private var stableSinceFrame = 0L
    private var previousFrame = 0L

    fun observe(routeId: Int?, playedFrames: Long, nowMs: Long, settleMillis: Long): Boolean {
        if (routeId == null || playedFrames <= 0) {
            previousRoute = null
            return false
        }
        if (routeId != previousRoute || playedFrames < previousFrame) {
            stableSinceMs = nowMs
            stableSinceFrame = playedFrames
            previousRoute = routeId
        }
        previousFrame = playedFrames
        return nowMs - stableSinceMs >= settleMillis &&
            playedFrames - stableSinceFrame >= LamiPcmContract.SAMPLE_RATE * settleMillis / 1_000
    }
}
