package io.github.ninbyo02.lami.sesame

import io.github.ninbyo02.lami.laya.*

/** Only an already validated Sesame entry (grammar, scoped continuation, or validated proposal)
 * is mapped here. Never use this function to interpret raw/model text as permission.
 */
internal fun sesameDeviceProposal(
    raw: String, request: SesameChatRequest, targetName: String?, registration: SesameRegistration?,
): LayaDeviceProposal? {
    val target = registration ?: return null
    if (raw.isBlank() || raw.length > 300 || target.idInvalid() || targetName != null && targetName != target.name) return null
    val capability = when (request) {
        SesameChatRequest.STATUS -> LayaDeviceCapability.SESAME_STATUS
        SesameChatRequest.LOCK -> LayaDeviceCapability.SESAME_LOCK
        SesameChatRequest.UNLOCK -> LayaDeviceCapability.SESAME_UNLOCK
        SesameChatRequest.OPEN -> return null
    }
    return LayaDeviceProposal(raw, capability, LayaDeviceTarget(LayaDeviceKind.SESAME, target.deviceId, target.revision))
}

private fun SesameRegistration.idInvalid() = deviceId.isBlank() || revision.isBlank() || name.isBlank()
