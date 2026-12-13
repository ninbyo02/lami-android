package io.github.ninbyo02.lami.infrared

import android.content.Context
import io.github.ninbyo02.remotest.RemoLocalClient
import io.github.ninbyo02.remotest.RemoSignal
import io.github.ninbyo02.remotest.RemoTransmitter
import java.io.IOException

/** Remo's local signal format accepts 30–80 kHz, independently of the phone's IR hardware. */
fun infraredTransmitCapabilities(snapshot: InfraredTransmitSnapshot, phone: PhoneIrCapabilities): PhoneIrCapabilities =
    if (snapshot.source == InfraredTransmitSource.PHONE) phone
    else if (snapshot.remoEndpoint == null) PhoneIrCapabilities(false, emptyList(), "Nature Remoの接続先が未設定です。設定で接続先を保存してください。")
    else PhoneIrCapabilities(true, listOf(30_000..80_000))

/** A playback copy only. Switching output never edits or repairs a registered waveform. */
fun prepareInfraredTransmitSignal(
    action: IrRemoteAction,
    phone: PhoneIrCapabilities,
    snapshot: InfraredTransmitSnapshot,
): RemoSignal {
    if (snapshot.source == InfraredTransmitSource.PHONE) return phonePlaybackSignal(action, phone)
    val capabilities = infraredTransmitCapabilities(snapshot, phone)
    if (!capabilities.hasEmitter) throw PhoneIrException(requireNotNull(capabilities.problem))
    // Preserve existing short-press and verified Sony nominal-40 kHz handling, including explicit
    // overrides. Unknown protocols keep their carrier; there is no nearest-carrier fallback.
    return try { phonePlaybackSignal(action, capabilities) }
        catch (error: PhoneIrException) { throw PhoneIrException(remoReason(error.message), error) }
}

/**
 * No retries, no phone fallback, and no background queue. The caller owns its shared operation lock.
 * The snapshot comparison runs again immediately before the selected transport is invoked.
 */
class InfraredTransmitRouter(
    private val loadSettings: () -> InfraredTransmitSettings,
    private val phoneCapabilities: () -> PhoneIrCapabilities,
    private val phoneTransmit: (RemoSignal) -> Unit,
    private val remoTransmit: (String, RemoSignal, Int) -> Unit = { endpoint, signal, additionalQuietUs ->
        RemoLocalClient(endpoint.removeSuffix("/messages")).send(signal, additionalQuietUs)
    },
    private val remoPrepare: (String, () -> Unit) -> Unit = { _, _ -> },
) {
    constructor(context: Context) : this(context, RemoTransmitter(context))

    private constructor(context: Context, remo: RemoTransmitter) : this(
        loadSettings = InfraredTransmitSettingsStore(context)::load,
        phoneCapabilities = PhoneInfraredSender(context)::capabilities,
        phoneTransmit = PhoneInfraredSender(context)::send,
        remoTransmit = remo::send,
        remoPrepare = remo::prepareForSend,
    )

    internal fun prepareRemo(endpoint: String, checkActive: () -> Unit) = remoPrepare(endpoint, checkActive)

    fun snapshot(): InfraredTransmitSnapshot = infraredTransmitSnapshot(loadSettings())

    fun capabilities(snapshot: InfraredTransmitSnapshot): PhoneIrCapabilities =
        infraredTransmitCapabilities(snapshot, if (snapshot.source == InfraredTransmitSource.PHONE)
            phoneCapabilities() else PhoneIrCapabilities(false, emptyList()))

    fun prepare(action: IrRemoteAction, snapshot: InfraredTransmitSnapshot): RemoSignal =
        prepareInfraredTransmitSignal(action, capabilities(snapshot), snapshot)

    fun send(signal: RemoSignal, snapshot: InfraredTransmitSnapshot) {
        requireCurrent(snapshot)
        // Validate even direct UI auxiliary sends; a prepared copy is not a bypass token.
        val prepared = prepare(IrRemoteAction("route-validation", "送信", signal, IrPlaybackMode.ORIGINAL), snapshot)
        requireCurrent(snapshot)
        when (snapshot.source) {
            InfraredTransmitSource.PHONE -> phoneTransmit(prepared)
            InfraredTransmitSource.NATURE_REMO -> {
                val endpoint = requireNotNull(snapshot.remoEndpoint)
                if (identifyToshibaAcState(prepared) != null) {
                    // Match the Remo framing used by the verified heating command. Only a
                    // complete canonical state qualifies: keep every mark and internal gap,
                    // then hold the final OFF as idle time outside the device's pulse buffer.
                    remoTransmit(endpoint, prepared.copy(data = prepared.data.dropLast(1)), prepared.data.last())
                } else {
                    remoTransmit(endpoint, prepared, 0)
                }
            }
        }
    }

    private fun requireCurrent(expected: InfraredTransmitSnapshot) {
        if (snapshot() != expected) throw IOException("赤外線の送信元・接続先が変わったため送信しませんでした。操作をやり直してください。")
    }
}

private fun remoReason(message: String?): String = message.orEmpty()
    .replace("スマホから直接", "Remoから").replace("このスマホ", "Remo").replace("スマホの", "Remoの")
