package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.infrared.PanasonicLightingOperation
import io.github.ninbyo02.lami.infrared.RemoteControlActionInfo
import io.github.ninbyo02.lami.infrared.RemoteControlDeviceInfo
import io.github.ninbyo02.lami.infrared.RemoteControlSemanticKind
import io.github.ninbyo02.lami.infrared.SonyTvOperation
import io.github.ninbyo02.lami.infrared.ToshibaAcFan
import io.github.ninbyo02.lami.infrared.ToshibaAcMode
import io.github.ninbyo02.lami.infrared.ToshibaAcState
import io.github.ninbyo02.lami.infrared.knownRemoteButtonLabel
import io.github.ninbyo02.lami.infrared.correctLightingCommandHomophones
import java.text.Normalizer
import java.util.Locale

internal enum class RemoteTvPowerRequest { ON, OFF, TOGGLE }

internal fun RemoteTvPowerRequest.confirmationMessage(): String {
    val instruction = when (this) {
        RemoteTvPowerRequest.OFF -> "テレビがついている場合だけ、電源を切り替えてください。"
        RemoteTvPowerRequest.ON -> "テレビが消えている場合だけ、電源を切り替えてください。"
        RemoteTvPowerRequest.TOGGLE -> "電源ボタンの信号を1回送ります。"
    }
    return "現在の電源状態は確認できません。\n$instruction"
}

internal fun remoteTvPowerRequest(command: String, device: RemoteControlDeviceInfo): RemoteTvPowerRequest? {
    if (device.category != "テレビ") return null
    val phrase = remoteTvRequestPhrase(command, listOf(device))?.replace(POLITE_ENDING, "") ?: return null
    val body = addressedOperationClause(phrase, device) ?: return null
    return remoteTvPowerRequestForBody(body)
}

internal fun remoteTvPowerRequestForBody(body: String): RemoteTvPowerRequest? = when {
    TV_POWER_ON.matches(body) -> RemoteTvPowerRequest.ON
    TV_POWER_OFF.matches(body) -> RemoteTvPowerRequest.OFF
    TV_POWER_BUTTON.matches(body) -> RemoteTvPowerRequest.TOGGLE
    else -> null
}

internal fun isVerifiedRemoteTvPowerAction(device: RemoteControlDeviceInfo, action: RemoteControlActionInfo): Boolean =
    device.category == "テレビ" && action.canSend && action.deviceRevision == device.revision &&
        hasRemoteTvPowerSemantic(action)

internal fun hasRemoteTvPowerSemantic(action: RemoteControlActionInfo): Boolean =
    action.semantic.kind == RemoteControlSemanticKind.TOGGLE && action.semantic.label == SonyTvOperation.POWER.displayName

internal fun remoteTvRequestPhrase(command: String, devices: List<RemoteControlDeviceInfo>): String? {
    if (command.any(Char::isISOControl)) return null
    return stripRemoteControlAddress(normalizeOperation(command).trimEnd('。', '!', '！'), devices)
        .replaceFirst(IMMEDIATE_APPLIANCE_PREFIX, "").replace(APPLIANCE_POLITE_REQUEST, "")
        .takeUnless { phrase -> phrase.any { it in "\"'「」『』“”`?？" } }
}

internal fun remoteTvAddressedBody(remainder: String): String {
    val body = remainder.trimStart('、', ',')
    return if (body.firstOrNull() in listOf('の', 'を', 'は', 'で')) body.drop(1) else body
}

/** Checks the latest user request using the full, freshly read catalog. Model text is not input. */
internal fun remoteControlOperationMatchesRequest(
    command: String,
    device: RemoteControlDeviceInfo,
    action: RemoteControlActionInfo?,
    state: ToshibaAcState?,
): Boolean {
    val phrase = if (device.category == "テレビ") {
        remoteTvRequestPhrase(command, listOf(device)) ?: return false
    } else {
        if (command.any { it.isISOControl() || it in "\"'「」『』“”`?？" }) return false
        val corrected = if (device.category == "照明") correctLightingCommandHomophones(command, listOf(device.name)) else command
        val addressed = stripRemoteControlAddress(normalizeOperation(corrected).trimEnd('。', '!', '！'), listOf(device))
        if (device.category == "エアコン") addressed.replaceFirst(IMMEDIATE_APPLIANCE_PREFIX, "") else addressed
    }
    val request = phrase.replace(POLITE_ENDING, "")
    val body = addressedOperationClause(request, device) ?: request
    val acRequest = if (device.category == "エアコン") parseNaturalAcCommand(body) else null
    // A modeled OFF state includes other settings. Stop via the typed stop path or a verified stop button.
    if (state != null) return state.power && acRequest?.matchesState(state) == true
    if (action == null) return false
    if (device.category == "テレビ" && hasRemoteTvPowerSemantic(action)) {
        val power = remoteTvPowerRequestForBody(body)
        if (power == RemoteTvPowerRequest.ON || power == RemoteTvPowerRequest.OFF) return false
    }

    val actions = device.actions.filter {
        it.deviceRevision == device.revision && it.semantic.kind != RemoteControlSemanticKind.CONFIGURATION
    }
    val explicitName = EXPLICIT_BUTTON.matchEntire(body)?.groupValues?.get(1)
    val explicitlyNamed = actions.filter { action ->
        val name = normalizeOperation(action.name)
        name.isNotEmpty() && body in listOf(name, "${name}を押して", "${name}ボタンを押して", "${name}を送って")
    }
    if (explicitlyNamed.size > 1) return false
    val namedAction = explicitlyNamed.singleOrNull()
    if (acRequest != null) {
        val matches = actions.filter {
            val exactPress = explicitName != null && it.id == namedAction?.id
            it.semantic.acState?.let { state -> acRequest.matchesState(state, complete = !exactPress) }
                ?: (exactPress && it.semantic.kind == RemoteControlSemanticKind.UNKNOWN)
        }
        return (matches.singleOrNull() ?: namedAction?.takeIf { it in matches })?.id == action.id
    }

    val category = device.category
    val requested = remoteRequestedButtonLabel(category, body) ?: explicitName?.let { remoteRequestedButtonLabel(category, it) }
    if (requested == null) return namedAction?.id == action.id

    // The Sony power and mute signals toggle. A request for an absolute state does not authorize them.
    if (category == "テレビ" && requested in TV_TOGGLE_LABELS && (explicitName ?: body) !in TV_TOGGLE_BUTTONS) {
        return namedAction?.id == action.id && action.semantic.kind == RemoteControlSemanticKind.UNKNOWN
    }
    val preferred = actions.filter { catalogButtonLabel(category, it) == requested }
    val matching = if (preferred.isEmpty() && category == "照明" && body in GENERIC_LIGHT_ON) {
        actions.filter { catalogButtonLabel(category, it) == PanasonicLightingOperation.FULL_ON.label }
    } else preferred
    if (matching.isNotEmpty()) {
        val sendable = matching.filter { it.canSend }
        return (sendable.singleOrNull() ?: namedAction?.takeIf { it in sendable })?.id == action.id
    }

    // A legacy learned button may only stand for its exact registered label. Permission policy
    // requires confirmation for an unrecognized waveform, even with a daily device grant.
    val learned = actions.filter {
        it.semantic.kind == RemoteControlSemanticKind.UNKNOWN &&
            (it.id == namedAction?.id || normalizeOperation(it.name) == normalizeOperation(requested))
    }
    return learned.singleOrNull()?.id == action.id
}

private fun NaturalAcCommand.matchesState(state: ToshibaAcState, complete: Boolean = true): Boolean {
    if (reply != null || fixedButton != null) return false
    if (mode == null && settings == null) return !state.power
    if (!state.power || ((mode != null || complete) && mode != state.mode)) return false
    val fan = if (mode == ToshibaAcMode.AUTO || mode == ToshibaAcMode.DRY) {
        settings?.fan ?: ToshibaAcFan.AUTO
    } else settings?.fan
    if ((fan != null || complete) && fan != state.fan) return false
    val temperature = settings?.temperatureC
    if (state.mode == ToshibaAcMode.FAN) return temperature == null
    return (temperature == null && !complete) || temperature == state.temperatureC
}

private fun addressedOperationClause(phrase: String, device: RemoteControlDeviceInfo): String? {
    val names = listOf(normalizeOperation(device.name)) + when (device.category) {
        "テレビ" -> REMOTE_TV_TARGET_NAMES
        "照明" -> listOf("照明", "ライト", "電気")
        else -> listOf(normalizeOperation(device.category))
    }
    val target = names.filter { it.isNotEmpty() && phrase.startsWith(it) && phrase.length > it.length }
        .maxByOrNull(String::length) ?: return null
    val remainder = phrase.drop(target.length)
    return if (device.category == "テレビ") remoteTvAddressedBody(remainder)
    else remainder.trimStart('、', ',').removePrefix("の").removePrefix("を")
}

private fun catalogButtonLabel(category: String, action: RemoteControlActionInfo): String? {
    val label = action.semantic.label?.substringBefore(" / CH") ?: return null
    return remoteRequestedButtonLabel(category, normalizeOperation(label)) ?: label
}

internal fun remoteRequestedButtonLabel(category: String, phrase: String): String? = when (category) {
    "照明" -> when (phrase) {
        in GENERIC_LIGHT_ON, "点灯にして", "普段にして", "普段の明るさで点灯して" -> PanasonicLightingOperation.PREFERRED_ON.label
        "全灯して" -> PanasonicLightingOperation.FULL_ON.label
        "消灯にして", "offにして", "停止して", "止めて" -> PanasonicLightingOperation.OFF.label
        else -> knownRemoteButtonLabel(category, phrase)
    }
    "テレビ" -> remoteTvButtonLabel(phrase)
    "扇風機", "オーディオ" -> BASIC_BUTTONS[phrase]
    else -> null
}

internal fun remoteTvButtonLabel(body: String): String? = when (body) {
    "番組表を表示して" -> SonyTvOperation.GUIDE.displayName
    "ホームにして", "ホーム画面にして" -> SonyTvOperation.HOME.displayName
    "地上波にして", "地デジに切り替えて", "地上波に切り替えて", "地上デジタルに切り替えて" ->
        SonyTvOperation.TERRESTRIAL_DIGITAL.displayName
    else -> knownRemoteButtonLabel("テレビ", body)
}

private fun normalizeOperation(value: String): String =
    Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        .replace(Regex("\\s+"), "").replace("−", "-").replace("°c", "℃")

internal val REMOTE_TV_TARGET_NAMES = listOf("テレビ", "tv", "ブラビア", "bravia")
internal val IMMEDIATE_APPLIANCE_PREFIX = Regex("^(?:そろそろ|じゃあ|それじゃ|ねえ|ちょっと|すみません)[、,]?")
internal val APPLIANCE_POLITE_REQUEST = Regex("(?<=て)(?:くれる|くれますか|くれませんか|もらえる|もらえますか|もらえませんか|いただける|いただけますか)(?:かな)?[?？]?$")
private val POLITE_ENDING = Regex("(?:ください|下さい|お願いします|お願い)$")
private val EXPLICIT_BUTTON = Regex("(.+?)(?:ボタンを押して|を押して|を送って)")
private const val TV_POWER_PREFIX = "(?:電源(?:を|は)?)?"
private const val TV_POWER_STATE_END = "(?:(?:に)?して(?:おいて)?|にしといて|に設定して)?"
private val TV_POWER_ON = Regex("$TV_POWER_PREFIX(?:(?:オン|on)$TV_POWER_STATE_END|(?:入れて|つけて|付けて|点けて)(?:おいて)?)")
private val TV_POWER_OFF = Regex("$TV_POWER_PREFIX(?:(?:オフ|off)$TV_POWER_STATE_END|(?:消して|切って|落として)(?:おいて)?)")
private val TV_POWER_BUTTON = Regex("(?:電源(?:ボタン)?を?(?:押して|送って)|電源を?切り替えて)")
private val TV_TOGGLE_LABELS = setOf(SonyTvOperation.POWER.displayName, SonyTvOperation.MUTE.displayName, SonyTvOperation.BS_CS.displayName)
private val TV_TOGGLE_BUTTONS = setOf("電源", "電源ボタン", "消音", "ミュート", normalizeOperation(SonyTvOperation.BS_CS.displayName), "bs・cs切替")
private val GENERIC_LIGHT_ON = setOf("つけて", "付けて", "点けて", "入れて", "電源を入れて", "オンにして", "onにして")
private val BASIC_BUTTONS = mapOf(
    "再生して" to "再生", "停止して" to "停止", "止めて" to "停止",
    "音量を上げて" to "音量アップ", "音量を下げて" to "音量ダウン",
    "風量を上げて" to "風量アップ", "風量を下げて" to "風量ダウン",
)
