package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.util.Log
import io.github.ninbyo02.lami.infrared.InfraredTransmitSettingsStore
import io.github.ninbyo02.lami.infrared.RemoteControlDeviceInfo
import io.github.ninbyo02.lami.infrared.correctLightingCommandHomophones
import io.github.ninbyo02.lami.infrared.infraredTransmitSnapshot
import io.github.ninbyo02.lami.laya.LayaChatTrial
import io.github.ninbyo02.lami.laya.LayaDecision
import io.github.ninbyo02.lami.laya.LayaTrialMode
import java.text.Normalizer
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class LayaHomeTrial(
    private val context: Context,
    private val scope: CoroutineScope,
    private val conversation: InlineRemoteControlConversation,
    private val testBinding: LayaHomeTrialBindings?,
    private val testModel: () -> RemoteControlChatModel,
) {
    private val transmitSettings = InfraredTransmitSettingsStore(context)
    private val approvals = SparkLightingApprovalStore(context)
    private var observationJob: Job? = null

    fun cancelObservation() {
        observationJob?.cancel()
    }

    fun isLightingAvailable(text: String, devices: List<RemoteControlDeviceInfo>): Boolean =
        text.length in 1..300 && lightingCommand(text, devices) != null && mode() == LayaTrialMode.LIGHTING

    fun routeText(
        text: String,
        chatId: Int?,
        existingRoute: RemoteControlConversationRoute,
        devices: List<RemoteControlDeviceInfo>,
        beforeSubmit: () -> Unit,
        onAccepted: () -> Unit,
        observe: Boolean = true,
    ): Boolean {
        if (text.isBlank() || text.length > 300) return false
        if (existingRoute is RemoteControlConversationRoute.RoomTemperature || existingRoute is RemoteControlConversationRoute.RoomHumidity ||
            existingRoute is RemoteControlConversationRoute.CurrentLocation || existingRoute is RemoteControlConversationRoute.GpsLocation) return false
        if (existingRoute is RemoteControlConversationRoute.ScheduleLightingOff) return false
        if (existingRoute is RemoteControlConversationRoute.Timer) return false
        if (existingRoute is RemoteControlConversationRoute.Operation && existingRoute.directAcMode != null) return false
        if (existingRoute is RemoteControlConversationRoute.Operation && existingRoute.directTvButton != null) return false
        if (existingRoute is RemoteControlConversationRoute.Operation && existingRoute.directLightingBrightness != null) return false
        if (existingRoute is RemoteControlConversationRoute.Operation && existingRoute.directLightingPercent != null) return false
        val mode = mode()
        if (mode == LayaTrialMode.OFF) return false
        val classifierText = correctLightingCommandHomophones(text, devices.filter { it.category == "照明" }.map { it.name })
        val command = lightingCommand(text, devices)
        if (mode != LayaTrialMode.LIGHTING || command == null) {
            if (observe && observationJob?.isActive != true) {
                observationJob = scope.launch { classifyAndLog(classifierText, existingRoute) }
            }
            return false
        }
        if (chatId == null) return true
        beforeSubmit()
        if (conversation.submitSparkLighting(
                text = text,
                chatId = chatId,
                operation = command.operation,
                transmitSnapshot = testBinding?.transmitSnapshot
                    ?: { infraredTransmitSnapshot(transmitSettings.load()) },
                confirmationBlockReason = { confirmationBlockReason(classifierText, existingRoute, command) },
                isDirectExecutionAllowed = approvals::isAllowed,
                allowDirectExecution = approvals::allow,
                deviceName = command.deviceName,
                channel = command.channel,
                newConfirmationModel = {
                    if (testBinding != null) testModel()
                    else createLayaLightingReplyModel(context, checkNotNull(LayaChatTrial.replyModel(context)))
                },
            )
        ) onAccepted()
        return true
    }

    private fun mode(): LayaTrialMode = testBinding?.mode ?: LayaChatTrial.mode(context)

    private suspend fun confirmationBlockReason(
        text: String,
        existingRoute: RemoteControlConversationRoute,
        command: LightingCommand,
    ): String? {
        if (command.operation == SparkLightingOperation.CHANNEL_CONFIRM && command.channel == null) {
            return "チャンネルを指定してください。例『照明のチャンネルをCH1に確定して』。"
        }
        if (testBinding == null && !LayaChatTrial.hasPackagedNativeLibraries(context)) {
            return "このAPKにはLayaの実行ライブラリがありません。Laya対応のAPKに更新してください。"
        }
        val decision = classifyAndLog(text, existingRoute)
            ?: return "端末上のLayaで操作を判定できませんでした。"
        // Exact timer and setup phrases have their own mandatory confirmation.
        if (!command.operation.canRememberApproval) return null
        if (decision != LayaDecision.DEVICE_ACTION) return "Layaがこの依頼を家電操作として判定できませんでした。"
        return if (existingRoute is RemoteControlConversationRoute.Operation) null else "照明の機器名と操作を確認できませんでした。"
    }

    private suspend fun classifyAndLog(text: String, existingRoute: RemoteControlConversationRoute): LayaDecision? {
        val decision = if (testBinding == null) LayaChatTrial.classify(context, text) else testBinding.classify(text)
        Log.i("LayaChatTrial", "laya=$decision existing=${existingRoute.javaClass.simpleName}")
        return decision
    }
}

internal data class LightingCommand(
    val operation: SparkLightingOperation,
    val deviceName: String?,
    val channel: Int? = null,
)

internal fun lightingCommand(text: String, devices: List<RemoteControlDeviceInfo>): LightingCommand? {
    val command = correctLightingCommandHomophones(text, devices.filter { it.category == "照明" }.map { it.name })
        .trim().trimEnd('。', '、', '!', '！')
        .removePrefix("ラミィ、").trimStart().replace(POLITE_ENDING, "")
    val lightingNames = devices.asSequence().filter { it.category == "照明" }.map { it.name }
    val reference = (lightingNames + LIGHTING_ALIASES.asSequence()).filter { name ->
        name.isNotBlank() && command.startsWith(name)
    }.maxByOrNull { it.length } ?: return null
    val deviceName = reference.takeUnless { it in LIGHTING_ALIASES }
    val suffix = Normalizer.normalize(command.removePrefix(reference), Normalizer.Form.NFKC).lowercase(Locale.ROOT)
    val channel = CHANNEL_COMMAND.matchEntire(suffix)?.groupValues?.get(1)?.toInt()
    if (channel != null) return LightingCommand(SparkLightingOperation.CHANNEL_CONFIRM, deviceName, channel)
    val operation = when (suffix.removePrefix("を")) {
        "全灯にして", "全灯して", "全点灯にして" -> SparkLightingOperation.FULL_ON
        "点灯にして", "点灯して", "普段にして", "普段の明るさで点灯して",
        "つけて", "点けて", "付けて", "オンにして", "onにして" -> SparkLightingOperation.PREFERRED_ON
        "消灯にして", "消灯して", "消して", "切って", "オフにして", "offにして" -> SparkLightingOperation.OFF
        "常夜灯にして" -> SparkLightingOperation.NIGHT_LIGHT
        "明るくして", "の明るさを上げて" -> SparkLightingOperation.BRIGHTER
        "暗くして", "の明るさを下げて" -> SparkLightingOperation.DIMMER
        "のおやすみ30分ボタンを押して", "のおやすみ30分を切り替えて" -> SparkLightingOperation.SLEEP_30
        "のチャンネル確定ボタンを押して" -> SparkLightingOperation.CHANNEL_CONFIRM
        else -> return null
    }
    return LightingCommand(operation, deviceName)
}

private val POLITE_ENDING = Regex("(?:ください|下さい)$")
private val LIGHTING_ALIASES = setOf("照明", "ライト", "電気")
private val CHANNEL_COMMAND = Regex("のチャンネルをCH([1-3])に確定して", RegexOption.IGNORE_CASE)
