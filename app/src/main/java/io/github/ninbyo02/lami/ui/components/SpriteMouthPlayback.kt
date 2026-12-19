package io.github.ninbyo02.lami.ui.components

import io.github.ninbyo02.lami.data.SpriteMouthFrames
import io.github.ninbyo02.lami.tts.LiveVoiceMouth
import io.github.ninbyo02.lami.tts.LiveVoicePlaybackState

internal fun SpriteMouthFrames.frameFor(mouth: LiveVoiceMouth): Int = when (mouth) {
    LiveVoiceMouth.CLOSED -> closed
    LiveVoiceMouth.SMALL -> small
    LiveVoiceMouth.OPEN -> open
}

/** The playback state becomes active only after voice has actually been presented. */
internal fun SpriteMouthFrames.frameForPlayback(
    playback: LiveVoicePlaybackState,
    animationsEnabled: Boolean,
): Int? {
    if (playback.output == null) return null
    return frameFor(if (!animationsEnabled || playback.isSentencePause) LiveVoiceMouth.CLOSED else playback.mouth)
}
