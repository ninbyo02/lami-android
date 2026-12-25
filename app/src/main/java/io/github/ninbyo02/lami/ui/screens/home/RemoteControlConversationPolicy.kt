package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.infrared.NatureCloudAcFixedButton
import io.github.ninbyo02.lami.infrared.PanasonicLightingOperation
import io.github.ninbyo02.lami.infrared.RemoteControlActionInfo
import io.github.ninbyo02.lami.infrared.RemoteControlApi
import io.github.ninbyo02.lami.infrared.RemoteControlDeviceInfo
import io.github.ninbyo02.lami.infrared.RemoteControlResult
import io.github.ninbyo02.lami.infrared.RemoteControlSemanticKind
import io.github.ninbyo02.lami.infrared.SonyTvOperation
import io.github.ninbyo02.lami.infrared.ToshibaAcFan
import io.github.ninbyo02.lami.infrared.ToshibaAcMode
import io.github.ninbyo02.lami.infrared.isDailyRemoteChatAction
import io.github.ninbyo02.lami.infrared.correctLightingCommandHomophones
import io.github.ninbyo02.lami.infrared.correctLightingButtonHomophones
import io.github.ninbyo02.lami.infrared.correctAcFanCommandHomophones
import io.github.ninbyo02.lami.infrared.suggestRemoteVoiceCommand
import io.github.ninbyo02.lami.laya.LayaIntentResolver
import io.github.ninbyo02.lami.laya.LayaApplianceIntent
import io.github.ninbyo02.lami.laya.LayaIntentTarget
import java.text.Normalizer
import java.util.Locale
import java.time.ZoneId

internal sealed class RemoteControlConversationRoute {
    data object Chat : RemoteControlConversationRoute()
    data object RoomTemperature : RemoteControlConversationRoute()
    data object RoomHumidity : RemoteControlConversationRoute()
    data object CurrentLocation : RemoteControlConversationRoute()
    data object GpsLocation : RemoteControlConversationRoute()
    data class Timer(val request: ChatTimerRequest) : RemoteControlConversationRoute()
    data class Operation(
        val command: String,
        val originalCommand: String,
        val replies: List<String> = emptyList(),
        val expectedCatalog: Map<String, String>? = null,
        val userIntent: String? = null,
        val directAcMode: DirectRemoteAcMode? = null,
        val directTvButton: DirectRemoteTvButton? = null,
        val directLightingBrightness: DirectLightingBrightness? = null,
        val directLightingPercent: DirectLightingPercent? = null,
        val directLightingButton: DirectLightingButton? = null,
    ) : RemoteControlConversationRoute()
    data class ScheduleLightingOff(
        val deviceId: String,
        val actionId: String,
        val expectedRevision: String,
        val delayMinutes: Int,
        val operation: ScheduledLightingOperation = ScheduledLightingOperation.OFF,
        val atEpochMs: Long? = null,
    ) : RemoteControlConversationRoute()
    data class Reply(val message: String, val intentReview: LayaIntentReviewRequest? = null) : RemoteControlConversationRoute()
}

internal val SCHEDULED_LIGHTING_DELAY_MINUTES = 1..(24 * 60)

/** Only a verified, single-purpose command matching the requested operation can be scheduled. */
internal fun isScheduledLightingAction(device: RemoteControlDeviceInfo, action: RemoteControlActionInfo, operation: ScheduledLightingOperation): Boolean =
    device.category == "照明" && isDailyRemoteChatAction(device, action) &&
        (1..3).any { action.semantic.label == "${operation.signalOperation.label} / CH$it" }

internal data class DirectRemoteTvButton(
    val deviceId: String,
    val revision: String,
    val actionId: String,
    val powerRequest: RemoteTvPowerRequest? = null,
)

internal data class SelectedRemoteVoiceRoute(val route: RemoteControlConversationRoute, val notice: String? = null)

internal data class DirectLightingButton(val deviceId: String, val revision: String, val actionId: String)

/** The catalog derives these meanings from validated signals; saved names alone are insufficient. */
internal fun verifiedBasicLightingAction(device: RemoteControlDeviceInfo, action: RemoteControlActionInfo): Boolean =
    device.category == "照明" && action.canSend && action.deviceRevision == device.revision &&
        action.semantic.kind == RemoteControlSemanticKind.COMMAND && BASIC_LIGHTING_LABELS.any { label ->
            (1..3).any { channel -> action.semantic.label == "$label / CH$channel" }
        }

private val BASIC_LIGHTING_LABELS = setOf(PanasonicLightingOperation.PREFERRED_ON.label,
    PanasonicLightingOperation.FULL_ON.label, PanasonicLightingOperation.OFF.label, PanasonicLightingOperation.NIGHT_LIGHT.label)

/** A null mode with no settings or fixed button requests an explicit stop. */
internal data class DirectRemoteAcMode(
    val deviceId: String,
    val revision: String,
    val mode: ToshibaAcMode?,
    val settings: DirectRemoteAcSettings? = null,
    val fixedButton: NatureCloudAcFixedButton? = null,
)

internal data class DirectRemoteAcSettings(
    val temperatureC: Double? = null,
    val fan: ToshibaAcFan? = null,
    val start: Boolean = false,
    val temperatureStepHalfDegrees: Int = 0,
    val fanStep: Int = 0,
    val expectedMode: ToshibaAcMode? = null,
)

internal fun DirectRemoteAcMode.execute(api: RemoteControlApi, requestId: String): RemoteControlResult = when {
    fixedButton != null -> api.sendAcFixedButton(deviceId, fixedButton, requestId, revision)
    settings != null -> api.changeAcSettings(deviceId, requestId, revision, mode = mode,
        temperatureC = settings.temperatureC, fan = settings.fan, start = settings.start,
        temperatureStepHalfDegrees = settings.temperatureStepHalfDegrees, fanStep = settings.fanStep,
        expectedMode = settings.expectedMode)
    mode != null -> api.setAcMode(deviceId, mode, requestId, revision)
    else -> api.stopAc(deviceId, requestId, revision)
}

/**
 * Conservative routing of the current message only. This never transmits or inspects past chat.
 * The executor/API validate the current catalog. Brightness alone permits an explicit bounded count.
 */
internal class RemoteControlConversationPolicy(
    private val timeZone: () -> ZoneId = ZoneId::systemDefault,
    private val clockAmbiguity: ClockTimeAmbiguity = ClockTimeAmbiguity.NEXT_OCCURRENCE,
) {
    private data class Pending(val operation: RemoteControlConversationRoute.Operation, val question: String,
        val catalog: Map<String, String>, val expiresAt: Long)
    private data class Issued(val operation: RemoteControlConversationRoute.Operation, val expiresAt: Long?)
    private var pending: Pending? = null
    private var issued: Issued? = null

    fun canRouteWithoutChatModel(text: String, devices: List<RemoteControlDeviceInfo>): Boolean {
        val original = text.trim()
        val canonical = canonicalCommand(original, devices)
        val phrase = commandPhrase(canonical, devices)
        val now = System.currentTimeMillis()
        return original.length in 1..300 && (layaApplianceIntent(original, devices) != null || chatTimerRequest(original, devices.filter { it.category == "照明" }.map { it.name }) != null || isGpsLocationRequest(original) || isCurrentLocationRequest(original) || isRoomTemperatureRequest(original) || isRoomHumidityRequest(original) ||
            modelFreeRoute(original, phrase, devices, now) != null ||
            hasAcCommandWithUnparsedSuffix(phrase, devices) ||
            (!isDirectCommand(phrase, devices) && unsupportedApplianceCommand(phrase, devices) &&
                reviewableReply(RemoteControlConversationRoute.Reply(""), original, phrase, devices, now).intentReview != null))
    }

    fun route(text: String, devices: List<RemoteControlDeviceInfo>, hasAttachments: Boolean = false, nowMs: Long): RemoteControlConversationRoute {
        val original = text.trim()
        chatTimerRequest(original, devices.filter { it.category == "照明" }.map { it.name }, nowMs)?.let {
            clear()
            return RemoteControlConversationRoute.Timer(if (hasAttachments) ChatTimerRequest.Invalid(
                if (it is ChatTimerRequest.CancelLighting) "予約は取り消していません。添付のないメッセージで『照明予約を止めて』のように指定してください。"
                else "タイマーは開始していません。添付のないメッセージで『40分測って』のように指定してください。") else it)
        }
        if (hasAttachments || original.isEmpty() || original.length > 300) { clear(); return RemoteControlConversationRoute.Chat }
        if (isGpsLocationRequest(original)) { clear(); return RemoteControlConversationRoute.GpsLocation }
        if (isCurrentLocationRequest(original)) { clear(); return RemoteControlConversationRoute.CurrentLocation }
        if (isRoomTemperatureRequest(original)) { clear(); return RemoteControlConversationRoute.RoomTemperature }
        if (isRoomHumidityRequest(original)) { clear(); return RemoteControlConversationRoute.RoomHumidity }
        // Recovered requests are allowed only through a verified typed route. Never fall
        // through to a model/learned-button planner when the correction cannot be verified.
        when (val proposal = layaApplianceIntent(original, devices)) {
            is LayaApplianceIntent.Proposed -> {
                val direct = modelFreeRoute(proposal.canonical, commandPhrase(proposal.canonical, devices), devices, nowMs)
                val typed = direct as? RemoteControlConversationRoute.Operation
                val target = proposal.target
                val matched = typed?.directLightingButton?.let { it.deviceId == target.id && it.revision == target.revision } == true ||
                    typed?.directTvButton?.let { it.deviceId == target.id && it.revision == target.revision &&
                        it.powerRequest in listOf(RemoteTvPowerRequest.ON, RemoteTvPowerRequest.OFF) } == true
                if (typed != null && matched) return issue(typed.copy(originalCommand = original, userIntent = proposal.canonical), null)
                clear()
                return direct as? RemoteControlConversationRoute.Reply
                    ?: noSendReply("補正した操作を登録内容と照合できません。機器名と操作を改めて指定してください。")
            }
            LayaApplianceIntent.NeedsTarget -> {
                clear()
                return noSendReply("操作対象を1台に特定できません。登録した機器名を指定してください。")
            }
            null -> Unit
        }
        val canonical = canonicalCommand(original, devices)
        val phrase = commandPhrase(canonical, devices)
        if (phrase in CANCELLATIONS) {
            val hadPending = pending != null
            clear()
            return if (hadPending) RemoteControlConversationRoute.Reply("家電操作の確認を取り消しました。送信は行っていません。") else RemoteControlConversationRoute.Chat
        }
        when (val direct = modelFreeRoute(original, phrase, devices, nowMs)) {
            is RemoteControlConversationRoute.Operation -> return issue(direct, null)
            is RemoteControlConversationRoute.ScheduleLightingOff -> { clear(); return direct }
            is RemoteControlConversationRoute.Reply -> {
                clear()
                return if (direct == unsupportedTvReply()) reviewableReply(direct, original, phrase, devices, nowMs) else direct
            }
            else -> Unit
        }
        if (isDirectCommand(phrase, devices)) {
            val catalogSnapshot = snapshot(devices) ?: run {
                clear(); return RemoteControlConversationRoute.Reply("登録内容を確認できません。送信は行っていません。")
            }
            return issue(RemoteControlConversationRoute.Operation(canonical, original, expectedCatalog = catalogSnapshot), null)
        }
        // A stray closing quote is never repaired into an executable command. Keep genuine
        // quotations in Chat, but explain a lone trailing typo instead of inviting a false claim.
        if (phrase.lastOrNull() in listOf('」', '』') && phrase.count { it in "「」『』" } == 1) {
            val withoutClosingQuote = phrase.dropLast(1)
            if (modelFreeRoute(original, withoutClosingQuote, devices, nowMs) != null ||
                isDirectCommand(withoutClosingQuote, devices) || unsupportedApplianceCommand(withoutClosingQuote, devices)) {
                clear(); return RemoteControlConversationRoute.Reply("家電操作は実行していません。末尾の閉じ括弧を外して、家電名と操作をもう一度指定してください。")
            }
        }
        if (unsupportedApplianceCommand(phrase, devices)) {
            clear()
            if (mentionedCategories(phrase) <= 1 && applianceCommand(phrase.replaceFirst(IMMEDIATE_APPLIANCE_PREFIX, ""), devices)?.category == "テレビ") {
                return reviewableReply(unsupportedTvReply(), original, phrase, devices, nowMs)
            }
            return reviewableReply(RemoteControlConversationRoute.Reply("家電操作は実行していません。この言い方では操作を特定できません。『照明を全灯にして』『照明を消灯して』など、家電名と登録した操作を1つ指定してください。"), original, phrase, devices, nowMs)
        }
        if (hasAcCommandWithUnparsedSuffix(phrase, devices)) {
            clear()
            return noSendReply("エアコンの指示に続く音声を解釈できませんでした。『エアコンをオンにして』のように、機器名と操作だけを言い直してください。")
        }
        val waiting = pending ?: run { clear(); return RemoteControlConversationRoute.Chat }
        if (unsafe(phrase)) { clear(); return RemoteControlConversationRoute.Chat }
        val affirmative = phrase in AFFIRMATIVES
        val setting = SETTING_REPLY.matches(phrase)
        val matches = if (affirmative || setting) emptyList() else {
            devices.filter { normalized(it.name) == phrase }.ifEmpty {
                devices.filter { phrase.length >= 2 && phrase in normalized(it.name) }
            }
        }
        if (matches.isEmpty() && !affirmative && !setting) {
            clear()
            return if (remoteControlExplicitNamedDeviceIds(phrase, devices).isEmpty()) RemoteControlConversationRoute.Chat
            else RemoteControlConversationRoute.Reply("対象の家電を確認できません。登録した家電名と操作をもう一度指定してください。送信は行っていません。")
        }
        if (nowMs < waiting.expiresAt - TTL_MS || nowMs >= waiting.expiresAt) {
            clear(); return RemoteControlConversationRoute.Reply("家電操作の確認は期限切れです。家電名と操作を改めて指定してください。送信は行っていません。")
        }
        if (snapshot(devices) != waiting.catalog) {
            clear(); return RemoteControlConversationRoute.Reply("登録した家電・操作が変わりました。家電名と操作を改めて指定してください。送信は行っていません。")
        }
        if (waiting.operation.replies.size >= MAX_REPLIES) {
            clear(); return RemoteControlConversationRoute.Reply("確認への補足が上限に達しました。家電名と操作をまとめて指定してください。送信は行っていません。")
        }
        if (matches.size > 1) return RemoteControlConversationRoute.Reply("候補の家電が複数あります。登録した機器名を詳しく指定してください。送信は行っていません。")
        val supplement = matches.singleOrNull()?.name ?: original
        val replies = waiting.operation.replies + supplement
        val command = waiting.operation.originalCommand + "\n確認: " + waiting.question + "\n補足: " + replies.joinToString(" / ")
        val selected = matches.singleOrNull()
        val qualified = selected?.let { qualifyGenericTarget(waiting.operation.originalCommand, it, devices) }
        val userIntent = qualified?.let { it + "\n補足: " + replies.joinToString(" / ") }
            ?: waiting.operation.userIntent?.let { "$it / $supplement" }
        if (command.length > 500 || (userIntent?.length ?: 0) > 500) {
            clear(); return RemoteControlConversationRoute.Reply("補足が長いため、家電名と操作をまとめて指定してください。送信は行っていません。")
        }
        return issue(RemoteControlConversationRoute.Operation(command, waiting.operation.originalCommand, replies.toList(), waiting.catalog.toMap(), userIntent), waiting.expiresAt)
    }

    /** Only the last issued operation's typed model question may create a pending continuation. */
    fun rememberQuestion(route: RemoteControlConversationRoute.Operation, question: String,
        catalog: List<RemoteControlDeviceInfo>, nowMs: Long) {
        val current = issued ?: return
        if (current.operation !== route) return
        if (question.isBlank() || question.length > 500 || nowMs < 0) { clear(); return }
        val catalogSnapshot = snapshot(catalog)
        if (catalogSnapshot == null || (route.expectedCatalog != null && route.expectedCatalog != catalogSnapshot)) { clear(); return }
        val expires = current.expiresAt ?: (nowMs + TTL_MS).takeIf { it >= nowMs } ?: run { clear(); return }
        if (nowMs >= expires) { clear(); return }
        pending = Pending(route.copy(replies = route.replies.toList()), question, catalogSnapshot, expires)
        issued = null
    }

    fun clear() { pending = null; issued = null }

    private fun issue(operation: RemoteControlConversationRoute.Operation, expiresAt: Long?): RemoteControlConversationRoute.Operation {
        pending = null
        issued = Issued(operation, expiresAt)
        return operation
    }

    private fun modelFreeRoute(original: String, phrase: String, devices: List<RemoteControlDeviceInfo>, nowMs: Long): RemoteControlConversationRoute? =
        scheduledApplianceRoute(phrase, devices, nowMs) ?: directLightingPercent(original, phrase, devices) ?: directLightingBrightness(original, phrase, devices) ?:
            directLightingButton(original, phrase, devices) ?: directAcMode(original, phrase, devices) ?: directTvButton(original, phrase, devices)

    /** A remote already names its target. Only immediate, model-free operations enter this path. */
    fun routeSelectedVoice(
        text: String,
        target: RemoteControlDeviceInfo,
        devices: List<RemoteControlDeviceInfo>,
    ): SelectedRemoteVoiceRoute? {
        if (text.length !in 1..256) return SelectedRemoteVoiceRoute(noSendReply("操作を1つ指定してください。"))
        val phrase = commandPhrase(canonicalCommand(text, devices), devices)
            .replaceFirst(SELECTED_VOICE_FILLER, "")
            .replaceFirst(IMMEDIATE_APPLIANCE_PREFIX, "")
            .replace(SELECTED_VOICE_REQUEST_END, "")
        if (phrase.isEmpty() || nonCommandLanguage(phrase))
            return SelectedRemoteVoiceRoute(noSendReply("操作を1つ指定してください。"))
        val requested = applianceCommand(phrase, devices)
        if ((requested != null && requested.category != target.category) ||
            remoteControlExplicitNamedDeviceIds(phrase, devices).any { it != target.id }) {
            return SelectedRemoteVoiceRoute(noSendReply("表示中の「${target.name}」の操作を指定してください。"))
        }
        val originalBody = requested?.body ?: phrase
        val command = if (requested != null) phrase else "${target.category}を$phrase"
        val exact = routeSelectedVoiceCommand(command, originalBody, target)
        val exactRoute = exact?.let { SelectedRemoteVoiceRoute(it) }
        if (exact is RemoteControlConversationRoute.Operation || unsafe(phrase) || mentionedCategories(phrase) > 1) {
            return exactRoute
        }

        val body = originalBody.trimStart('、', ',').removePrefix("は").replace(SELECTED_VOICE_POLITE_END, "")
        val exactNames = setOf(phrase, body)
        // Keep exact learned names on the existing button resolver.
        if (exact == null && target.actions.any { normalized(it.name) in exactNames }) return null
        val suggestion = suggestRemoteVoiceCommand(target.category, body) ?: return exactRoute
        val suggestedBody = normalized(suggestion.command)
        val route = routeSelectedVoiceCommand("${target.category}を$suggestedBody", suggestedBody, target)
        return route?.let { SelectedRemoteVoiceRoute(it, suggestion.notice) } ?: exactRoute
    }

    private fun routeSelectedVoiceCommand(
        command: String,
        body: String,
        target: RemoteControlDeviceInfo,
    ): RemoteControlConversationRoute? {
        val scoped = listOf(target)
        return when (target.category) {
            "照明" -> directLightingButton(command, command, scoped) ?: directLightingBrightness(command, command, scoped)
            "エアコン" -> directAcMode(command, command, scoped)
            "テレビ" -> {
                val request = body.replace(APPLIANCE_POLITE_REQUEST, "")
                if (remoteTvPowerRequestForBody(request) != null || remoteTvButtonLabel(request) in DIRECT_TV_LABELS)
                    directTvButton(command, command, scoped)
                else null
            }
            else -> null
        }
    }

    private fun directLightingButton(original: String, phrase: String, devices: List<RemoteControlDeviceInfo>): RemoteControlConversationRoute? {
        val request = phrase.replaceFirst(IMMEDIATE_APPLIANCE_PREFIX, "").replace(APPLIANCE_POLITE_REQUEST, "")
        if (unsafe(request)) return null
        val (target, category, body) = applianceCommand(request, devices) ?: return null
        if (category != "照明") return null
        val namedButton = Regex("(.+?)(?:ボタンを押して|を押して|を送って)").matchEntire(body)?.groupValues?.get(1)
        val label = remoteRequestedButtonLabel(category, body) ?: namedButton?.let { remoteRequestedButtonLabel(category, it) }
        if (label !in BASIC_LIGHTING_LABELS) return null
        val candidates = devices.filter { it.category == category &&
            (target in CATEGORY_ALIASES.getValue(category) || normalized(it.name) == target) }
        // Keep the existing reviewed planner path for legacy signals whose meaning is unknown.
        if (candidates.none { device -> device.actions.any { verifiedBasicLightingAction(device, it) } }) return null
        val device = candidates.singleOrNull()
            ?: return noSendReply("照明を1台に特定できません。登録した機器名を指定してください。")
        if (remoteControlExplicitNamedDeviceIds(request, devices).any { it != device.id })
            return noSendReply("照明を1台に特定できません。登録した機器名を指定してください。")
        val action = device.actions.singleOrNull {
            verifiedBasicLightingAction(device, it) && remoteControlOperationMatchesRequest(request, device, it, null)
        } ?: return noSendReply("送信できる照明の操作「$label」を1つに特定できません。登録内容を確認してください。")
        if (action.id.isBlank() || device.actions.count { it.id == action.id } != 1)
            return noSendReply("照明の操作を1つに特定できません。")
        val catalogSnapshot = snapshot(devices) ?: return noSendReply("照明の登録内容を確認できません。")
        val canonical = correctLightingCommandHomophones(original, devices.filter { it.category == "照明" }.map { it.name })
        return RemoteControlConversationRoute.Operation(canonical, original, expectedCatalog = catalogSnapshot,
            directLightingButton = DirectLightingButton(device.id, device.revision, action.id))
    }

    private fun directLightingPercent(original: String, phrase: String, devices: List<RemoteControlDeviceInfo>): RemoteControlConversationRoute? {
        if (nonCommandLanguage(phrase) || SCHEDULE_WORDS.any { it in phrase } || MULTI_OPERATION_WORDS.any { it in phrase }) return null
        val (target, category, body) = applianceCommand(phrase, devices) ?: return null
        if (category != "照明") return null
        val request = parseLightingPercentBody(body) ?: return null
        if (!request.valid) return noSendReply("照明の明るさは0〜100％で指定してください。0％は消灯です。")
        val candidates = devices.filter { it.category == category && (target in CATEGORY_ALIASES.getValue(category) || normalized(it.name) == target) }
        val device = candidates.singleOrNull() ?: return noSendReply("照明を1台に特定できません。登録した機器名を指定してください。")
        if (mentionedCategories(phrase) > 1 || remoteControlExplicitNamedDeviceIds(phrase, devices).any { it != device.id })
            return noSendReply("照明を1台に特定できません。登録した機器名を指定してください。")
        val operations = when {
            request.setup == LightingPercentSetup.AUTO_START -> listOf(PanasonicLightingOperation.FULL_ON, PanasonicLightingOperation.DIMMER, PanasonicLightingOperation.BRIGHTER)
            request.percent == 0 -> listOf(PanasonicLightingOperation.OFF)
            request.percent == 100 -> listOf(PanasonicLightingOperation.FULL_ON)
            else -> listOf(PanasonicLightingOperation.FULL_ON, PanasonicLightingOperation.DIMMER)
        }
        val channel = (1..3).filter { ch -> operations.all { lightingPercentAction(device, it, ch) != null } }.singleOrNull()
            ?: return noSendReply("％指定には、同じCHの送信できる互換全灯・暗いボタンが必要です。照明の登録内容を確認してください。")
        val catalogSnapshot = snapshot(devices) ?: return noSendReply("照明の登録内容を確認できません。")
        return RemoteControlConversationRoute.Operation(original, original, expectedCatalog = catalogSnapshot,
            directLightingPercent = DirectLightingPercent(device.id, device.revision, channel, request))
    }

    private fun directLightingBrightness(original: String, phrase: String, devices: List<RemoteControlDeviceInfo>): RemoteControlConversationRoute? {
        if (nonCommandLanguage(phrase) || SCHEDULE_WORDS.any { it in phrase } || MULTI_OPERATION_WORDS.any { it in phrase }) return null
        val (target, category, body) = applianceCommand(phrase, devices) ?: return null
        if (category != "照明") return null
        val change = parseLightingBrightnessBody(body) ?: return null
        if (!change.valid) return noSendReply("明暗の調整は1〜${MAX_LIGHTING_BRIGHTNESS_STEPS}回で指定してください。")
        val candidates = devices.filter { it.category == category && (target in CATEGORY_ALIASES.getValue(category) || normalized(it.name) == target) }
        val device = candidates.singleOrNull() ?: return noSendReply("照明を1台に特定できません。登録した機器名を指定してください。")
        if (mentionedCategories(phrase) > 1 || remoteControlExplicitNamedDeviceIds(phrase, devices).any { it != device.id })
            return noSendReply("照明を1台に特定できません。登録した機器名を指定してください。")
        val action = device.actions.singleOrNull { verifiedBrightnessAction(device, it, change) }
            ?: return noSendReply("送信できる登録済みの${change.operation.label}ボタンを1つに特定できません。照明の登録内容を確認してください。")
        if (action.id.isBlank() || device.actions.count { it.id == action.id } != 1) return noSendReply("照明の操作を1つに特定できません。")
        val catalogSnapshot = snapshot(devices) ?: return noSendReply("照明の登録内容を確認できません。")
        return RemoteControlConversationRoute.Operation(original, original, expectedCatalog = catalogSnapshot,
            directLightingBrightness = DirectLightingBrightness(device.id, device.revision, action.id, change))
    }

    private fun scheduledApplianceRoute(
        phrase: String,
        devices: List<RemoteControlDeviceInfo>,
        nowMs: Long,
    ): RemoteControlConversationRoute? {
        val request = phrase.replace(APPLIANCE_POLITE_REQUEST, "").replaceFirst(IMMEDIATE_APPLIANCE_PREFIX, "")
            .replace(COUNTDOWN_MINUTES_PREFIX) { "${it.groupValues[1]}分後に" }
        if (nonCommandLanguage(request)) return null
        val initialTime = SCHEDULE_PREFIX.find(request)
        val applianceRequest = initialTime?.let { request.substring(it.range.last + 1) } ?: request
        val command = applianceCommand(applianceRequest, devices) ?: if (initialTime != null &&
            Regex("^(?:消灯|点灯|全灯|全点灯)").containsMatchIn(applianceRequest) && hasScheduledCommandEnding(applianceRequest)
        ) ApplianceCommand("照明", "照明", applianceRequest) else null
        if (command == null) {
            return if (initialTime != null && mentionedCategories(applianceRequest) > 0 &&
                hasScheduledCommandEnding(applianceRequest)
            ) noScheduleReply("登録した機器名と操作を指定してください。") else null
        }
        val (target, category, body) = command
        if (initialTime == null && !SCHEDULE_TIME.containsMatchIn(body)) return null
        val bodyTime = if (initialTime == null) SCHEDULE_PREFIX.find(body) else null
        val timeExpression = initialTime?.value ?: bodyTime?.value
        val requestedOperation = if (bodyTime != null) body.substring(bodyTime.range.last + 1) else body
        // Resolve the lighting target and time first. A timed 全頭 request must get
        // the same operation-only correction as an immediate lighting command.
        val operation = if (category == "照明") correctLightingButtonHomophones(requestedOperation) else requestedOperation
        if (!hasScheduledCommandEnding(operation)) return null
        if (category == "テレビ") return noScheduleReply("テレビ操作の予約には対応していません。")
        val lightingOperation = when {
            SCHEDULED_OFF_COMMAND.matches(operation) -> ScheduledLightingOperation.OFF
            SCHEDULED_ON_COMMAND.matches(operation) -> ScheduledLightingOperation.ON
            SCHEDULED_FULL_ON_COMMAND.matches(operation) -> ScheduledLightingOperation.FULL_ON
            else -> null
        }
        if (category != "照明" || timeExpression == null || lightingOperation == null) {
            return noScheduleReply("「21時に照明を点灯にして」「明日の朝7時に照明を消して」「30分後に照明を全灯にして」のように、時刻または待ち時間を指定してください。")
        }
        val time = scheduledLightingTime(timeExpression, nowMs, timeZone(), clockAmbiguity)
        if (time is ScheduledLightingTime.Invalid) return noScheduleReply(time.message.removeSuffix("予約していません。"))
        val candidates = devices.filter { it.category == category &&
            (target in CATEGORY_ALIASES.getValue(category) || normalized(it.name) == target) }
        val device = candidates.singleOrNull()
            ?: return noScheduleReply("照明を1台に特定できません。登録した機器名を指定してください。")
        if (snapshot(devices) == null || remoteControlExplicitNamedDeviceIds(applianceRequest, devices).any { it != device.id }) {
            return noScheduleReply("照明の登録内容を確認できません。")
        }
        val action = device.actions.singleOrNull { isScheduledLightingAction(device, it, lightingOperation) }
            ?: return noScheduleReply("予約に使える${lightingOperation.label}操作を1つに特定できません。照明の登録内容を確認してください。")
        return RemoteControlConversationRoute.ScheduleLightingOff(device.id, action.id, device.revision,
            (time as? ScheduledLightingTime.Minutes)?.minutes ?: 0, lightingOperation, (time as? ScheduledLightingTime.At)?.epochMs)
    }

    private fun hasScheduledCommandEnding(body: String): Boolean = SCHEDULED_OFF_COMMAND.containsMatchIn(body) ||
        SCHEDULED_ON_COMMAND.containsMatchIn(body) || SCHEDULED_FULL_ON_COMMAND.containsMatchIn(body) ||
        UNSUPPORTED_COMMAND_END.matches(body) || SCHEDULED_ACTION_END.containsMatchIn(body)

    private fun directTvButton(
        original: String,
        phrase: String,
        devices: List<RemoteControlDeviceInfo>,
    ): RemoteControlConversationRoute? {
        val request = remoteTvRequestPhrase(original, devices) ?: return null
        if (unsafe(request) || mentionedCategories(request) > 1) return null
        val (target, category, body) = applianceCommand(request, devices) ?: return null
        if (category != "テレビ") return null
        val power = remoteTvPowerRequestForBody(body)
        val label = if (power != null) SonyTvOperation.POWER.displayName else remoteTvButtonLabel(body)?.takeIf { it in DIRECT_TV_LABELS }
        if (label == null) {
            return if (!isDirectCommand(request, devices) && unsupportedApplianceCommand(request, devices)) unsupportedTvReply() else null
        }
        val candidates = devices.filter { it.category == category &&
            (target in CATEGORY_ALIASES.getValue(category) || normalized(it.name) == target) }
        if (candidates.isEmpty()) return noSendReply("テレビが登録されていません。家電リモコンでテレビを登録してください。")
        val device = candidates.singleOrNull()
        if (device == null || remoteControlExplicitNamedDeviceIds(request, devices).any { it != device.id }) {
            return noSendReply("テレビを1台に特定できません。登録した機器名を指定してください。")
        }
        val matching = device.actions.filter {
            if (power != null) hasRemoteTvPowerSemantic(it) else
                it.semantic.kind == RemoteControlSemanticKind.COMMAND && it.semantic.label == label
        }
        // Preserve the existing confirmed route for matching learned buttons, including explicit power presses.
        val allowsLearnedButton = power == RemoteTvPowerRequest.TOGGLE || (power == null && label in LEGACY_DIRECT_TV_LABELS)
        if (matching.isEmpty() && allowsLearnedButton && isDirectCommand(phrase, devices) && device.actions.any {
                it.canSend && it.semantic.kind == RemoteControlSemanticKind.UNKNOWN && remoteControlOperationMatchesRequest(original, device, it, null)
            }) return null
        val action = matching.singleOrNull { it.canSend && it.deviceRevision == device.revision }
            ?: return noSendReply("送信できるテレビの操作「$label」を1つに特定できません。登録内容を確認してください。")
        val matches = if (power == null) remoteControlOperationMatchesRequest(original, device, action, null)
        else remoteTvPowerRequest(original, device) == power
        if (!matches || action.id.isBlank() || device.actions.count { it.id == action.id } != 1) {
            return noSendReply("テレビの操作を1つに特定できません。登録内容を確認してください。")
        }
        val catalogSnapshot = snapshot(devices) ?: return noSendReply("テレビの登録内容を確認できません。")
        return RemoteControlConversationRoute.Operation(
            original, original, expectedCatalog = catalogSnapshot,
            directTvButton = DirectRemoteTvButton(device.id, device.revision, action.id, power),
        )
    }

    private fun directAcMode(
        original: String,
        input: String,
        devices: List<RemoteControlDeviceInfo>,
    ): RemoteControlConversationRoute? {
        val phrase = input.replace(APPLIANCE_POLITE_REQUEST, "")
        if (nonCommandLanguage(phrase)) return null
        val (target, category, rawBody) = applianceCommand(phrase.replaceFirst(IMMEDIATE_APPLIANCE_PREFIX, ""), devices) ?: return null
        if (category != "エアコン") return null
        val body = rawBody.trimStart('、', ',').removePrefix("は").trimStart('、', ',')
        val candidates = devices.filter { it.category == category &&
            (target == category || normalized(it.name) == target) }
        val linked = candidates.any { it.typedAcCapabilities?.cloudLinked == true }
        if (mentionedCategories(phrase) > 1) {
            return if (linked && AC_UNPARSED_REQUEST.matches(body)) noSendReply("機器ごとに操作を指定してください。") else null
        }
        val legacyMode = AC_MODE_ONLY.matchEntire(body)?.groupValues?.get(1)?.let { label ->
            ToshibaAcMode.entries.single { it.label == label }
        }
        val legacyStop = AC_STOP_ONLY.matches(body)
        if (linked && (AC_TIMER_REQUEST.matches(body) || (SCHEDULE_WORDS.any { it in phrase } && AC_UNPARSED_REQUEST.matches(body)))) {
            return noSendReply("専用リモコンの入・切タイマーで、運転・停止までの時間を設定できます。")
        }
        if (SCHEDULE_WORDS.any { it in phrase }) return null
        val request = parseNaturalAcCommand(body, minimumTemperatureC = if (linked) 16.0 else 17.0,
            defaultTemperatureStepHalfDegrees = if (linked) 2 else 1)
            ?: if (legacyStop || legacyMode != null) NaturalAcCommand(mode = legacyMode) else null
        if (request == null) {
            if (MULTI_OPERATION_WORDS.any { it in phrase }) {
                return if (linked && AC_UNPARSED_REQUEST.matches(body)) noSendReply("設定をまとめる場合は、モード・温度・風量を1つずつ指定してください。") else null
            }
            val typedFanRequest = AC_FAN_REQUEST.matches(body) && candidates.any {
                it.supportsAcState
            }
            if ((!linked && !typedFanRequest) || !AC_UNPARSED_REQUEST.matches(body) || explicitRegisteredPress(body, candidates)) return null
            if (typedFanRequest) return noSendReply("風量を特定できませんでした。自動、1〜5段階、または『強』『中』『小』などで指定してください。")
            return noSendReply("操作を特定できませんでした。『エアコンを暖房にして』『エアコンの風量を最強にして』のように指定してください。")
        }
        if (candidates.isEmpty()) return noSendReply("エアコンが登録されていません。家電リモコンでエアコンを登録してください。")
        val requiresLink = !legacyStop && legacyMode == null
        if (!linked && requiresLink && candidates.none { it.supportsAcState && it.typedAcCapabilities?.canSend != false }) {
            // Existing registered buttons and unlinked setting commands still have their own route.
            if (isDirectCommand(phrase, devices)) return null
            if (request.reply != null && unsupportedApplianceCommand(phrase, devices)) return null
            return noSendReply(request.reply ?: "エアコンを操作するには、家電リモコンの設定でNature Homeと連携してください。")
        }
        val device = candidates.singleOrNull()
        if (device == null || remoteControlExplicitNamedDeviceIds(phrase, devices).any { it != device.id }) {
            return noSendReply("エアコンを1台に特定できません。登録した機器名を指定してください。")
        }
        if (!device.supportsAcState) return null
        request.reply?.let { return noSendReply(it) }
        val catalogSnapshot = snapshot(devices) ?: return noSendReply("登録内容を確認できません。")
        return RemoteControlConversationRoute.Operation(
            original, original, expectedCatalog = catalogSnapshot,
            directAcMode = DirectRemoteAcMode(
                device.id, device.revision, request.mode, request.settings, request.fixedButton,
            ),
        )
    }

    /**
     * The model may only clarify an otherwise unsupported single-device request. Nothing here
     * issues a route or continuation; the user must submit a new, explicit command.
     */
    private fun reviewableReply(
        reply: RemoteControlConversationRoute.Reply,
        original: String,
        phrase: String,
        devices: List<RemoteControlDeviceInfo>,
        nowMs: Long,
    ): RemoteControlConversationRoute.Reply {
        if (original.length !in 3..100 || unsafe(original) || unsafe(phrase) ||
            original.any { it.isISOControl() || it.isDigit() || it in "、,「」『』\"'`?？:：;；" } ||
            mentionedCategories(phrase) > 1) return reply
        val command = applianceCommand(phrase, devices) ?: return reply
        val (target, category, body) = command
        if (category !in setOf("照明", "テレビ") || target == "ライト" ||
            !phrase.startsWith("${target}を") && !phrase.startsWith("${target}の")) return reply
        if (!Regex("[\\p{L}ー]{2,35}").matches(body) ||
            listOf("ない", "なく", "禁止", "やめ", "キャンセル", "予約", "タイマー", "次に", "一緒", "同時", "明るさ", "音量", "チャンネル", "設定", "鍵", "ロック", "解錠", "施錠").any { it in body }) return reply
        val named = devices.filter { normalized(it.name) == target }
        val generic = target in CATEGORY_ALIASES.getValue(category)
        val device = (if (generic) devices.filter { it.category == category || it in named } else named).singleOrNull()
            ?: return reply
        if (device.category != category || devices.any { it.id != device.id && normalized(it.name).let { name -> name.isNotBlank() && name in body } } ||
            remoteControlExplicitNamedDeviceIds(phrase, devices).any { it != device.id }) return reply
        val catalog = snapshot(devices) ?: return reply
        val canonicalName = if (generic) target else device.name
        if (!Regex("[\\p{L}ー0-9 _-]{1,48}").matches(canonicalName)) return reply
        val commands = if (category == "照明") listOf("点灯して", "消灯して") else listOf("オンにして", "オフにして")
        val candidates = commands.mapIndexedNotNull { index, action ->
            val canonical = "${canonicalName}を$action"
            val typed = modelFreeRoute(canonical, commandPhrase(canonical, devices), devices, nowMs) as? RemoteControlConversationRoute.Operation
                ?: return@mapIndexedNotNull null
            val id = typed.directLightingButton?.takeIf { it.deviceId == device.id && it.revision == device.revision }?.actionId
                ?: typed.directTvButton?.takeIf {
                    it.deviceId == device.id && it.revision == device.revision &&
                        it.powerRequest == if (index == 0) RemoteTvPowerRequest.ON else RemoteTvPowerRequest.OFF
                }?.actionId ?: return@mapIndexedNotNull null
            LayaIntentReviewCandidate("C${index + 1}", canonical, device.id, device.revision, id)
        }
        // Both alternatives must be registered/verified, otherwise a model could be biased
        // towards the single available direction. Never suggest unverified operations.
        if (candidates.size != 2) return reply
        return reply.copy(intentReview = LayaIntentReviewRequest(original, candidates, catalog))
    }

    private fun noSendReply(message: String): RemoteControlConversationRoute.Reply =
        RemoteControlConversationRoute.Reply("${message.trim()}送信は行っていません。")

    private fun noScheduleReply(message: String): RemoteControlConversationRoute.Reply =
        RemoteControlConversationRoute.Reply("${message.trim()}予約は設定していません。")

    private fun unsupportedTvReply(): RemoteControlConversationRoute.Reply = noSendReply(
        "テレビの操作を特定できませんでした。「テレビの音量を下げて」など、登録したテレビと操作を1つ指定してください。",
    )

    private fun isDirectCommand(phrase: String, devices: List<RemoteControlDeviceInfo>): Boolean {
        if (unsafe(phrase) || mentionedCategories(phrase) > 1) return false
        if (remoteControlExplicitNamedDeviceIds(phrase, devices).size > 1) return false
        val (target, category, body) = applianceCommand(phrase, devices) ?: return false
        val candidates = devices.filter { normalized(it.name) == target || it.category == category }
        if (explicitRegisteredPress(body, candidates)) return true
        return when (category) {
            "照明" -> LIGHT_COMMAND.matches(body)
            "テレビ" -> TV_COMMAND.matches(body)
            "エアコン" -> AC_STOP_ONLY.matches(body) || AC_COMMAND.matches(body)
            "扇風機" -> FAN_COMMAND.matches(body)
            "オーディオ" -> AUDIO_COMMAND.matches(body)
            else -> false
        }
    }

    private fun explicitRegisteredPress(body: String, devices: List<RemoteControlDeviceInfo>): Boolean =
        devices.any { device -> device.actions.any { action ->
            val name = normalized(action.name)
            name.isNotEmpty() && body in listOf("${name}を押して", "${name}ボタンを押して", "${name}を送って")
        } }

    /** A valid command prefix plus stray speech is a no-send request, never model execution. */
    private fun hasAcCommandWithUnparsedSuffix(phrase: String, devices: List<RemoteControlDeviceInfo>): Boolean {
        val command = applianceCommand(phrase.replaceFirst(IMMEDIATE_APPLIANCE_PREFIX, ""), devices) ?: return false
        if (command.category != "エアコン" || devices.none { it.category == "エアコン" }) return false
        for (end in AC_IMPERATIVE_END.findAll(command.body)) {
            val boundary = end.range.last + 1
            if (boundary >= command.body.length) continue
            val suffix = command.body.substring(boundary).trimStart('。', '、', ',', '!', '！')
            if (suffix.isEmpty() || AC_REPORTED_OR_NEGATED_SUFFIX.containsMatchIn(suffix)) continue
            val request = parseNaturalAcCommand(command.body.substring(0, boundary)) ?: continue
            if (request.reply == null) return true
        }
        return false
    }

    private data class ApplianceCommand(val target: String, val category: String, val body: String)

    private fun applianceCommand(phrase: String, devices: List<RemoteControlDeviceInfo>): ApplianceCommand? {
        val knownReferences = devices.map { normalized(it.name) to it.category } +
            CATEGORY_ALIASES.flatMap { (category, names) -> names.map { it to category } }
        val reference = knownReferences.filter { it.first.isNotEmpty() && phrase.startsWith(it.first) }
            .maxByOrNull { it.first.length } ?: return null
        val remainder = phrase.removePrefix(reference.first)
        var body = if (reference.second == "テレビ") remoteTvAddressedBody(remainder)
        else remainder.removePrefix("の").removePrefix("を")
        body = body.removeSuffix("ください").removeSuffix("下さい").removeSuffix("お願いします").removeSuffix("お願い")
        return body.takeIf(String::isNotEmpty)?.let { ApplianceCommand(reference.first, reference.second, it) }
    }

    private fun mentionedCategories(phrase: String): Int =
        CATEGORY_ALIASES.values.count { aliases -> aliases.any { it in phrase } }

    private fun qualifyGenericTarget(original: String, selected: RemoteControlDeviceInfo, devices: List<RemoteControlDeviceInfo>): String? {
        val phrase = commandPhrase(original, devices)
        val generic = CATEGORY_ALIASES[selected.category]?.firstOrNull { alias ->
            phrase.startsWith(alias) && phrase.drop(alias.length).firstOrNull() in listOf('を', 'の')
        } ?: return null
        val named = remoteControlExplicitNamedDeviceIds(phrase, devices)
        if (devices.any { it.id in named && normalized(it.name) != generic }) return null
        return selected.name + phrase.removePrefix(generic)
    }

    private fun unsupportedApplianceCommand(phrase: String, devices: List<RemoteControlDeviceInfo>): Boolean {
        if (nonCommandLanguage(phrase)) return false
        val request = phrase.replaceFirst(IMMEDIATE_APPLIANCE_PREFIX, "")
        val command = applianceCommand(request, devices) ?: return false
        val afterTarget = request.removePrefix(command.target)
        val pairedRequest = afterTarget.takeIf { it.startsWith("と") }?.removePrefix("と")
        val lastCommand = if (pairedRequest == null) command else applianceCommand(pairedRequest, devices) ?: return false
        val remainder = (pairedRequest ?: request).removePrefix(lastCommand.target)
        return (remainder.startsWith("を") || lastCommand.category == "照明" || APPLIANCE_SETTING_START.containsMatchIn(lastCommand.body)) &&
            UNSUPPORTED_COMMAND_END.matches(lastCommand.body)
    }

    private fun nonCommandLanguage(value: String): Boolean =
        value.any { it in "\"'「」『』“”`?？" || it.isISOControl() } || NON_COMMAND_WORDS.any { it in value }

    private fun unsafe(value: String): Boolean = nonCommandLanguage(value) ||
        SCHEDULE_WORDS.any { it in value } || MULTI_OPERATION_WORDS.any { it in value } ||
        Regex("[0-9一二三四五六七八九十百]+(?:回|つ|段階|ずつ)").containsMatchIn(value) ||
        Regex("(?:して|つけて|付けて|点けて|消して|入れて|切って|上げて|下げて|押して|止めて).+(?:して|つけて|付けて|点けて|消して|入れて|切って|上げて|下げて|押して|止めて)").containsMatchIn(value)

    private fun snapshot(devices: List<RemoteControlDeviceInfo>): Map<String, String>? {
        if (devices.any { it.id.isBlank() || it.revision.isBlank() } || devices.map { it.id }.distinct().size != devices.size) return null
        return devices.associate { it.id to it.revision }.toMap()
    }

    private fun normalized(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        .replace("°c", "℃").replace(Regex("\\s+"), "")
    private fun commandPhrase(value: String, devices: List<RemoteControlDeviceInfo>) =
        stripRemoteControlAddress(normalized(value).trimEnd('。', '!', '！'), devices)

    private fun canonicalCommand(text: String, devices: List<RemoteControlDeviceInfo>): String =
        correctAcFanCommandHomophones(
            correctLightingCommandHomophones(text, devices.filter { it.category == "照明" }.map { it.name }),
            devices.filter { it.category == "エアコン" }.map { it.name },
        )

    companion object {
        private const val TTL_MS = 3 * 60 * 1000L
        private const val MAX_REPLIES = 3
        private val LEGACY_DIRECT_TV_LABELS = setOf(
            SonyTvOperation.VOLUME_UP.displayName, SonyTvOperation.VOLUME_DOWN.displayName,
            SonyTvOperation.CHANNEL_UP.displayName, SonyTvOperation.CHANNEL_DOWN.displayName,
        )
        private val DIRECT_TV_LABELS = LEGACY_DIRECT_TV_LABELS + listOf(
            SonyTvOperation.UP, SonyTvOperation.DOWN, SonyTvOperation.LEFT, SonyTvOperation.RIGHT,
            SonyTvOperation.GUIDE, SonyTvOperation.HOME, SonyTvOperation.TERRESTRIAL_DIGITAL,
            SonyTvOperation.HULU, SonyTvOperation.NETFLIX, SonyTvOperation.YOUTUBE, SonyTvOperation.ABEMA,
            SonyTvOperation.U_NEXT, SonyTvOperation.APPS,
        ).map { it.displayName }
        private val CATEGORY_ALIASES = mapOf("照明" to listOf("照明", "ライト", "電気"),
            "テレビ" to REMOTE_TV_TARGET_NAMES, "エアコン" to listOf("エアコン"),
            "扇風機" to listOf("扇風機"), "オーディオ" to listOf("オーディオ"))
        private val SELECTED_VOICE_FILLER = Regex("^(?:えっと|えーと|あのね|あの)[、,]+")
        private val SELECTED_VOICE_REQUEST_END = Regex("(?<=て)(?:ね|ほしい|欲しい|くれ(?:る|ますか|ませんか)?|もらえ(?:る|ますか)|いただけ(?:る|ますか))[?？]?$")
        private val SELECTED_VOICE_POLITE_END = Regex("(?:ください|下さい|お願いします|お願い)$")
        private val CANCELLATIONS = setOf("キャンセル", "取り消し", "取消", "取り消して", "中止", "やめて", "やっぱりやめて", "いいえ", "いえ")
        private val AFFIRMATIVES = setOf("はい", "それでお願いします", "お願いします", "それで", "その機器で")
        private val NON_COMMAND_WORDS = listOf("とは", "意味", "説明", "教えて", "方法", "引用", "翻訳", "例文", "例えば", "仮に", "もし", "場合", "なら", "たら", "とき", "しても", "できる", "可能", "どう", "したい",
            "しない", "しなく", "入れない", "消さない", "つけない", "切らない", "上げない", "下げない", "止めない", "不要")
        private val MULTI_OPERATION_WORDS = listOf("連続", "長押し", "繰り返", "両方", "全部", "すべて", "同時", "それから", "その後", "てから")
        private val SCHEDULE_WORDS = listOf("毎日", "明日", "今夜", "後で", "あとで", "分後", "時間後", "秒後", "時に", "時から", "予約", "タイマー")
        private const val NUMBER = "(?:[0-9]+(?:[.,][0-9]+)?|[〇零一二三四五六七八九十百千]+)"
        private const val SCHEDULE_TIME_EXPRESSION = "(?:(?:$NUMBER(?:時間半|時間|分|秒)){1,3}後(?:に)?|(?:約)?$NUMBER(?:秒|分|時間|日|週間)後(?:に)?|" +
            "(?:(?:午前|午後|朝|昼|夕方|夜)(?:の)?)?${NUMBER}時(?:${NUMBER}分|半)?(?:に|から|頃)?|[0-9]{1,2}:[0-9]{2}(?:に|から|頃)?|" +
            "(?:明後日|明日|今日|毎日)(?:の)?(?:朝|昼|夕方|夜)?(?:の)?(?:に)?|" +
            "(?:今夜|今晩|今朝|後で|あとで)(?:に)?|(?:あと|後)$NUMBER(?:秒|分|時間|日)で)"
        private val SCHEDULE_TIME = Regex(SCHEDULE_TIME_EXPRESSION)
        private val SCHEDULE_PREFIX = Regex("^(?:$SCHEDULE_TIME_EXPRESSION)+[、,]?")
        private val DELAY_MINUTES_PREFIX = Regex("^([0-9]{1,4})分後(?:に)?[、,]?")
        private val COUNTDOWN_MINUTES_PREFIX = Regex("^([0-9]{1,4})分(?:経|た)ったら")
        private val SCHEDULED_OFF_COMMAND = Regex(
            "(?:電源を?)?(?:(?:オフ|off)(?:に(?:して(?:おいて)?|しといて)?)?|" +
                "消灯(?:(?:に)?して(?:おいて)?|にしといて)?|(?:消して|切って|落として)(?:おいて)?)$",
        )
        private val SCHEDULED_ON_COMMAND = Regex(
            "(?:電源を?)?(?:(?:オン|on)(?:に(?:して(?:おいて)?|しといて)?)?|" +
                "点灯(?:(?:に)?して(?:おいて)?|にしといて)?|(?:つけて|付けて|点けて|入れて)(?:おいて)?)$",
        )
        private val SCHEDULED_FULL_ON_COMMAND = Regex("(?:全灯|全点灯)(?:(?:に)?して(?:おいて)?|にしといて)?$")
        private val SCHEDULED_ACTION_END = Regex("(?:オン|点灯|全灯|オフ|off|消灯|停止|設定しておいて)$")
        private const val POWER = "(?:(?:電源を?)?(?:入れて|切って|つけて|付けて|点けて|消して)|停止して|止めて)"
        private val LIGHT_COMMAND = Regex("(?:$POWER|点灯して|消灯して|全灯して|普段の明るさで点灯して|(?:点灯|消灯|全灯|全点灯|普段|常夜灯|オン|on|オフ|off)にして|(?:明るく|暗く)して|明るさを(?:上げて|下げて))")
        private val TV_COMMAND = Regex("(?:$POWER|(?:音量|チャンネル)を(?:上げて|下げて)|(?:消音|ミュート)にして|(?:ホーム|戻る|電源)を押して)")
        private val AC_COMMAND = Regex("(?:$POWER|運転して|(?:冷房|暖房|除湿|自動|送風)(?:[0-9]{2}(?:\\.[05])?(?:℃|度))?(?:[、,]?(?:風量)?(?:自動|しずか|静か|微風|弱|強|パワフル)(?:で)?)?(?:にして|に設定して|で運転して|運転して|$AC_MODE_POWER_ON)|温度を[0-9]{2}(?:\\.[05])?(?:℃|度)にして|風量を(?:自動|しずか|静か|微風|弱|強|パワフル)にして)")
        private val AC_MODE_ONLY = Regex("(冷房|暖房|除湿|自動|送風)(?:にして|に設定して|で(?:運転して)?|運転して|を?つけて|$AC_MODE_POWER_ON)")
        private val AC_STOP_ONLY =
            Regex("(?:(?:電源を?)?(?:切って|消して|(?:オフ|off)(?:にして|に設定して))|停止(?:して|にして)|止めて)")
        private val AC_TIMER_REQUEST = Regex("(?:.*(?:タイマー|予約).*(?:して|セット|お願い|に|で|解除|取消)|.*(?:時間後|分後|時に).*(?:止めて|切って|つけて|して))")
        private val AC_UNPARSED_REQUEST = Regex(".*(?:に(?:設定|変更)?して|で運転して|上げて|下げて|強めて|弱めて|涼しくして|暖かくして|切り替えて|変えて|押して|にしておいて|にしといて|切って|止めて|消して|つけて|入れて)")
        private val AC_FAN_REQUEST = Regex("^(?:風の強さ|風量|風力|風速|ファン|風(?!向)).+")
        private val AC_IMPERATIVE_END = Regex("に(?:設定|変更)?して|で運転して|つけて|付けて|点けて|入れて|切って|止めて|消して|上げて|下げて|強めて|弱めて|大きくして|小さくして")
        private val AC_REPORTED_OR_NEGATED_SUFFIX = Regex("^(?:と|って|も|いい|よい|良い|ほしくない|欲しくない|ない|い(?:る|た|ます|ました|ません|ない)|あ(?:る|った|ります|りました)|お(?:いた|きました|らず))")
        private val FAN_COMMAND = Regex("(?:$POWER|風量を(?:上げて|下げて))")
        private val AUDIO_COMMAND = Regex("(?:$POWER|再生して|停止して|音量を(?:上げて|下げて))")
        private val SETTING_REPLY = Regex("(?:(?:冷房|暖房|除湿|自動|送風)(?:[0-9]{2}(?:\\.[05])?(?:℃|度))?(?:[、,]?(?:風量)?(?:自動|しずか|静か|微風|弱|強|パワフル))?|(?:温度)?[0-9]{2}(?:\\.[05])?(?:℃|度)|(?:風量)?(?:自動|しずか|静か|微風|弱|強|パワフル))")
        private val APPLIANCE_SETTING_START = Regex("^(?:電源|音量|チャンネル|入力|明るさ|(?:設定)?温度|風量|風向き?|タイマー)(?:を|は)")
        private val UNSUPPORTED_COMMAND_END = Regex(
            ".*(?:にして|に設定して|押して|を送って|運転して|点灯して|消灯して|全灯して|切り替えて|変えて|" +
                "つけて|付けて|点けて|消して|入れて|切って|止めて|停止して|上げて|下げて|明るくして|暗くして|長押しして|予約して)",
        )
    }
}

/** Shared candidate extraction for chat, final ASR/live turns and dispatch revalidation. */
internal fun layaApplianceIntent(text: String, devices: List<RemoteControlDeviceInfo>): LayaApplianceIntent? =
    LayaIntentResolver.appliance(text, devices.map { LayaIntentTarget(it.id, it.name, it.category, it.revision) })


/**
 * LIR-03/04 boundary: a model's DEVICE_ACTION classification is not target/action evidence.
 * Rebuild a recovered route from its raw utterance and current registered catalog. Null means
 * the request is outside this bounded recovery path; false must never enter a model/actuator.
 */
internal fun layaRecoveredRouteMatches(
    route: RemoteControlConversationRoute.Operation,
    devices: List<RemoteControlDeviceInfo>,
    nowMs: Long,
): Boolean? {
    return when (layaApplianceIntent(route.originalCommand, devices)) {
        null -> null
        LayaApplianceIntent.NeedsTarget -> false
        is LayaApplianceIntent.Proposed -> {
            val fresh = RemoteControlConversationPolicy().route(route.originalCommand, devices, nowMs = nowMs)
                as? RemoteControlConversationRoute.Operation ?: return false
            route == fresh && (fresh.directLightingButton != null || fresh.directTvButton != null)
        }
    }
}
