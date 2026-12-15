package io.github.ninbyo02.lami.ui.screens.home

/** Only known transient failures get two retries. A camera toggle cannot reset this budget. */
internal class LiveSpeechRecovery {
    private var failures = 0
    fun nextDelay(failure: ChatLiveSpeechResult.Failed): Long? {
        if (!failure.retryable) return null
        val delay = when (failures++) {
            0 -> 300L
            1 -> 900L
            else -> return null
        }
        return maxOf(delay, failure.minimumRetryDelayMs)
    }
    fun recovered() { failures = 0 }
}
