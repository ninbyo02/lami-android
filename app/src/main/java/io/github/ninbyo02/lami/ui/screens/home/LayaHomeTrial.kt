package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.util.Log
import io.github.ninbyo02.lami.infrared.InfraredTransmitSettingsStore
import io.github.ninbyo02.lami.infrared.RemoteControlDeviceInfo
import io.github.ninbyo02.lami.infrared.correctLightingCommandHomophones
import io.github.ninbyo02.lami.infrared.correctAcFanCommandHomophones
import io.github.ninbyo02.lami.infrared.infraredTransmitSnapshot
import io.github.ninbyo02.lami.laya.LayaApplianceIntent
import io.github.ninbyo02.lami.laya.LayaChatTrial
import io.github.ninbyo02.lami.laya.LayaDecision
import io.github.ninbyo02.lami.laya.LayaTrialMode
import java.text.Normalizer
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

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

    /** Typed executors still validate the actual device and values after Laya classifies the request. */
    suspend fun liveOperationBlockReason(
        route: RemoteControlConversationRoute,
        devices: List<RemoteControlDeviceInfo>,
    ): String? {
        if (route !is RemoteControlConversationRoute.Operation) return null
        if (layaRecoveredRouteMatches(route, devices, System.currentTimeMillis()) == false)
            return "補正した意図の対象・操作を確認できません。機器名と操作をもう一度指定してください。"
        val mode = mode()
        if (mode == LayaTrialMode.OFF) return null
        val text = layaApplianceClassifierText(route.userIntent ?: route.command, devices)
        if (mode == LayaTrialMode.OBSERVE) {
            observeDecision(text, route)
            return null
        }
        return classificationBlockReason(text, route, requireDeviceAction = true)
    }

    fun routeText(
        text: String,
        chatId: Int?,
        existingRoute: RemoteControlConversationRoute,
        devices: List<RemoteControlDeviceInfo>,
        beforeSubmit: () -> Unit,
        onAccepted: () -> Unit,
        observe: Boolean = true,
    ): Boolean {
        if (text.isBlank() || text.length > 300 && existingRoute !is RemoteControlConversationRoute.Operation) return false
        if (existingRoute is RemoteControlConversationRoute.RoomTemperature || existingRoute is RemoteControlConversationRoute.RoomHumidity ||
            existingRoute is RemoteControlConversationRoute.CurrentLocation || existingRoute is RemoteControlConversationRoute.GpsLocation) return false
        if (existingRoute is RemoteControlConversationRoute.ScheduleLightingOff) return false
        if (existingRoute is RemoteControlConversationRoute.Timer) return false
        // A candidate review must remain a no-send inline reply, not a Spark confirmation.
        if (existingRoute is RemoteControlConversationRoute.Reply && existingRoute.intentReview != null) return false
        val mode = mode()
        if (mode == LayaTrialMode.OFF) return false
        val classifierText = layaApplianceClassifierText(text, devices)
        val command = if (layaApplianceIntent(text, devices) != null) null else lightingCommand(text, devices)
        if (mode == LayaTrialMode.LIGHTING && existingRoute is RemoteControlConversationRoute.Operation &&
            (command == null || existingRoute.directAcMode != null || existingRoute.directTvButton != null ||
                existingRoute.directLightingBrightness != null || existingRoute.directLightingPercent != null)
        ) {
            if (chatId == null) return true
            beforeSubmit()
            if (conversation.submit(existingRoute, text, chatId,
                    beforeOperation = { liveOperationBlockReason(existingRoute, devices) })) onAccepted()
            return true
        }
        if (mode != LayaTrialMode.LIGHTING || command == null) {
            if (observe) observeDecision(classifierText, existingRoute)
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

    /** Android-device requests use the general router, not the household appliance prefix. */
    suspend fun classifyDeviceFlashlight(text: String): LayaDecision? {
        if (mode() != LayaTrialMode.LIGHTING) return null
        return if (testBinding != null) testBinding.classify(text)
        else LayaChatTrial.classify(context, text)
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
        // Exact timer and setup phrases have their own mandatory confirmation.
        return classificationBlockReason(text, existingRoute, requireDeviceAction = command.operation.canRememberApproval)
    }

    private suspend fun classificationBlockReason(
        text: String,
        existingRoute: RemoteControlConversationRoute,
        requireDeviceAction: Boolean,
    ): String? {
        if (testBinding == null && !LayaChatTrial.hasPackagedNativeLibraries(context)) {
            return "このAPKにはLayaの実行ライブラリがありません。Laya対応のAPKに更新してください。"
        }
        val decision = classifyAndLog(text, existingRoute)
            ?: return "端末上のLayaで操作を判定できませんでした。"
        if (!requireDeviceAction) return null
        if (decision != LayaDecision.DEVICE_ACTION) return "Layaがこの依頼を家電操作として判定できませんでした。"
        return if (existingRoute is RemoteControlConversationRoute.Operation) null else "照明の機器名と操作を確認できませんでした。"
    }

    private fun observeDecision(text: String, existingRoute: RemoteControlConversationRoute) {
        if (observationJob?.isActive != true) {
            observationJob = scope.launch { classifyAndLog(text, existingRoute) }
        }
    }

    private suspend fun classifyAndLog(text: String, existingRoute: RemoteControlConversationRoute): LayaDecision? {
        // The router has already resolved the command. Give equivalent operation wording the
        // same classifier input without changing the device or settings that will be used.
        val request = if (existingRoute is RemoteControlConversationRoute.Operation) {
            val command = text.trim().trimEnd('。', '!', '！').replace(CLASSIFIER_POLITE_ENDING, "")
            val direct = existingRoute.directAcMode
            val mode = direct?.takeIf { it.settings == null }?.mode
            val temperatureChange = direct?.settings?.takeIf { it.expectedMode != null }?.temperatureStepHalfDegrees
            when {
                temperatureChange != null -> {
                    val degrees = (abs(temperatureChange) / 2.0).toString().removeSuffix(".0")
                    val action = if (temperatureChange > 0) "上げて" else "下げて"
                    "エアコンの温度を${degrees}度$action"
                }
                mode != null && CLASSIFIER_MODE_POWER_ON.containsMatchIn(Normalizer.normalize(command, Normalizer.Form.NFKC)) ->
                    "エアコンを${mode.label}にして"
                else -> command
            }
        } else text
        val decision = try {
            when {
                testBinding != null -> testBinding.classify(request)
                existingRoute is RemoteControlConversationRoute.Operation -> LayaChatTrial.classifyAppliance(context, request)
                else -> LayaChatTrial.classify(context, request)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w("LayaChatTrial", "Lighting classification failed", error)
            null
        }
        Log.i("LayaChatTrial", "laya=$decision existing=${existingRoute.javaClass.simpleName}")
        return decision
    }
}

/** Apply the same complete-command speech corrections used by the typed router, retaining the user's intent. */
internal fun layaApplianceClassifierText(text: String, devices: List<RemoteControlDeviceInfo>): String =
    correctAcFanCommandHomophones(
        correctLightingCommandHomophones(
            (layaApplianceIntent(text, devices) as? LayaApplianceIntent.Proposed)?.canonical ?: text,
            devices.filter { it.category == "照明" }.map { it.name },
        ),
        devices.filter { it.category == "エアコン" }.map { it.name },
    )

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
private val CLASSIFIER_POLITE_ENDING = Regex("(?:ください|下さい|お願いします|お願い)$")
private val CLASSIFIER_MODE_POWER_ON = Regex("(?:$AC_MODE_POWER_ON)$", RegexOption.IGNORE_CASE)
private val LIGHTING_ALIASES = setOf("照明", "ライト", "電気")
private val CHANNEL_COMMAND = Regex("のチャンネルをCH([1-3])に確定して", RegexOption.IGNORE_CASE)
