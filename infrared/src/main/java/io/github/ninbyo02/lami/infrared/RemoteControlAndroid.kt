package io.github.ninbyo02.lami.infrared

import android.content.Context

/**
 * The app-private Android adapter for the common API. Constructing or listing through this API
 * never transmits. Call mutations on a worker and bind [isActive] to the initiating user session.
 * No learned waveform or TV credential is exposed through the catalog.
 */
fun createAndroidRemoteControlApi(
    context: Context,
    isActive: () -> Boolean,
): RemoteControlApi {
    val app = context.applicationContext ?: context
    val devices = InfraredRemoteStore(app.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE))
    val sender = PhoneInfraredSender(app)
    val router = InfraredTransmitRouter(app)
    val states = ToshibaAcStateStore(app)
    val auxiliary = ToshibaAcAuxStateStore(app)
    return RemoteControlApi(RemoteControlPorts(
        loadDevices = devices::load,
        capabilities = sender::capabilities,
        transmit = sender::send,
        loadAcState = states::get,
        saveAcState = states::save,
        loadAcAuxState = auxiliary::get,
        saveAcAuxState = auxiliary::save,
        isRequestValid = isActive,
        transmitSnapshot = router::snapshot,
        transmitRouted = { snapshot, signal -> router.send(signal, snapshot) },
        cloudAc = androidNatureCloudAcProvider(app),
        prepareRemo = router::prepareRemo,
    ))
}

internal fun androidNatureCloudAcProvider(context: Context): (String) -> RemoteControlCloudAc? {
    val store = NatureCloudAcStopStore(context)
    val client by lazy { NatureCloudAcStopClient() }
    return { id ->
        val compatibleIr = store.prefersCompatibleIr(id)
        store.load(id)?.let { binding ->
            RemoteControlCloudAc(
                binding.revision,
                prepareState = { state ->
                    if (state.power) client.prepareState(binding.token, binding.applianceId, state)
                    else client.prepareStop(binding.token, binding.applianceId)
                },
                prepareFixedButton = { button -> client.prepareFixedButton(binding.token, binding.applianceId, button) },
                compatibleStateIr = compatibleIr,
            )
        }
    }
}
