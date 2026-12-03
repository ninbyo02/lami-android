package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.runtime.staticCompositionLocalOf
import io.github.ninbyo02.lami.infrared.RemoteControlApi
import io.github.ninbyo02.lami.infrared.InfraredTransmitSnapshot
import io.github.ninbyo02.lami.laya.LayaDecision
import io.github.ninbyo02.lami.laya.LayaTrialMode

/** Optional Home boundary for isolated UI verification; production uses the ordinary factories. */
internal data class RemoteControlHomeBindings(
    val apiFactory: (() -> Boolean) -> RemoteControlApi,
    val newModel: () -> RemoteControlChatModel,
    val onNormalChat: ((String) -> Unit)? = null,
    val layaTrial: LayaHomeTrialBindings? = null,
    val scheduledLightingOff: ScheduledLightingOff? = null,
    val playRemoteResult: ((String) -> Unit)? = null,
    val lightingPercentStore: LightingPercentStore? = null,
    val lightingLuxMeterFactory: (() -> LightingLuxMeter)? = null,
    val roomTemperature: (suspend () -> RoomTemperatureReply)? = null,
    val roomHumidity: (suspend () -> RoomSensorReply)? = null,
    val currentLocation: (suspend () -> CurrentLocationReply)? = null,
    val gpsLocation: (suspend () -> CurrentLocationReply)? = null,
    val chatTimers: ChatTimers? = null,
)

internal val LocalRemoteControlHomeBindings = staticCompositionLocalOf<RemoteControlHomeBindings?> { null }


internal data class LayaHomeTrialBindings(
    val mode: LayaTrialMode,
    val classify: suspend (String) -> LayaDecision?,
    val transmitSnapshot: () -> InfraredTransmitSnapshot,
)
