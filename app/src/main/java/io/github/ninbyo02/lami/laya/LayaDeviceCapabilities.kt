package io.github.ninbyo02.lami.laya

/** Language evidence and an immutable binding to a specific registered target, never approval. */
internal enum class LayaDeviceKind { PHONE, PC, SESAME }
internal enum class LayaDeviceRisk { LOCAL_REVERSIBLE, NETWORK_WAKE, READ_ONLY, PHYSICAL_SECURITY }

internal enum class LayaDeviceCapability(
    val id: String,
    val kind: LayaDeviceKind,
    val risk: LayaDeviceRisk,
    val provider: String,
) {
    PHONE_LED_ON("device.phone.led.on", LayaDeviceKind.PHONE, LayaDeviceRisk.LOCAL_REVERSIBLE, "android.camera.torch"),
    PHONE_LED_OFF("device.phone.led.off", LayaDeviceKind.PHONE, LayaDeviceRisk.LOCAL_REVERSIBLE, "android.camera.torch"),
    PC_WAKE("device.pc.wake", LayaDeviceKind.PC, LayaDeviceRisk.NETWORK_WAKE, "local.wol"),
    SESAME_STATUS("device.sesame.status", LayaDeviceKind.SESAME, LayaDeviceRisk.READ_ONLY, "sesame.existing"),
    SESAME_LOCK("device.sesame.lock", LayaDeviceKind.SESAME, LayaDeviceRisk.PHYSICAL_SECURITY, "sesame.existing"),
    SESAME_UNLOCK("device.sesame.unlock", LayaDeviceKind.SESAME, LayaDeviceRisk.PHYSICAL_SECURITY, "sesame.existing"),
}

internal data class LayaDeviceTarget(
    val kind: LayaDeviceKind,
    val id: String,
    val revision: String,
)

internal data class LayaDeviceProposal(
    val raw: String,
    val capability: LayaDeviceCapability,
    val target: LayaDeviceTarget,
) {
    init {
        require(raw.isNotBlank() && raw.length <= 300)
        require(target.kind == capability.kind && target.id.isNotBlank() && target.revision.isNotBlank())
    }
}

/** Exact target/action/current utterance comparison. Downstream adapter still owns authorization. */
internal object LayaDeviceGate {
    fun matches(expected: LayaDeviceProposal, current: LayaDeviceProposal?, isCurrent: () -> Boolean): Boolean =
        isCurrent() && expected == current

    /** Physical lock writes can never be dispatched through a generic/local direct executor. */
    fun allowsDirect(expected: LayaDeviceProposal, current: LayaDeviceProposal?, isCurrent: () -> Boolean): Boolean =
        expected.capability.kind != LayaDeviceKind.SESAME && matches(expected, current, isCurrent)
}
