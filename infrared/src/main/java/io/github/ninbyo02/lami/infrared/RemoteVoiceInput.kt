package io.github.ninbyo02.lami.infrared

/** The LAMI app supplies its conversation recognizer to the shared remote screen. */
interface RemoteVoiceInput {
    fun listen(hints: List<String>, onStatus: (String) -> Unit, onResult: (RemoteSpeechResult) -> Unit): AutoCloseable

    fun resolve(
        text: String,
        target: RemoteControlDeviceInfo,
        devices: List<RemoteControlDeviceInfo>,
    ): RemoteVoicePlan?
}

sealed interface RemoteSpeechResult {
    data class Transcript(val text: String) : RemoteSpeechResult
    data class Failed(val message: String) : RemoteSpeechResult
}

sealed interface RemoteVoicePlan {
    data class Send(
        val description: String,
        val notice: String? = null,
        val execute: (RemoteControlApi, String) -> RemoteControlResult,
    ) : RemoteVoicePlan

    data class Reply(val message: String) : RemoteVoicePlan
}
