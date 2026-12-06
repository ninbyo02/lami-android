package io.github.ninbyo02.lami.tts

import kotlinx.coroutines.channels.ReceiveChannel

/** Owns a reply as one ordered stream, including while an earlier playback is finishing. */
internal interface LamiReplyStreamVoiceEngine : LamiVoiceEngine {
    /** Takes ownership of input and queues the stream without splitting it into playback jobs. */
    fun speakReplyStream(phrases: ReceiveChannel<String>)
}
