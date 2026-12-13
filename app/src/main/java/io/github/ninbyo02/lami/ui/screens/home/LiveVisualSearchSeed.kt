package io.github.ninbyo02.lami.ui.screens.home

/** Values only: no browser, pending coroutine, tool permission or claimed appliance state. */
internal data class LiveVisualSearchSeed(
    val question: String,
    val conditions: List<LiveSearchCondition> = initialLiveSearchConditions(question),
    val removedConditions: Set<LiveSearchConditionKind> = emptySet(),
    val observation: LiveVisualSearchObservation? = null,
    val followUp: String? = null,
    val textSubject: String? = null,
    val previousTopic: String? = null,
) {
    val usesImage: Boolean get() = textSubject == null
}
