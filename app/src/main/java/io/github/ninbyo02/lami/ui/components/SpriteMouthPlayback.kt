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
    if (playback.output == null || !animationsEnabled || playback.isSentencePause || playback.mouth == LiveVoiceMouth.CLOSED) {
        return null
    }
    return playback.vowel?.let { activeVowels?.frame(it) }
}

internal val DEFAULT_MOUTH_REPLACEMENT_STATUSES = setOf(
    LamiSpriteStatus.Speaking,
    LamiSpriteStatus.TalkShort,
    LamiSpriteStatus.TalkLong,
    LamiSpriteStatus.TalkCalm,
)
