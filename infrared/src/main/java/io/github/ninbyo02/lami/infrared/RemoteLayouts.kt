package io.github.ninbyo02.lami.infrared

/** A physical handset model is explicit metadata, independent from the appliance's display name. */
enum class RemoteModel(
    val id: String,
    val manufacturer: String,
    val modelName: String,
    val category: String,
) {
    SONY_RMF_TX400J("sony-rmf-tx400j", "SONY", "RMF-TX400J", "テレビ"),
    PANASONIC_HK9488("panasonic-hk9488", "Panasonic", "HK9488", "照明"),
    TOSHIBA_RG10J5_B3H_BGJ("toshiba-rg10j5-b3h-bgj", "TOSHIBA", "RG10J5(B3H)/BGJ", "エアコン"),
}

/** No category/name/signal guess is used to assign a physical handset model. */
fun remoteModel(id: String?): RemoteModel? = RemoteModel.values().firstOrNull { it.id == id }

enum class RemoteLayoutRowKind { BUTTONS, DIRECTION_PAD, VOLUME_CHANNEL, BRIGHTNESS_ROCKER }

sealed class RemoteLayoutKey {
    data class Sony(
        val operation: SonyTvOperation,
        val label: String = operation.displayName,
    ) : RemoteLayoutKey()

    data class Panasonic(
        val operation: PanasonicLightingOperation,
        val label: String = operation.label,
    ) : RemoteLayoutKey()

    /** A phone-side voice control affordance; it deliberately carries no infrared operation. */
    object VoiceInput : RemoteLayoutKey()
}

/** Null cells reserve the physical gaps around the direction pad and volume/channel rockers. */
data class RemoteLayoutRow(
    val id: String,
    val keys: List<RemoteLayoutKey?>,
    val kind: RemoteLayoutRowKind = RemoteLayoutRowKind.BUTTONS,
)

data class RemoteLayout(
    val model: RemoteModel,
    val rows: List<RemoteLayoutRow>,
)

/**
 * Returns only an explicitly selected, implemented model layout. Unknown IDs keep the generic
 * operation view. This never registers buttons, changes signals, or emits infrared.
 */
fun remoteLayout(modelId: String?): RemoteLayout? = when (remoteModel(modelId)) {
    RemoteModel.SONY_RMF_TX400J -> SONY_RMF_TX400J_LAYOUT
    RemoteModel.PANASONIC_HK9488 -> PANASONIC_HK9488_LAYOUT
    // Stateful controls use ToshibaAcRemoteView rather than fixed-action layout slots.
    RemoteModel.TOSHIBA_RG10J5_B3H_BGJ -> null
    null -> null
}

/**
 * Resolves the physical controls to existing, strictly identified compatible signals. The
 * preferred full-on channel/carrier determines the entire handset; another channel or carrier
 * never fills a missing slot. Learned signals, even when named or shaped like a known command,
 * stay outside the bindings. The first matching action wins and every saved action is retained.
 * CHANNEL_CONFIRM is resolved for the separate setup area, never the seven daily layout slots.
 */
fun panasonicLightingLayoutBindings(device: IrRemoteDevice): Map<PanasonicLightingOperation, IrRemoteAction> {
    if (device.category != RemoteModel.PANASONIC_HK9488.category ||
        device.remoteModelId != RemoteModel.PANASONIC_HK9488.id) return emptyMap()
    val settings = preferredPanasonicLightingSettings(device.actions) ?: return emptyMap()
    val bindings = LinkedHashMap<PanasonicLightingOperation, IrRemoteAction>()
    device.actions.forEach { action ->
        if (action.signalSource != IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE ||
            (action.transmitFrequencyKhz ?: action.signal.freq) != settings.frequencyKhz) return@forEach
        val preset = identifyPanasonicLightingPreset(action.signal) ?: return@forEach
        if (preset.channel == settings.channel && preset.operation !in bindings) {
            bindings[preset.operation] = action
        }
    }
    return bindings.toMap()
}

/** HK9488 front photograph supplied by the user; the covered setup button is a separate control. */
private val PANASONIC_HK9488_LAYOUT = RemoteLayout(
    model = RemoteModel.PANASONIC_HK9488,
    rows = listOf(
        row("lighting-power", lightingKey(PanasonicLightingOperation.PREFERRED_ON, "点灯\n普段"),
            lightingKey(PanasonicLightingOperation.OFF)),
        RemoteLayoutRow("lighting-brighter", listOf(null,
            lightingKey(PanasonicLightingOperation.BRIGHTER, "明るい\n▲")), RemoteLayoutRowKind.BRIGHTNESS_ROCKER),
        RemoteLayoutRow("lighting-dimmer", listOf(null,
            lightingKey(PanasonicLightingOperation.DIMMER, "▼\n暗い")), RemoteLayoutRowKind.BRIGHTNESS_ROCKER),
        row("lighting-daily", lightingKey(PanasonicLightingOperation.FULL_ON),
            lightingKey(PanasonicLightingOperation.NIGHT_LIGHT),
            lightingKey(PanasonicLightingOperation.SLEEP_30, "おやすみ30")),
    ),
)

/**
 * RMF-TX400J placement, following the user's front photograph and Sony's X9000F manual pp. 9-10.
 * https://www.sony.com/electronics/support/res/manuals/4734/0f20148ea1aca3fbcc57eb5be7e8a2ea/47346630M.pdf
 * Short labels are visual only: binding and accessibility use the typed operation, never text.
 */
private val SONY_RMF_TX400J_LAYOUT = RemoteLayout(
    model = RemoteModel.SONY_RMF_TX400J,
    rows = listOf(
        row("power", key(SonyTvOperation.INPUT, "入力\n切換"), key(SonyTvOperation.POWER)),
        row("apps-1", key(SonyTvOperation.HULU, "hulu"), key(SonyTvOperation.NETFLIX)),
        row("apps-2", key(SonyTvOperation.U_NEXT), key(SonyTvOperation.ABEMA)),
        row("apps-3", key(SonyTvOperation.YOUTUBE), key(SonyTvOperation.APPS)),
        row("broadcast", key(SonyTvOperation.TERRESTRIAL_DIGITAL), key(SonyTvOperation.BS_CS, "BS/CS"), key(SonyTvOperation.TEN_KEY)),
        row("numbers-1", key(SonyTvOperation.NUMBER_1), key(SonyTvOperation.NUMBER_2), key(SonyTvOperation.NUMBER_3)),
        row("numbers-2", key(SonyTvOperation.NUMBER_4), key(SonyTvOperation.NUMBER_5), key(SonyTvOperation.NUMBER_6)),
        row("numbers-3", key(SonyTvOperation.NUMBER_7), key(SonyTvOperation.NUMBER_8), key(SonyTvOperation.NUMBER_9)),
        row("numbers-4", key(SonyTvOperation.NUMBER_10), key(SonyTvOperation.NUMBER_11), key(SonyTvOperation.NUMBER_12)),
        row("colors", key(SonyTvOperation.BLUE), key(SonyTvOperation.RED), key(SonyTvOperation.GREEN), key(SonyTvOperation.YELLOW)),
        row("voice-data", key(SonyTvOperation.RECORDER_HOME, "レコーダー\nホーム"), RemoteLayoutKey.VoiceInput, key(SonyTvOperation.DATA, "d")),
        row("guide-menu", key(SonyTvOperation.GUIDE), key(SonyTvOperation.CURRENT_MENU, "視聴中\nメニュー")),
        RemoteLayoutRow("direction-up", listOf(null, key(SonyTvOperation.UP, "▲"), null), RemoteLayoutRowKind.DIRECTION_PAD),
        RemoteLayoutRow("direction-center", listOf(key(SonyTvOperation.LEFT, "◀"), key(SonyTvOperation.CONFIRM), key(SonyTvOperation.RIGHT, "▶")), RemoteLayoutRowKind.DIRECTION_PAD),
        RemoteLayoutRow("direction-down", listOf(null, key(SonyTvOperation.DOWN, "▼"), null), RemoteLayoutRowKind.DIRECTION_PAD),
        row("back-home", key(SonyTvOperation.BACK), key(SonyTvOperation.HOME)),
        row("television", key(SonyTvOperation.TV)),
        RemoteLayoutRow("volume-channel-up", listOf(key(SonyTvOperation.VOLUME_UP, "+"), null, key(SonyTvOperation.CHANNEL_UP, "+")), RemoteLayoutRowKind.VOLUME_CHANNEL),
        RemoteLayoutRow("volume-channel-center", listOf(null, key(SonyTvOperation.MUTE), null), RemoteLayoutRowKind.VOLUME_CHANNEL),
        RemoteLayoutRow("volume-channel-down", listOf(key(SonyTvOperation.VOLUME_DOWN, "−"), null, key(SonyTvOperation.CHANNEL_DOWN, "−")), RemoteLayoutRowKind.VOLUME_CHANNEL),
        row("audio-display", key(SonyTvOperation.AUDIO, "音声\n切換"), key(SonyTvOperation.SUBTITLES), key(SonyTvOperation.DISPLAY, "画面\n表示")),
        row("transport-1", key(SonyTvOperation.REWIND, "◀◀"), key(SonyTvOperation.PLAY, "▶"), key(SonyTvOperation.FAST_FORWARD, "▶▶")),
        row("transport-2", key(SonyTvOperation.PREVIOUS, "前"), key(SonyTvOperation.PAUSE, "一時停止"), key(SonyTvOperation.NEXT, "次")),
        row("transport-3", key(SonyTvOperation.HELP), key(SonyTvOperation.STOP, "■"), key(SonyTvOperation.RECORDINGS, "録画\nリスト")),
    ),
)

private fun key(operation: SonyTvOperation, label: String = operation.displayName) =
    RemoteLayoutKey.Sony(operation, label)

private fun lightingKey(operation: PanasonicLightingOperation, label: String = operation.label) =
    RemoteLayoutKey.Panasonic(operation, label)

private fun row(id: String, vararg keys: RemoteLayoutKey?) = RemoteLayoutRow(id, keys.toList())
