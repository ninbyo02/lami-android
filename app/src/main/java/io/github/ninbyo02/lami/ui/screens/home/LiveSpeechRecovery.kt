package io.github.ninbyo02.lami.ui.screens.home

/** Only known transient failures get two retries. A camera toggle cannot reset this budget. */
internal class LiveSpeechRecovery {
    private var failures = 0
    fun nextDelay(failure: ChatLiveSpeechResult.Failed): Long? {
        if (!failure.retryable) return null
        return when (failures++) { 0 -> 300L; 1 -> 900L; else -> null }
    }
    fun recovered() { failures = 0 }
}
