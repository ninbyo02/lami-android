package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.tts.LiveConversationSpeech
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** ON/OFF status words can be confused by ASR; neither is a user request during this notice. */
internal fun liveCameraNoticeEchoText(spoken: String?): String? = when (spoken) {
    "オンです。", "オフです。" -> "オンです。\nオフです。"
    else -> spoken
}

/** A camera notice owns cancellable PCM playback, never an entry in the reply speech queue. */
internal suspend fun playLiveCameraNotice(
    camera: LiveConversationCamera,
    message: String,
    epoch: Long,
    voice: LiveConversationSpeech,
    revision: Long = camera.noticeSpeechRevision,
) {
    try {
        if (camera.epoch != epoch || camera.notice != message) return
        // Short status words fit the existing whole-clip cue path; the screen keeps the
        // full explanation. Avoid speaking a camera instruction back into its recognizer.
        val speech = camera.claimNoticeSpeech(revision) ?: return
        val pcm = voice.prepareBackchannel(speech) ?: return
        currentCoroutineContext().ensureActive()
        if (camera.noticeSpeech != speech) return
        val owner = camera.beginNoticeSpeech(message, epoch, speech, revision) ?: return
        try {
            voice.playBackchannel(pcm)
        } finally {
            camera.endNoticeSpeech(owner)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // Spoken status is optional. The current camera state remains visible.
    }
}
