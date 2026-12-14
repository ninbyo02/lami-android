package io.github.ninbyo02.lami.ui.screens.home

internal enum class LiveFollowUpRecognitionOutcome(val label: String) {
    RECOVERED("分離した声の再認識で聞き取れました"),
    TRANSCRIPT_MISSED("文字起こしで見送りました"),
    SPEAKER_MISSED("話者判定で見送りました"),
    RETRY_UNAVAILABLE("分離した声の再認識を利用できませんでした"),
}

internal data class LiveFollowUpRecognitionEvent(
    val outcome: LiveFollowUpRecognitionOutcome,
    val retried: Boolean,
)

internal data class LiveFollowUpRecognitionStats(
    val retries: Int = 0,
    val recovered: Int = 0,
    val transcriptMisses: Int = 0,
    val speakerMisses: Int = 0,
    val unavailable: Int = 0,
    val last: LiveFollowUpRecognitionOutcome? = null,
) {
    fun record(event: LiveFollowUpRecognitionEvent): LiveFollowUpRecognitionStats {
        val update = copy(retries = retries + if (event.retried) 1 else 0, last = event.outcome)
        return when (event.outcome) {
            LiveFollowUpRecognitionOutcome.RECOVERED -> update.copy(recovered = recovered + 1)
            LiveFollowUpRecognitionOutcome.TRANSCRIPT_MISSED -> update.copy(transcriptMisses = transcriptMisses + 1)
            LiveFollowUpRecognitionOutcome.SPEAKER_MISSED -> update.copy(speakerMisses = speakerMisses + 1)
            LiveFollowUpRecognitionOutcome.RETRY_UNAVAILABLE -> update.copy(unavailable = unavailable + 1)
        }
    }
}
