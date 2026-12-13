package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.infrared.RemoteControlDeviceInfo
import java.text.Normalizer

/** Expand only a complete, typed AC correction against one explicit, recently interrupted request. */
internal fun resolveLiveConversationCorrection(
    transcript: String,
    previousRequest: String?,
    devices: List<RemoteControlDeviceInfo>,
): String {
    if (previousRequest == null || transcript.any { it.isISOControl() || it in "\"'「」『』`?？" }) return transcript
    fun phrase(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .replace("°C", "度").replace("°c", "度").replace(Regex("\\s+"), "").trimEnd('。', '.', '!', '！')
    val current = phrase(transcript).replaceFirst(LIVE_SPEECH_CORRECTION, "").trimStart('、', ',')
    // A newly named target takes precedence. Its complete request still goes through the normal router.
    if (devices.any { current.startsWith(phrase(it.name)) || current.startsWith(phrase(it.category)) }) return current
    val old = phrase(previousRequest)
    val candidates = devices.filter { it.category == "エアコン" }.mapNotNull { device ->
        val name = listOf(phrase(device.name), "エアコン").filter { it.isNotEmpty() && old.startsWith(it) }
            .maxByOrNull(String::length) ?: return@mapNotNull null
        val body = old.drop(name.length).trimStart('、', ',').removePrefix("の").removePrefix("を").removePrefix("は")
        val command = parseNaturalAcCommand(body) ?: return@mapNotNull null
        device to command
    }
    val (device, before) = candidates.singleOrNull() ?: return transcript
    val after = parseNaturalAcCommand(current) ?: return transcript
    fun NaturalAcCommand.absolute() = reply == null && fixedButton == null && (mode != null || settings != null) &&
        (settings?.temperatureStepHalfDegrees ?: 0) == 0 && (settings?.fanStep ?: 0) == 0
    if (!before.absolute() || !after.absolute()) return transcript
    val mode = after.mode ?: before.mode
    val temperature = after.settings?.temperatureC ?: before.settings?.temperatureC
    val fan = after.settings?.fan ?: before.settings?.fan
    val fields = listOfNotNull(mode?.label, temperature?.let { "${it}度" }, fan?.let { "風量${it.label}" })
    if (fields.isEmpty()) return transcript
    val ending = if (after.settings?.start == true || before.settings?.start == true) "で運転して" else "にして"
    return device.name + "を" + fields.joinToString("、") + ending
}

/** An unresolved appliance fragment must get an app-authored clarification, never a claimed model receipt. */
internal fun unresolvedLiveAcCorrectionReply(
    transcript: String,
    previousRequest: String?,
    resolved: String,
    devices: List<RemoteControlDeviceInfo>,
): String? {
    if (previousRequest == null || resolved != transcript || transcript.any { it in "\"'「」『』`?？" }) return null
    val previous = Normalizer.normalize(previousRequest, Normalizer.Form.NFKC).replace(Regex("\\s+"), "")
    if (devices.none { it.category == "エアコン" &&
            (previous.startsWith(Normalizer.normalize(it.name, Normalizer.Form.NFKC).replace(Regex("\\s+"), "")) ||
                previous.startsWith("エアコン")) }) return null
    val body = Normalizer.normalize(transcript, Normalizer.Form.NFKC).trim()
        .replaceFirst(LIVE_SPEECH_CORRECTION, "").trimStart(' ', '、', ',')
    if (!AC_CORRECTION_FRAGMENT.containsMatchIn(body) &&
        parseNaturalAcCommand(body.trimEnd('。', '.', '!', '！')) == null) return null
    val exampleName = devices.first { it.category == "エアコン" }.name
    return "訂正する機器名と設定を一文で指定してください。「${exampleName}を暖房25度にして」のように言えます。この訂正はまだ送信していません。"
}

private val AC_CORRECTION_FRAGMENT = Regex("^(?:温度|設定温度|風量|風の強さ|冷房|暖房|除湿|送風|[0-9一二三四五六七八九十]+(?:\\.[0-9]+)?(?:度|°C|℃))")
