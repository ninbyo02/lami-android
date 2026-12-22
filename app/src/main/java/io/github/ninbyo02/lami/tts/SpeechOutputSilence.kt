package io.github.ninbyo02.lami.tts

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import io.github.ninbyo02.lami.BuildConfig
import io.github.ninbyo02.lami.assistant.AssistantPackagePolicy

/** Same private USB route selection used by the two chat speech players. */
internal fun preferredChatSpeechUsbOutput(audio: AudioManager, androidVoice: Boolean): AudioDeviceInfo? {
    val enabled = if (androidVoice) BuildConfig.APPLICATION_ID.endsWith(".assistantprobe")
        else AssistantPackagePolicy.enabled(BuildConfig.APPLICATION_ID, BuildConfig.DEBUG)
    if (!enabled) return null
    return audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).singleOrNull {
        (it.type == AudioDeviceInfo.TYPE_USB_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_DEVICE) &&
            it.productName.toString().contains("Jabra Evolve2 40 SE", ignoreCase = true)
    }
}

internal data class SpeechOutputSilence(val chat: Boolean = false, val live: Boolean = false)

internal fun isSpeechOutputSilent(
    volume: Int,
    streamMuted: Boolean,
    ringerBlocked: Boolean = false,
    groupMuted: Boolean = false,
): Boolean = volume == 0 || streamMuted || groupMuted || ringerBlocked

internal fun shouldShowSpriteMuteMask(enabled: Boolean, readAloud: Boolean, outputSilent: Boolean): Boolean =
    enabled && (!readAloud || outputSilent)

private fun speechOutputIsSilent(
    audio: AudioManager,
    usage: Int,
    fallbackStream: Int,
    ringerBlocked: Boolean = false,
): Boolean {
    val attributes = AudioAttributes.Builder().setUsage(usage)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    val stream = runCatching { attributes.volumeControlStream }
        .getOrDefault(fallbackStream).takeIf { it >= 0 } ?: fallbackStream
    // Some Android audio policies mute a volume group independently of its legacy stream.
    val groupMuted = runCatching {
        val group = audio.getVolumeGroupIdForAttributes(attributes)
        group >= 0 && audio.isVolumeGroupMuted(group)
    }.getOrDefault(false)
    return isSpeechOutputSilent(
        volume = runCatching { audio.getStreamVolume(stream) }.getOrDefault(-1),
        streamMuted = runCatching { audio.isStreamMute(stream) }.getOrDefault(false),
        ringerBlocked = ringerBlocked,
        groupMuted = groupMuted,
    )
}

internal fun readSpeechOutputSilence(audio: AudioManager, androidVoice: Boolean): SpeechOutputSilence {
    // Chat speech itself enforces silent/vibrate mode for the ordinary route.
    // Live speech uses the communication stream, which can remain audible in silent mode.
    val ringerBlocked = runCatching {
        audio.ringerMode != AudioManager.RINGER_MODE_NORMAL &&
            preferredChatSpeechUsbOutput(audio, androidVoice) == null
    }.getOrDefault(false)
    return SpeechOutputSilence(
        chat = speechOutputIsSilent(
            audio,
            if (androidVoice) AudioAttributes.USAGE_MEDIA else AudioAttributes.USAGE_ASSISTANT,
            AudioManager.STREAM_MUSIC,
            ringerBlocked,
        ),
        live = speechOutputIsSilent(audio, AudioAttributes.USAGE_VOICE_COMMUNICATION, AudioManager.STREAM_VOICE_CALL),
    )
}
