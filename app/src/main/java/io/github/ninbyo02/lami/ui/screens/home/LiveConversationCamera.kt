package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Session-owned camera state. Revoking an epoch rejects frames encoded before OFF or a restart. */
internal class LiveConversationCamera(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    var enabled by mutableStateOf(false); private set
    var ready by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set
    var notice by mutableStateOf<String?>(null); private set
    var noticeSpeech by mutableStateOf<String?>(null); private set
    var spokenNotice by mutableStateOf<String?>(null); private set
    var noticeSpeechRevision by mutableStateOf(0L); private set
    @Volatile var epoch = 0L; private set
    private var confirmUntil = 0L
    private var noticeSpeechSerial = 0L
    private var claimedSpeechRevision = -1L
    private var voiceOnPending = false
    private var speechDeadline = 0L
    val buffer = ChatLiveCameraBuffer()

    /** Buttons and restored preferences are silent; only an explicit voice request may reply. */
    fun request(on: Boolean, announce: Boolean = false) {
        confirmUntil = 0
        voiceOnPending = announce && on
        speechDeadline = clock() + 5_000
        publishNoticeSpeech(null)
        if (enabled != on || on && error != null) { epoch++; enabled = on; ready = false; error = null; buffer.clear() }
        notice = if (on && ready) "カメラはすでにオンです。" else if (on) "カメラを準備しています。" else "音声だけで続けます。"
        if (announce && (!on || ready)) {
            voiceOnPending = false
            publishNoticeSpeech(if (on) "オンです。" else "オフです。")
        }
    }
    private fun publishNoticeSpeech(text: String?) { noticeSpeech = text; noticeSpeechRevision++ }
    fun discardNoticeSpeech(revision: Long) {
        if (revision == noticeSpeechRevision) {
            claimedSpeechRevision = revision
            voiceOnPending = false
        }
    }
    fun claimNoticeSpeech(revision: Long): String? {
        if (revision != noticeSpeechRevision || claimedSpeechRevision == revision) return null
        claimedSpeechRevision = revision
        return noticeSpeech.takeIf { clock() <= speechDeadline }
    }
    fun reject(message: String, announce: Boolean = false) {
        voiceOnPending = false; notice = message; speechDeadline = clock() + 5_000
        publishNoticeSpeech(if (announce) "使えません。" else null)
    }
    fun beginNoticeSpeech(message: String, owner: Long, spoken: String = message,
        revision: Long = noticeSpeechRevision): Long? {
        if (owner != epoch || notice != message || revision != noticeSpeechRevision || clock() > speechDeadline) return null
        spokenNotice = spoken
        return ++noticeSpeechSerial
    }
    fun endNoticeSpeech(owner: Long) { if (owner == noticeSpeechSerial) spokenNotice = null }
    fun ask(now: Long, announce: Boolean = true) {
        voiceOnPending = false
        confirmUntil = now + 15_000
        speechDeadline = clock() + 5_000
        notice = "カメラをオンにして見ますか？「カメラをつけて」と話すか、オンを押してください。"
        publishNoticeSpeech(if (announce) "オンにしますか？" else null)
    }
    fun confirmation(text: String, now: Long): Boolean? {
        if (now > confirmUntil || confirmUntil == 0L) return null
        return when (liveCameraControlWords(text)) {
            "はい", "お願い", "お願いします", "オンにして" -> true
            "いいえ", "やめて", "オンにしないで" -> false
            else -> null
        }
    }
    fun acceptsControl(text: String, now: Long): Boolean {
        val command = liveCameraVoiceCommand(text)
        return command?.enabled != null || command != null && !enabled || confirmation(text, now) != null
    }
    fun offer(frame: ChatLiveCameraFrame, owner: Long) {
        if (!enabled || owner != epoch) return
        if (!buffer.offer(frame)) return
        if (!ready) {
            notice = "カメラをオンにしました。"
            if (voiceOnPending) { voiceOnPending = false; publishNoticeSpeech("オンです。") }
        }
        ready = true; error = null
    }
    fun fail(message: String?, owner: Long) {
        if (!enabled || owner != epoch) return
        error = message
        if (message != null) {
            ready = false; buffer.clear(); notice = message
            publishNoticeSpeech(if (voiceOnPending) "使えません。" else null)
            voiceOnPending = false
        }
    }
    fun frames(start: Long, end: Long): List<ChatLiveCameraFrame> {
        if (!enabled || !ready) return emptyList()
        val recent = buffer.snapshot(end)
        return recent.filter { it.elapsedRealtimeMs >= start }.ifEmpty { recent.takeLast(1) }
    }
    fun clearFrames(owner: Long) {
        if (owner != epoch) return
        buffer.clear(); ready = false
        voiceOnPending = false; publishNoticeSpeech(null)
        if (enabled && error == null) notice = "カメラを準備しています。"
    }
    fun close() {
        epoch++; enabled = false; ready = false; error = null; notice = null; publishNoticeSpeech(null)
        voiceOnPending = false
        noticeSpeechSerial++; spokenNotice = null; confirmUntil = 0; buffer.clear()
    }
}
