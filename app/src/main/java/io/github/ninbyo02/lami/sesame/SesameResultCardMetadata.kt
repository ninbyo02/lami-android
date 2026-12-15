package io.github.ninbyo02.lami.sesame

import io.github.ninbyo02.lami.db.entity.Message

private const val SESAME_RESULT_SOURCE_PREFIX = "lami_sesame_result_v1:"

internal data class SesameResultCardMetadata(
    val outcome: SesameOperationOutcome,
    val registrationRevision: String?,
) {
    // The message body already contains the observation. The revision only binds status refresh.
    fun encode(): String = SESAME_RESULT_SOURCE_PREFIX + outcome.name + ":" + registrationRevision.orEmpty()
}

internal fun SesameOperationResult.cardMetadata(): SesameResultCardMetadata =
    SesameResultCardMetadata(displayOutcome, registration?.revision)

internal fun Message.sesameResultCardMetadata(): SesameResultCardMetadata? {
    if (isSendbyMe) return null
    val source = localSourceSummary?.takeIf {
        it.startsWith(SESAME_RESULT_SOURCE_PREFIX) && it.length <= 128
    } ?: return null
    val fields = source.removePrefix(SESAME_RESULT_SOURCE_PREFIX).split(':', limit = 2)
    val revision = fields.getOrNull(1) ?: return null
    val outcome = SesameOperationOutcome.entries.firstOrNull { it.name == fields[0] } ?: return null
    return SesameResultCardMetadata(outcome, revision.ifEmpty { null })
}
