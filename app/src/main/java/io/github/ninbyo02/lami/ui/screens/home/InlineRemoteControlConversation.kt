package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.infrared.InfraredTransmitSnapshot
import io.github.ninbyo02.lami.infrared.InfraredTransmitSource
import io.github.ninbyo02.lami.infrared.NatureCloudAcFixedButton
import io.github.ninbyo02.lami.infrared.PanasonicLightingOperation
import io.github.ninbyo02.lami.infrared.RemoteChatPermissionMode
import io.github.ninbyo02.lami.infrared.RemoteControlActionInfo
import io.github.ninbyo02.lami.infrared.RemoteControlApi
import io.github.ninbyo02.lami.infrared.RemoteControlCatalogResult
import io.github.ninbyo02.lami.infrared.RemoteControlDeviceInfo
import io.github.ninbyo02.lami.infrared.RemoteControlSemanticKind
import io.github.ninbyo02.lami.infrared.RemoteControlStatus
import io.github.ninbyo02.lami.infrared.isDailyRemoteChatAction
import io.github.ninbyo02.lami.infrared.newRemoteControlRequestId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class InlineRemoteControlMessagePorts(
    val insertUser: suspend (chatId: Int, text: String) -> Unit,
    val insertAssistant: suspend (chatId: Int, text: String, sourceSummary: String) -> Int,
    val updateAssistant: suspend (messageId: Int, text: String, sourceSummary: String) -> Unit,
)

internal data class InlineRemoteControlState(
    val busy: Boolean = false,
    val currentMessageId: Int? = null,
    val chatId: Int? = null,
    val active: Boolean = false,
    val card: InlineRemoteControlCardMetadata? = null,
    val message: String? = null,
    val sparkConfirmation: SparkLightingConfirmation? = null,
    val remoteConfirmation: RemoteChatConfirmation? = null,
    val lightingAutoCalibration: Boolean = false,
)

internal data class SparkLightingConfirmation(
    val id: String,
    val deviceName: String,
    val operationLabel: String,
    val source: InfraredTransmitSource,
    val sourceLabel: String,
    val acknowledgment: String,
    val operation: SparkLightingOperation,
    val channel: Int? = null,
    val rememberLabel: String = "次回からこの操作は確認なしで実行",
    val canRememberApproval: Boolean = operation.canRememberApproval,
) {
    val notice: String? get() = operation.confirmationNotice
    val buttonLabel: String get() = if (operation == SparkLightingOperation.CHANNEL_CONFIRM && channel != null)
        "CH${channel}の設定信号を送る" else "${operation.label}信号を送る"
}

internal enum class SparkLightingOperation(
    operation: PanasonicLightingOperation,
    val requestDescription: String,
    val semanticKind: RemoteControlSemanticKind = RemoteControlSemanticKind.COMMAND,
    val confirmationNotice: String? = null,
) {
    FULL_ON(PanasonicLightingOperation.FULL_ON, "照明を全灯にする"),
    PREFERRED_ON(PanasonicLightingOperation.PREFERRED_ON, "照明を普段の明るさで点灯する"),
    OFF(PanasonicLightingOperation.OFF, "照明を消灯する"),
    NIGHT_LIGHT(PanasonicLightingOperation.NIGHT_LIGHT, "照明を常夜灯にする"),
    BRIGHTER(PanasonicLightingOperation.BRIGHTER, "照明を1段階明るくする"),
    DIMMER(PanasonicLightingOperation.DIMMER, "照明を1段階暗くする"),
    SLEEP_30(
        PanasonicLightingOperation.SLEEP_30, "おやすみ30分の設定と解除を切り替える",
        RemoteControlSemanticKind.TOGGLE,
        "同じボタンで、おやすみ30分の設定と解除を切り替えます。現在の設定は確認できません。",
    ),
    CHANNEL_CONFIRM(
        PanasonicLightingOperation.CHANNEL_CONFIRM, "照明本体の受信チャンネル設定信号を送る",
        RemoteControlSemanticKind.CONFIGURATION,
        "照明本体の受信設定を変更する信号です。元のリモコンと同じCHを指定してください。",
    );

    val label = operation.label
    val canRememberApproval: Boolean get() = semanticKind == RemoteControlSemanticKind.COMMAND
    private val catalogLabels = (1..3).map { "$label / CH$it" }.toSet()

    fun matchesCatalogLabel(semanticLabel: String?, channel: Int?): Boolean =
        if (channel != null) semanticLabel == "$label / CH$channel" else semanticLabel?.let(catalogLabels::contains) == true
}

/**
 * A separate, explicitly routed job. No database history is interpreted as a new request, and
 * this job must never be registered as a previous ordinary generation in the shared model lease.
 */
internal class InlineRemoteControlConversation(
    private val scope: CoroutineScope,
    private val apiFactory: (() -> Boolean) -> RemoteControlApi,
    private val newModel: () -> RemoteControlChatModel,
    private val messages: InlineRemoteControlMessagePorts,
    private val policy: RemoteControlConversationPolicy = RemoteControlConversationPolicy(),
    private val isForeground: () -> Boolean = { true },
    private val isChatCurrent: (Int) -> Boolean = { true },
    private val clock: () -> Long = System::currentTimeMillis,
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val sparkConfirmationTimeoutMs: Long = 60_000,
    private val permissions: RemoteChatPermissions? = null,
    private val scheduledLightingOff: ScheduledLightingOff? = null,
    private val lightingPercentStore: LightingPercentStore? = null,
    private val lightingLuxMeterFactory: (() -> LightingLuxMeter)? = null,
    private val roomTemperature: suspend () -> RoomTemperatureReply = {
        RoomTemperatureReply("室温を取得できませんでした。Nature Homeの連携設定を確認してください。", false)
    },
    private val roomHumidity: suspend () -> RoomSensorReply = {
        RoomSensorReply("湿度を取得できませんでした。Nature Homeの連携設定を確認してください。", false)
    },
    private val currentLocation: suspend () -> CurrentLocationReply = {
        CurrentLocationReply("現在地を取得できませんでした。端末の位置情報とアプリの権限を確認してください。", false)
    },
    private val gpsLocation: suspend () -> CurrentLocationReply = {
        CurrentLocationReply("GPSの位置情報を取得できませんでした。正確な位置情報の許可とGPSの受信状態を確認してください。", false)
    },
    private val chatTimers: ChatTimers? = null,
    private val newIntentReviewModel: () -> RemoteControlChatModel? = { null },
) {
    private val lightingCalibration = LightingPercentCalibration(lightingPercentStore)
    private val monitor = Any()
    private val open = AtomicBoolean(true)
    private val foreground = AtomicBoolean(true)
    private val mutableState = MutableStateFlow(InlineRemoteControlState())
    val state = mutableState.asStateFlow()
    private var session: Session? = null

    /** Optional independent entry. ChatScreen can instead synchronously route using its fresh cache. */
    suspend fun route(text: String, hasAttachments: Boolean = false): RemoteControlConversationRoute {
        if (chatTimerRequest(text) != null) return synchronized(policy) { policy.route(text, emptyList(), hasAttachments, clock()) }
        val catalog = withContext(Dispatchers.IO) { apiFactory { false }.catalog() }
        val route = synchronized(policy) { policy.route(text, catalog.devices, hasAttachments, clock()) }
        if (!catalog.ok && route is RemoteControlConversationRoute.Operation) {
            synchronized(policy) { policy.clear() }
            return RemoteControlConversationRoute.Reply("登録した家電を読み取れません。登録内容を確認して、もう一度指示してください。送信は行っていません。")
        }
        return route
    }

    /** False means no inline job started. A non-Chat route must never fall back to ordinary inference. */
    fun submit(route: RemoteControlConversationRoute, text: String, chatId: Int,
        beforeOperation: suspend () -> String? = { null }): Boolean {
        if (route is RemoteControlConversationRoute.Chat) return false
        val modelFactory: (() -> RemoteControlChatModel)? = when {
            route is RemoteControlConversationRoute.Reply && route.intentReview != null ->
                { { newIntentReviewModel() ?: error("Local intent review is disabled or unavailable") } }
            route is RemoteControlConversationRoute.Operation &&
                route.directAcMode == null && route.directTvButton == null && route.directLightingBrightness == null && route.directLightingPercent == null && route.directLightingButton == null -> newModel
            else -> null
        }
        return startRequest(route, text, chatId, modelFactory, beforeOperation = beforeOperation)
    }

    /** Accept the chat turn before checking whether it can reach the lighting confirmation. */
    fun submitSparkLighting(
        text: String,
        chatId: Int,
        operation: SparkLightingOperation,
        transmitSnapshot: () -> InfraredTransmitSnapshot,
        confirmationBlockReason: suspend () -> String? = { null },
        isDirectExecutionAllowed: (SparkLightingApprovalTarget) -> Boolean = { false },
        allowDirectExecution: (SparkLightingApprovalTarget) -> Boolean = { false },
        deviceName: String? = null,
        channel: Int? = null,
        newConfirmationModel: (() -> RemoteControlChatModel)? = null,
    ): Boolean = startRequest(
        null, text, chatId, newConfirmationModel ?: newModel,
        SparkLightingRequest(
            operation, transmitSnapshot, confirmationBlockReason, isDirectExecutionAllowed, allowDirectExecution, deviceName, channel,
        ),
    )

    /** Accept only the specific proposal visible in this chat, once and before expiry. */
    fun confirmSparkLighting(
        chatId: Int,
        confirmationId: String,
        rememberApproval: Boolean = false,
    ): Boolean = confirmRemoteOperation(chatId, confirmationId, rememberApproval)

    fun confirmRemoteOperation(chatId: Int, confirmationId: String, rememberApproval: Boolean = false): Boolean = synchronized(monitor) {
        val current = session ?: return@synchronized false
        val pending = current.sparkPending ?: return@synchronized false
        if (chatId != current.chatId || pending.id != confirmationId ||
            elapsedMs() >= pending.deadlineMs || !valid(current)) return@synchronized false
        current.sparkPending = null
        mutableState.value = mutableState.value.copy(sparkConfirmation = null, remoteConfirmation = null)
        pending.accepted.complete(rememberApproval && pending.canRemember)
    }

    private fun startRequest(
        route: RemoteControlConversationRoute?,
        text: String,
        chatId: Int,
        modelFactory: (() -> RemoteControlChatModel)?,
        sparkLighting: SparkLightingRequest? = null,
        beforeOperation: suspend () -> String? = { null },
    ): Boolean {
        synchronized(monitor) {
            if (session != null || !open.get() || !foreground.get() || !isForeground() || !isChatCurrent(chatId) ||
                scope.coroutineContext[Job]?.isActive == false) return false
            // Capture this tap's selected backend/model before any suspension or settings change.
            val preparedModel = modelFactory?.let { factory ->
                try { Result.success(factory()) }
                catch (error: Exception) { Result.failure(error) }
            }
            val next = Session(chatId, route, text, preparedModel, sparkLighting, beforeOperation)
            session = next
            mutableState.value = InlineRemoteControlState(busy = true, chatId = chatId, active = true,
                card = initialCard(next), message = next.initialMessage)
            // Once accepted, start the chat persistence even if the user immediately exits Home.
            val start = if (sparkLighting == null) CoroutineStart.LAZY else CoroutineStart.UNDISPATCHED
            val job = scope.launch(start = start) { run(next) }
            next.job = job
            job.invokeOnCompletion {
                next.valid.set(false)
                synchronized(monitor) {
                    if (session === next) {
                        session = null
                        mutableState.value = mutableState.value.copy(busy = false, active = false, sparkConfirmation = null, remoteConfirmation = null,
                            lightingAutoCalibration = false)
                    }
                }
            }
            if (start == CoroutineStart.LAZY) job.start()
            return true
        }
    }

    fun cancel() {
        val current = synchronized(monitor) {
            session?.also {
                it.valid.set(false)
                it.sparkPending = null
                val terminal = it.completedResult.get() ?: cancelled(it)
                mutableState.value = mutableState.value.copy(active = false, card = terminal.first, message = terminal.second,
                    sparkConfirmation = null, remoteConfirmation = null)
            }
        }
        synchronized(policy) { policy.clear() }
        current?.job?.cancel()
    }

    fun onBackground() { foreground.set(false); cancel() }
    fun onForeground() { foreground.set(true) }
    fun onChatChanged(chatId: Int?) {
        synchronized(policy) { policy.clear() }
        if (synchronized(monitor) { session?.chatId?.let { it != chatId } == true }) cancel()
    }
    fun close() { open.set(false); cancel() }

    private suspend fun run(current: Session) {
        var terminal: Pair<InlineRemoteControlCardMetadata, String>? = null
        try {
            val initial = initialCard(current)
            suspend fun persistInitialMessages() {
                messages.insertUser(current.chatId, current.text)
                if (current.sparkLighting == null) ensureActive(current)
                val messageId = messages.insertAssistant(
                    current.chatId, current.initialMessage, inlineRemoteControlSourceSummary(initial),
                )
                require(messageId > 0) { "Assistant persistence did not return a row identifier" }
                current.messageId = messageId
            }
            if (current.sparkLighting == null) persistInitialMessages()
            else withContext(NonCancellable + Dispatchers.IO) { persistInitialMessages() }
            ensureActive(current)
            publish(current, initial, current.initialMessage)
            ensureActive(current)
            terminal = when (val route = current.route) {
                null -> operateSparkLighting(current, checkNotNull(current.sparkLighting))
                is RemoteControlConversationRoute.Reply -> reviewIntent(current, route)
                is RemoteControlConversationRoute.ScheduleLightingOff -> scheduleLightingOff(current, route)
                is RemoteControlConversationRoute.Timer -> withContext(Dispatchers.IO) {
                    val status = if (route.request is ChatTimerRequest.CancelLighting) {
                        if (!valid(current)) throw CancellationException("Reservation cancellation was interrupted")
                        scheduledLightingOff?.cancelReservations(route.request) ?: CountdownStatusResult(ChatTimerOutcome(
                            false, "利用できません", "照明の予約を確認できませんでした。取り消しは行っていません。"))
                    } else (route.request as? ChatTimerRequest.Status)?.let {
                        countdownStatus(it.target, chatTimers, scheduledLightingOff, lightingOperation = it.lightingOperation)
                    }
                    val reply = status?.outcome ?: chatTimers?.execute(route.request) { valid(current) }
                        ?: ChatTimerOutcome(false, "利用できません", "タイマーを利用できません。開始していません。")
                    val result = InlineRemoteControlCardMetadata(
                        if (reply.success) InlineRemoteControlPhase.COMPLETED else InlineRemoteControlPhase.FAILED,
                        reply.status, timer = status?.lightingId == null, chatTimerId = reply.timerId,
                        scheduledLightingOffId = status?.lightingId,
                        lightingCancellation = route.request is ChatTimerRequest.CancelLighting) to reply.message
                    current.completedResult.set(result)
                    result
                }
                is RemoteControlConversationRoute.CurrentLocation, is RemoteControlConversationRoute.GpsLocation -> {
                    val reply = if (route is RemoteControlConversationRoute.GpsLocation) gpsLocation() else currentLocation()
                    ensureActive(current)
                    sensorCard(current, if (reply.success) InlineRemoteControlPhase.COMPLETED else InlineRemoteControlPhase.FAILED,
                        reply.status) to reply.message
                }
                is RemoteControlConversationRoute.RoomTemperature, is RemoteControlConversationRoute.RoomHumidity -> {
                    val reply = if (route is RemoteControlConversationRoute.RoomHumidity) roomHumidity() else roomTemperature()
                    ensureActive(current)
                    sensorCard(current,
                        if (reply.success) InlineRemoteControlPhase.COMPLETED else InlineRemoteControlPhase.FAILED,
                        if (reply.success) "取得済み" else "取得できませんでした") to reply.message
                }
                is RemoteControlConversationRoute.Operation -> {
                    val blocked = current.beforeOperation()
                    ensureActive(current)
                    if (blocked != null) noSend(blocked) else operate(current, route)
                }
                is RemoteControlConversationRoute.Chat -> error("Ordinary chat cannot enter the remote controller")
            }
            ensureActive(current)
        } catch (_: CancellationException) {
            terminal = current.completedResult.get() ?: cancelled(current)
        } catch (_: Exception) {
            terminal = current.completedResult.get() ?: if (current.route is RemoteControlConversationRoute.Timer)
                InlineRemoteControlCardMetadata(InlineRemoteControlPhase.FAILED, "確認できませんでした", timer = true) to
                    "タイマー操作を完了できませんでした。タイマーの状態を確認してください。"
            else if (current.route is RemoteControlConversationRoute.CurrentLocation || current.route is RemoteControlConversationRoute.GpsLocation)
                sensorCard(current, InlineRemoteControlPhase.FAILED, "取得できませんでした") to
                    "現在地を取得できませんでした。端末の位置情報とアプリの権限を確認してください。"
            else if (current.sensorLabel != null)
                sensorCard(current, InlineRemoteControlPhase.FAILED, "取得できませんでした") to
                    "${current.sensorLabel}を取得できませんでした。通信とNature Homeの連携設定を確認してください。"
            else if (current.writeStarted.get()) InlineRemoteControlCardMetadata(
                InlineRemoteControlPhase.UNKNOWN, "送信結果未確認", writeAttempted = true) to
                "送信結果を確認できません。家電の反応を確認してください。自動では再送しません。"
            else InlineRemoteControlCardMetadata(InlineRemoteControlPhase.FAILED, "送信なし") to
                "家電操作を完了できませんでした。登録内容とモデルの設定を確認してください。送信は行っていません。"
        } finally {
            val result = if (!valid(current)) current.completedResult.get() ?: cancelled(current)
                else terminal ?: current.completedResult.get() ?: cancelled(current)
            current.valid.set(false)
            publish(current, result.first, result.second, active = false)
            // A cancelled native call can complete late. Only our neutral cancellation, never its
            // late result, reaches the row. Persistence/cleanup must drain before another request.
            withContext(NonCancellable) {
                current.messageId?.let { id ->
                    try { messages.updateAssistant(id, result.second, inlineRemoteControlSourceSummary(result.first)) }
                    catch (_: Exception) { /* A historical WORKING row renders as interrupted, never resumed. */ }
                }
            }
        }
    }

    /** Read-only local review, never a tool plan or an acceptance/approval continuation. */
    private suspend fun reviewIntent(
        current: Session,
        route: RemoteControlConversationRoute.Reply,
    ): Pair<InlineRemoteControlCardMetadata, String> {
        val fallback = InlineRemoteControlCardMetadata(InlineRemoteControlPhase.COMPLETED, "送信なし") to route.message
        val request = route.intentReview ?: return fallback
        val model = current.model?.getOrNull() ?: return fallback
        if (request.original != current.text.trim()) return fallback
        suspend fun stillCurrent(): Boolean {
            val fresh = withContext(Dispatchers.IO) { apiFactory { false }.catalog() }
            ensureActive(current)
            val verified = if (fresh.ok) RemoteControlConversationPolicy().route(current.text, fresh.devices, nowMs = clock()) else null
            return (verified as? RemoteControlConversationRoute.Reply)?.intentReview == request
        }
        return try {
            if (!stillCurrent()) return fallback
            val candidate = RemoteControlChatModelLease.run {
                try {
                    ensureActive(current)
                    if (!stillCurrent()) return@run null
                    withTimeoutOrNull(8_000) { request.select(model.generate(request.prompt())) }
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) { model.finishSession() }
                }
            } ?: return fallback
            ensureActive(current)
            if (!stillCurrent()) return fallback
            InlineRemoteControlCardMetadata(InlineRemoteControlPhase.QUESTION, "確認が必要・送信なし") to request.clarification(candidate)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // No cloud fallback or execution. Keep the existing deterministic no-send reply.
            fallback
        }
    }

    private suspend fun scheduleLightingOff(
        current: Session,
        route: RemoteControlConversationRoute.ScheduleLightingOff,
    ): Pair<InlineRemoteControlCardMetadata, String> {
        val scheduler = scheduledLightingOff ?: return noReservation("照明予約を利用できません。")
        val job = currentCoroutineContext()[Job]
        val active = { valid(current) && job?.isActive != false }
        val plan = withContext(Dispatchers.IO) {
            if (route.atEpochMs != null) scheduler.prepareAt(route.atEpochMs, route.deviceId, route.actionId, route.expectedRevision, route.operation)
            else scheduler.prepare(route.delayMinutes, route.deviceId, route.actionId, route.expectedRevision, route.operation)
        }.getOrElse { return reservationFailure(it) }
        ensureActive(current)
        val time = formatScheduledLightingOffTime(plan.triggerAtEpochMs)
        if (plan.requiresConfirmation && awaitApproval(current, active,
                remote = RemoteChatConfirmation(current.requestId, plan.deviceName, "${time}に${plan.operation.label}を予約")) == null
        ) return noReservation("予約の確認を完了できませんでした。")
        ensureActive(current)

        // Save the link before arming the alarm so a process restart can still find and cancel it.
        val registration = InlineRemoteControlCardMetadata(
            InlineRemoteControlPhase.WORKING, "予約を登録中", scheduledLightingOffId = plan.id,
        )
        messages.updateAssistant(checkNotNull(current.messageId), "${plan.operation.label}予約を登録しています…",
            inlineRemoteControlSourceSummary(registration))
        ensureActive(current)
        return withContext(NonCancellable + Dispatchers.IO) {
            val terminal = scheduler.schedule(plan, isActive = active).fold(
                onSuccess = { record ->
                    InlineRemoteControlCardMetadata(
                        InlineRemoteControlPhase.COMPLETED, "予約済み", scheduledLightingOffId = record.id,
                    ) to "「${record.deviceName}」の${record.operation.label}を${formatScheduledLightingOffTime(record.triggerAtEpochMs)}に予約しました。"
                },
                onFailure = ::reservationFailure,
            )
            current.completedResult.set(terminal)
            terminal
        }
    }

    private fun reservationFailure(error: Throwable): Pair<InlineRemoteControlCardMetadata, String> =
        if (error is ScheduledLightingOffPermissionRequired) {
            InlineRemoteControlCardMetadata(InlineRemoteControlPhase.FAILED, INLINE_ALARM_PERMISSION_STATUS) to
                "Androidで正確なアラームを許可してから、もう一度指示してください。予約していません。"
        } else noReservation(error.message?.take(200) ?: "照明予約を登録できませんでした。")

    private fun noReservation(message: String): Pair<InlineRemoteControlCardMetadata, String> =
        InlineRemoteControlCardMetadata(InlineRemoteControlPhase.FAILED, "予約なし") to "$message\n予約していません。"

    private suspend fun operateSparkLighting(
        current: Session,
        request: SparkLightingRequest,
    ): Pair<InlineRemoteControlCardMetadata, String> {
        val blockReason = request.confirmationBlockReason()
        ensureActive(current)
        if (blockReason != null) return noSend(blockReason)
        val operation = request.operation
        val configurationChannel = if (operation == SparkLightingOperation.CHANNEL_CONFIRM) {
            request.channel?.takeIf { it in 1..3 }
                ?: return noSend("チャンネル確定にはCH1・CH2・CH3のいずれかを指定してください。")
        } else null
        val requestJob = currentCoroutineContext()[Job]
        val active = { valid(current) && requestJob?.isActive != false }
        val api = apiFactory(active)
        val snapshot = withContext(Dispatchers.IO) { request.transmitSnapshot() }
        if (snapshot.source != InfraredTransmitSource.NATURE_REMO || snapshot.remoEndpoint == null) {
            return noSend("Nature Remoを送信元に選び、接続先を設定してください。")
        }
        val catalog = withContext(Dispatchers.IO) {
            if (configurationChannel == null) api.catalog(snapshot)
            else api.catalogLightingChannelConfiguration(snapshot, configurationChannel)
        }
        ensureActive(current)
        val lights = catalog.devices.filter {
            it.category == "照明" && (request.deviceName == null || it.name == request.deviceName)
        }
        if (catalog.ok && lights.size > 1) {
            return noSend("どの照明ですか？機器名と操作を指定してください。")
        }
        val lighting = lights.singleOrNull()
        val action = lighting?.let { device ->
            device.actions.singleOrNull {
                it.canSend && it.semantic.kind == operation.semanticKind &&
                    operation.matchesCatalogLabel(it.semantic.label, configurationChannel) && it.deviceRevision == device.revision
            }
        }
        if (!catalog.ok || lighting == null || action == null) {
            if (configurationChannel != null) {
                return noSend("送信できる登録済みのCH${configurationChannel}設定信号が1件に特定できません。照明のチャンネル設定を確認してください。")
            }
            return noSend("送信できる登録済みの照明と${operation.label}操作を1件に特定できません。照明の登録とNature Remoの設定を確認してください。")
        }
        val target = SparkLightingApprovalTarget(
            lighting.id, action.id, lighting.revision, lighting.name, checkNotNull(action.semantic.label),
        )
        val permissionMode = withContext(Dispatchers.IO) {
            runCatching { permissions?.read(lighting.id, lighting.revision) }
        }.getOrElse { return noSend("家電操作の許可を読み込めませんでした。") }
        if (permissionMode == RemoteChatPermissionMode.OFF) return noSend("「${lighting.name}」のチャット操作はオフです。")
        val model = current.model?.getOrNull() ?: return noSend("照明の受付・報告用モデルを利用できません。")
        val daily = operation.canRememberApproval && (permissions == null || isDailyRemoteChatAction(lighting, action))
        val legacyAllowed = operation.canRememberApproval && permissionMode == null &&
            withContext(Dispatchers.IO) { request.isDirectAllowed(target) }
        val direct = legacyAllowed || (daily && permissionMode == RemoteChatPermissionMode.DAILY)
        val permissionIsCurrent = {
            (permissions?.isCurrent(lighting, permissionMode) != false) && (!legacyAllowed || request.isDirectAllowed(target))
        }
        return RemoteControlChatModelLease.run {
            try {
                val rememberApproval = if (direct) false else {
                    val acknowledgment = generateSparkLightingAcknowledgment(operation, { model.generateReply(it) }, active)
                    val confirmation = SparkLightingConfirmation(
                        current.requestId, target.deviceName, target.operationLabel, snapshot.source, "Nature Remo",
                        acknowledgment, operation, configurationChannel,
                        rememberLabel = if (permissions == null) "次回からこの操作は確認なしで実行" else "このリモコンの日常操作をチャットでも許可",
                        canRememberApproval = daily && permissionMode == null,
                    )
                    awaitSparkApproval(current, confirmation, active)
                        ?: return@run noSend("送信の確認が期限切れです。")
                }
                ensureActive(current)
                // The captured revision includes the signal and Nature Remo destination. The API
                // checks it again under its existing transmission lock and never retries the send.
                var approvalSaved = true
                val outcome = withContext(NonCancellable + Dispatchers.IO) {
                    if (!active()) return@withContext null
                    if (!permissionIsCurrent()) {
                        current.completedResult.set(noSend("この操作の事前許可が解除されました。もう一度指示してください。"))
                        return@withContext null
                    }
                    if (!active()) return@withContext null
                    lightingCalibration.invalidate(lighting.id)
                    current.writeStarted.set(true)
                    publish(current, working(writeAttempted = true), "Nature Remoへ送信しています…")
                    val executor = apiFactory { active() && permissionIsCurrent() }
                    val result = if (configurationChannel == null) {
                        executor.press(target.deviceId, target.actionId, current.requestId, target.deviceRevision)
                    } else {
                        executor.pressLightingChannelConfiguration(
                            target.deviceId, target.actionId, current.requestId, target.deviceRevision, configurationChannel,
                        )
                    }
                    val sentOutcome = if (result.ok && result.emitted) {
                        val sent = RemoteControlChatOutcome(
                            "Nature Remoが${operation.label}の送信要求を受け付けました。",
                            current.requestId, 0, writeAttempted = true, emitted = true,
                            statusLabel = INLINE_REMO_ACCEPTED_STATUS,
                            deliveryStatus = result.status,
                            executionSummary = RemoteControlExecutionSummary(
                                lighting.name, operation.label, remoAccepted = true, sparkLightingOperation = operation,
                                lightingChannel = configurationChannel,
                            ),
                        )
                        val card = InlineRemoteControlCardMetadata(
                            InlineRemoteControlPhase.COMPLETED, sent.statusLabel, writeAttempted = true, emitted = true,
                            remoReceipt = when (operation) {
                                SparkLightingOperation.SLEEP_30 -> InlineRemoteControlRemoReceipt.TIMER_TOGGLE
                                SparkLightingOperation.CHANNEL_CONFIRM -> InlineRemoteControlRemoReceipt.CHANNEL_SETUP
                                else -> InlineRemoteControlRemoReceipt.ACCEPTED
                            },
                        )
                        current.completedResult.set(card to fallbackRemoteControlConversationReply(sent))
                        sent
                    } else {
                        val terminal = if (result.emitted || result.status == RemoteControlStatus.INDETERMINATE) {
                            InlineRemoteControlCardMetadata(InlineRemoteControlPhase.UNKNOWN, "Nature Remoの結果未確認",
                                writeAttempted = true, emitted = result.emitted) to
                                if (result.status == RemoteControlStatus.INDETERMINATE) result.message
                                else "Nature Remoの受理を確認できませんでした。家電の反応を確認してください。自動再送は行いません。"
                        } else noSend("送信条件が変わったか、Nature Remoの送信を開始できませんでした。")
                        current.completedResult.set(terminal)
                        null
                    }
                    if (rememberApproval && (sentOutcome != null ||
                            (permissions == null && result.status != RemoteControlStatus.CONFLICT))) {
                        approvalSaved = active() &&
                            api.catalog(snapshot).let { latest ->
                                latest.ok && latest.devices.any { device ->
                                    device.id == target.deviceId && device.revision == target.deviceRevision &&
                                        device.actions.any { it.id == target.actionId && it.canSend }
                                }
                            } && active() && (permissions?.allowDaily?.invoke(lighting.id, lighting.revision)
                                ?: request.rememberDirectApproval(target))
                    }
                    sentOutcome
                }
                ensureActive(current)
                val completed = checkNotNull(current.completedResult.get())
                val approvalNotice = if (approvalSaved) "" else "\n次回から確認を省く許可は保存できませんでした。"
                if (outcome == null) return@run completed.first to (completed.second + approvalNotice)
                publish(current, completed.first, "Nature Remoが受理しました。返答を準備しています…")
                val reply = generateRemoteControlConversationReply(outcome, { model.generateReply(it) }, active)
                completed.first to (reply.message + approvalNotice)
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { model.finishSession() }
            }
        }
    }

    private suspend fun awaitSparkApproval(
        current: Session,
        confirmation: SparkLightingConfirmation,
        active: () -> Boolean,
    ): Boolean? = awaitApproval(current, active, spark = confirmation)

    private suspend fun awaitApproval(
        current: Session,
        active: () -> Boolean,
        spark: SparkLightingConfirmation? = null,
        remote: RemoteChatConfirmation? = null,
    ): Boolean? = withTimeoutOrNull(sparkConfirmationTimeoutMs) {
        val pending = SparkPending(current.requestId, spark?.canRememberApproval == true, elapsedMs() + sparkConfirmationTimeoutMs)
        val prompt = if (spark == null) checkNotNull(remote).let {
            listOfNotNull("${it.deviceName}の${it.operationLabel}を確認してください。", it.notice).joinToString("\n")
        }
        else buildString {
            append("${spark.acknowledgment}\n${spark.deviceName}の「${spark.operationLabel}」をNature Remoから送信します。")
            spark.notice?.let { append("\n"); append(it) }
        }
        synchronized(monitor) {
            if (!active()) throw CancellationException("Inline remote confirmation is no longer active")
            current.sparkPending = pending
            mutableState.value = mutableState.value.copy(
                card = InlineRemoteControlCardMetadata(InlineRemoteControlPhase.QUESTION, "送信の確認"),
                message = prompt,
                sparkConfirmation = spark, remoteConfirmation = remote,
            )
        }
        try {
            pending.accepted.await()
        } finally {
            synchronized(monitor) {
                if (current.sparkPending === pending) {
                    current.sparkPending = null
                    mutableState.value = mutableState.value.copy(sparkConfirmation = null, remoteConfirmation = null)
                }
            }
        }
    }

    private suspend fun operate(
        current: Session,
        route: RemoteControlConversationRoute.Operation,
    ): Pair<InlineRemoteControlCardMetadata, String> {
        val requestJob = currentCoroutineContext()[Job]
        val active = { valid(current) && requestJob?.isActive != false }
        val api = apiFactory(active)
        val catalog = withContext(Dispatchers.IO) { api.catalog() }
        ensureActive(current)
        if (!catalog.ok) return noSend("登録した家電を読み取れません。登録内容を確認して、もう一度指示してください。")
        if (route.expectedCatalog == null || route.expectedCatalog != snapshot(catalog)) {
            synchronized(policy) { policy.clear() }
            return noSend("家電の登録内容が変わったため、前の確認には続けられません。家電名と操作を改めて指定してください。")
        }
        if (layaRecoveredRouteMatches(route, catalog.devices, clock()) == false)
            return noSend("補正した依頼と登録済みの対象・操作が一致しません。")
        route.directLightingPercent?.let { direct ->
            val fresh = RemoteControlConversationPolicy().route(route.originalCommand, catalog.devices, nowMs = clock())
                as? RemoteControlConversationRoute.Operation
            if (!direct.request.valid || fresh?.directLightingPercent != direct)
                return noSend("依頼と照明の％指定が一致することを確認できません。")
            val device = catalog.devices.singleOrNull { it.id == direct.deviceId && it.revision == direct.revision }
                ?: return noSend("照明の登録内容が変わりました。")
            return operateLightingPercent(current, direct, device, active)
        }
        route.directLightingButton?.let { direct ->
            val fresh = RemoteControlConversationPolicy().route(route.originalCommand, catalog.devices, nowMs = clock())
                as? RemoteControlConversationRoute.Operation
            if (fresh?.directLightingButton != direct) return noSend("依頼と照明の操作が一致することを確認できません。")
            val device = catalog.devices.singleOrNull { it.id == direct.deviceId && it.revision == direct.revision }
                ?: return noSend("照明の登録内容が変わりました。")
            val action = device.actions.singleOrNull { it.id == direct.actionId && verifiedBasicLightingAction(device, it) }
                ?: return noSend("照明の操作を確認できません。")
            return operateDirectButton(current, device, action, action.semantic.label!!.substringBefore(" / CH"), active)
        }
        route.directLightingBrightness?.let { direct ->
            val fresh = RemoteControlConversationPolicy().route(route.originalCommand, catalog.devices, nowMs = clock())
                as? RemoteControlConversationRoute.Operation
            if (!direct.change.valid || fresh?.directLightingBrightness != direct)
                return noSend("依頼と照明の明暗操作が一致することを確認できません。")
            val device = catalog.devices.singleOrNull { it.id == direct.deviceId && it.revision == direct.revision }
                ?: return noSend("照明の登録内容が変わりました。")
            val action = device.actions.singleOrNull { it.id == direct.actionId && verifiedBrightnessAction(device, it, direct.change) }
                ?: return noSend("照明の明暗ボタンを確認できません。")
            return operateLightingBrightness(current, direct.change, device, action, active)
        }
        route.directAcMode?.let { direct ->
            val device = catalog.devices.singleOrNull { it.id == direct.deviceId && it.revision == direct.revision }
                ?: return noSend("エアコンの登録内容が変わりました。機器名と操作を改めて指定してください。")
            return operateDirectAcMode(current, direct, device, active)
        }
        route.directTvButton?.let { direct ->
            val device = catalog.devices.singleOrNull { it.id == direct.deviceId && it.revision == direct.revision }
                ?: return noSend("テレビの登録内容が変わりました。機器名と操作を改めて指定してください。")
            val action = device.actions.singleOrNull { it.id == direct.actionId && it.canSend }
                ?: return noSend("テレビの操作を確認できません。登録内容を確認してください。")
            val power = direct.powerRequest
            val validatedCommand = if (layaApplianceIntent(route.originalCommand, catalog.devices) != null) {
                val fresh = RemoteControlConversationPolicy().route(route.originalCommand, catalog.devices, nowMs = clock())
                    as? RemoteControlConversationRoute.Operation
                    ?: return noSend("補正した依頼を確認できません。")
                if (fresh.directTvButton != direct || fresh.userIntent != route.userIntent)
                    return noSend("補正した依頼とテレビの操作が一致することを確認できません。")
                fresh.userIntent ?: return noSend("補正した依頼を確認できません。")
            } else route.originalCommand
            val matches = if (power == null) {
                action.semantic.kind == RemoteControlSemanticKind.COMMAND && action.deviceRevision == device.revision &&
                    remoteControlOperationMatchesRequest(validatedCommand, device, action, null)
            } else {
                remoteTvPowerRequest(validatedCommand, device) == power &&
                    device.actions.singleOrNull { isVerifiedRemoteTvPowerAction(device, it) }?.id == action.id
            }
            if (!matches) {
                return noSend("依頼とテレビの操作が一致することを確認できません。")
            }
            return operateDirectTvButton(current, device, action, active, power)
        }
        val outcome = RemoteControlChatModelLease.run {
            val model = current.model?.getOrThrow() ?: error("Planner model was not prepared")
            try {
                ensureActive(current)
                // The model's question is useful planning context, but its candidate names must
                // never count as a device selection made by the user.
                val userIntent = route.userIntent ?: (route.originalCommand + if (route.replies.isEmpty()) "" else
                    "\n補足: " + route.replies.joinToString(" / "))
                val sendGuard = AtomicReference<() -> Boolean>({ true })
                val executor = apiFactory { active() && sendGuard.get()() }
                val planned = RemoteControlChatAgent(ApiRemoteControlChatTools(executor), model, { valid(current) }, onWriteStarted = {
                    current.writeStarted.set(true)
                    publish(current, working(writeAttempted = true), "家電へ送信しています…")
                }, authorizeWrite = { device, action, label ->
                    val daily = action?.let { isDailyRemoteChatAction(device, it) } ?: device.supportsAcState
                    when (val authorization = authorize(current, device, label, daily, active)) {
                        is RemoteChatAuthorization.Denied -> authorization.reason
                        is RemoteChatAuthorization.Allowed -> {
                            if (device.category == "照明") withContext(Dispatchers.IO) { lightingCalibration.invalidate(device.id) }
                            sendGuard.set(authorization.isCurrent)
                            null
                        }
                    }
                }).run(route.command, current.requestId, userIntent = userIntent, operationCommand = route.originalCommand)
                ensureActive(current)
                if (planned.sendCompleted) {
                    // The send has finished. Cancelling reply generation must not erase this
                    // known result or turn it into another request to the appliance.
                    val fallback = fallbackRemoteControlConversationReply(planned)
                    current.completedResult.set(metadata(planned) to fallback)
                    publish(current, working(writeAttempted = true), "操作結果の返答を準備しています…")
                    val reply = generateRemoteControlConversationReply(planned, model::generateReply) { valid(current) }
                    ensureActive(current)
                    planned.copy(message = reply.message)
                } else planned
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { model.finishSession() }
            }
        }
        ensureActive(current)
        val question = outcome.clarificationQuestion
        if (question != null && !outcome.writeAttempted) {
            val fresh = withContext(Dispatchers.IO) { api.catalog() }
            ensureActive(current)
            if (!fresh.ok || snapshot(fresh) != snapshot(catalog)) {
                synchronized(policy) { policy.clear() }
                return noSend("確認中に家電の登録内容が変わりました。家電名と操作を改めて指定してください。")
            }
            synchronized(monitor) {
                if (valid(current)) synchronized(policy) { policy.rememberQuestion(route, question, catalog.devices, clock()) }
            }
            return InlineRemoteControlCardMetadata(InlineRemoteControlPhase.QUESTION, "確認が必要・送信なし") to outcome.message
        }
        return metadata(outcome) to outcome.message
    }

    private suspend fun authorize(
        current: Session,
        device: RemoteControlDeviceInfo,
        operationLabel: String,
        daily: Boolean,
        active: () -> Boolean,
        requiredConfirmation: RemoteChatConfirmation? = null,
    ): RemoteChatAuthorization {
        val confirm = suspend {
            val confirmation = requiredConfirmation ?: RemoteChatConfirmation(current.requestId, device.name, operationLabel)
            awaitApproval(current, active, remote = confirmation) != null
        }
        return permissions?.authorize(device, daily && requiredConfirmation == null, confirm) ?: if (
            requiredConfirmation != null && !confirm()
        ) RemoteChatAuthorization.Denied("送信の確認を完了できませんでした。") else RemoteChatAuthorization.Allowed()
    }

    private suspend fun operateDirectTvButton(
        current: Session,
        device: RemoteControlDeviceInfo,
        action: RemoteControlActionInfo,
        active: () -> Boolean,
        power: RemoteTvPowerRequest?,
    ): Pair<InlineRemoteControlCardMetadata, String> {
        val label = if (power != null) "電源切替" else action.semantic.label ?: return noSend("テレビの操作を確認できません。")
        val confirmation = power?.let {
            RemoteChatConfirmation(current.requestId, device.name, label, it.confirmationMessage(),
                confirmLabel = "電源を切り替える")
        }
        return operateDirectButton(current, device, action, label, active, confirmation)
    }

    private suspend fun operateDirectButton(
        current: Session, device: RemoteControlDeviceInfo, action: RemoteControlActionInfo, label: String,
        active: () -> Boolean, confirmation: RemoteChatConfirmation? = null,
    ): Pair<InlineRemoteControlCardMetadata, String> {
        val authorization = when (val decision = authorize(current, device, label, isDailyRemoteChatAction(device, action), active, confirmation)) {
            is RemoteChatAuthorization.Allowed -> decision
            is RemoteChatAuthorization.Denied -> return noSend(decision.reason)
        }
        return withContext(NonCancellable + Dispatchers.IO) {
            if (!active()) throw CancellationException("Inline remote request is no longer active")
            if (!authorization.isCurrent()) return@withContext noSend("家電操作の許可が変わりました。")
            if (device.category == "照明") lightingCalibration.invalidate(device.id)
            val api = apiFactory { active() && authorization.isCurrent() }
            current.writeStarted.set(true)
            publish(current, working(writeAttempted = true).copy(target = RemoteControlCardTarget(device.id, device.name, label)),
                "${device.name}へ送信しています…")
            val result = api.press(device.id, action.id, current.requestId, expectedRevision = device.revision)
            val terminal = if (!result.emitted && result.status != RemoteControlStatus.INDETERMINATE) {
                val (card, message) = noSend(result.message)
                card.copy(target = RemoteControlCardTarget(device.id, device.name, label)) to message
            } else {
                val outcome = remoteControlSendOutcome(result, current.requestId, 0, device.name, label, device.id)
                metadata(outcome) to fallbackRemoteControlConversationReply(outcome)
            }
            current.completedResult.set(terminal)
            terminal
        }
    }

    /** Explicit bounded button presses. A stopped/uncertain step is never repeated or resumed. */
    private suspend fun operateLightingBrightness(
        current: Session, change: LightingBrightnessChange, device: RemoteControlDeviceInfo,
        action: RemoteControlActionInfo, active: () -> Boolean,
    ): Pair<InlineRemoteControlCardMetadata, String> {
        var step: LightingCalibrationStep? = null
        var calibrationCount: Int? = null
        return operateLightingSequence(current, device, List(change.steps) { action },
            "${change.label}信号を${change.steps}回送信", active,
            beforeStep = { step = lightingCalibration.beforeDimming(device, it) },
            afterStep = { step?.let { calibrationCount = lightingCalibration.completed(it) } },
        ) { confirmed, source, uncertain, reason ->
            val result = brightnessResult(device.name, change, confirmed, source, uncertain, reason)
            result.first to (result.second + calibrationCount?.let { lightingPercentCalibrationHelp(device.name, it) }.orEmpty())
        }
    }

    /** All packets use distinct request tokens and the existing guarded single-press API. */
    private suspend fun operateLightingSequence(
        current: Session, device: RemoteControlDeviceInfo, actions: List<RemoteControlActionInfo>,
        label: String, active: () -> Boolean,
        beforeStep: (RemoteControlActionInfo) -> Unit = {}, afterStep: (RemoteControlActionInfo) -> Unit = {},
        resultFor: (Int, InfraredTransmitSource?, Boolean, String?) -> Pair<InlineRemoteControlCardMetadata, String>,
    ): Pair<InlineRemoteControlCardMetadata, String> {
        require(actions.size in 1..MAX_LIGHTING_CALIBRATION_STEPS + 1)
        val authorization = when (val decision = authorize(current, device, label, true, active)) {
            is RemoteChatAuthorization.Allowed -> decision
            is RemoteChatAuthorization.Denied -> return noSend(decision.reason)
        }
        var confirmed = 0
        var source: InfraredTransmitSource? = null
        val requestIds = List(actions.size) { if (it == 0) current.requestId else newRemoteControlRequestId() }
        val api = apiFactory { active() && authorization.isCurrent() }
        for (index in requestIds.indices) {
            ensureActive(current)
            val success = withContext(NonCancellable + Dispatchers.IO) {
                if (!active()) throw CancellationException("Lighting adjustment was stopped")
                if (!authorization.isCurrent()) {
                    current.completedResult.set(if (confirmed == 0) noSend("家電操作の許可が変わりました。")
                        else resultFor(confirmed, source, false, "家電操作の許可が変わりました。"))
                    return@withContext false
                }
                val action = actions[index]
                try { beforeStep(action) } catch (_: Exception) {
                    current.completedResult.set(if (confirmed == 0) noSend("％設定の調整回数を確認できません。％設定を始め直してください。")
                        else resultFor(confirmed, source, false, "％設定の調整回数を保存できないため停止しました。"))
                    return@withContext false
                }
                current.writeStarted.set(true)
                publish(current, working(writeAttempted = true), "${device.name}：$label… ${index + 1}/${actions.size}回")
                // Preserve an honest checkpoint even if an exception/cancellation follows the write.
                current.completedResult.set(resultFor(confirmed, source, true, null))
                val result = api.press(device.id, action.id, requestIds[index], expectedRevision = device.revision)
                if (result.ok && result.emitted) {
                    confirmed++
                    source = result.transmitSource
                    // Preserve the actual send even if saving its calibration count fails.
                    current.completedResult.set(resultFor(confirmed, source, false, null))
                    try { afterStep(action) } catch (error: Exception) {
                        val checkpoint = checkNotNull(current.completedResult.get())
                        val failure = checkpoint.first.copy(phase = InlineRemoteControlPhase.INTERRUPTED,
                            status = "送信済み・％設定の保存未完了", remoReceipt = null) to
                            (checkpoint.second + "\n調整回数を保存できませんでした。％設定を始め直してください。")
                        current.completedResult.set(failure)
                        return@withContext false
                    }
                    current.completedResult.set(resultFor(confirmed, source, false, null))
                    if (confirmed < actions.size) publish(current, working(writeAttempted = true),
                        "${device.name}：${confirmed}/${actions.size}回を確認しました。")
                    true
                } else {
                    current.completedResult.set(if (confirmed == 0 && !result.emitted && result.status != RemoteControlStatus.INDETERMINATE)
                        noSend(result.message)
                    else resultFor(confirmed, source,
                        result.emitted || result.status == RemoteControlStatus.INDETERMINATE, result.message.take(200)))
                    false
                }
            }
            if (!success) return checkNotNull(current.completedResult.get())
            if (index < requestIds.lastIndex) delay(100)
        }
        return checkNotNull(current.completedResult.get())
    }

    private suspend fun operateLightingPercent(
        current: Session, direct: DirectLightingPercent, device: RemoteControlDeviceInfo, active: () -> Boolean,
    ): Pair<InlineRemoteControlCardMetadata, String> {
        val store = lightingPercentStore
        val request = direct.request
        if (request.setup == LightingPercentSetup.AUTO_START) return operateLightingAutoCalibration(current, direct, device, active)
        val existing = withContext(Dispatchers.IO) { store?.read(device.id) }
        val profile = existing?.takeIf { it.revision == device.revision && it.channel == direct.channel }
        if (request.setup == LightingPercentSetup.CANCEL) {
            withContext(Dispatchers.IO) { lightingCalibration.invalidate(device.id) }
            return noSend("％設定を中止しました。以前に保存した換算設定は保持します。")
        }
        if (request.setup == LightingPercentSetup.FINISH) {
            val presses = profile?.calibrationPresses
            if (store == null || profile == null || presses == null || profile.pending || presses < 2)
                return noSend("調整回数を確定できません。" + lightingPercentSetupHelp(device.name))
            val steps = presses - 1 // User explicitly confirms the final press did not change brightness.
            val saved = profile.copy(calibratedSteps = steps, calibrationPresses = null, pending = false)
            val success = withContext(Dispatchers.IO) { active() && store.compareAndSet(device.id, existing, saved) }
            if (!success) return noSend("％設定を保存できませんでした。始め直してください。")
            return InlineRemoteControlCardMetadata(InlineRemoteControlPhase.COMPLETED, "％設定を保存") to
                "全灯から最小までを${steps}回として登録しました。『${device.name}の明るさを70％にして』ですぐに使えます。\n％は調光回数から換算する目安です。光量の実測値ではありません。送信時は一度全灯になります。"
        }
        val starting = request.setup == LightingPercentSetup.START
        if (starting && store == null) return noSend("％設定を保存できません。")
        val percent = request.percent
        val dims = if (percent != null && percent in 1..99) {
            val steps = profile?.calibratedSteps ?: return noSend(lightingPercentSetupHelp(device.name))
            lightingPercentDimCount(percent, steps)
        } else 0
        val anchorOperation = if (percent == 0) PanasonicLightingOperation.OFF else PanasonicLightingOperation.FULL_ON
        val anchor = lightingPercentAction(device, anchorOperation, direct.channel) ?: return noSend("照明の登録ボタンを確認できません。")
        val dim = if (dims > 0) lightingPercentAction(device, PanasonicLightingOperation.DIMMER, direct.channel)
            ?: return noSend("照明の暗いボタンを確認できません。") else null
        val actions = listOf(anchor) + List(dims) { checkNotNull(dim) }
        val label = when {
            starting -> "％設定を開始（全灯にする）"
            percent == 0 -> "0％（消灯）"
            percent == 100 -> "100％（全灯）"
            else -> "${percent}％目安（全灯の後、${dims}回暗くする）"
        }
        var pendingStart: LightingPercentProfile? = null
        return operateLightingSequence(current, device, actions, label, active,
            beforeStep = { action ->
                if (action.id == anchor.id) {
                    if (starting) {
                        val pending = LightingPercentProfile(device.revision, direct.channel, profile?.calibratedSteps, 0, pending = true)
                        check(checkNotNull(store).compareAndSet(device.id, existing, pending)) { "照明の％設定が変わりました。" }
                        pendingStart = pending
                    } else {
                        if (percent != null && percent in 1..99) check(store?.read(device.id) == existing) { "照明の％設定が変わりました。" }
                        lightingCalibration.invalidate(device.id)
                    }
                }
            },
            afterStep = {
                pendingStart?.let { pending ->
                    check(checkNotNull(store).compareAndSet(device.id, pending, pending.copy(pending = false))) { "％設定を保存できませんでした。" }
                    pendingStart = null
                }
            },
        ) { confirmed, source, uncertain, reason ->
            val complete = confirmed == actions.size && !uncertain
            val accepted = source == InfraredTransmitSource.NATURE_REMO
            val message = if (complete) {
                val receipt = if (accepted) "Nature Remoが送信要求${confirmed}回を受け付けました。" else "信号を${confirmed}回送信しました。"
                when {
                    starting -> receipt + lightingPercentCalibrationHelp(device.name, 0)
                    percent == 0 || percent == 100 -> "「${device.name}」の${label}：$receipt"
                    else -> "「${device.name}」の${percent}％目安：$receipt\n全灯1回、暗くする信号${dims}回です。光量の実測値ではありません。" +
                        if (checkNotNull(percent) < MIN_LIGHTING_PERCENT) "\nこの照明の最小は約5％のため、最小の明るさを目安にしています。0％は消灯です。" else ""
                }
            } else listOfNotNull(
                "${label}の送信は途中停止しました。全${actions.size}回のうち${confirmed}回を確認しました。",
                if (uncertain) "次の1回は結果未確認です。残り${(actions.size - confirmed - 1).coerceAtLeast(0)}回は送信していません。"
                    else "残り${actions.size - confirmed}回は送信していません。",
                reason, "指定した明るさになったことは確認できません。自動では再送しません。",
            ).joinToString("\n")
            InlineRemoteControlCardMetadata(
                if (complete) InlineRemoteControlPhase.COMPLETED else if (uncertain) InlineRemoteControlPhase.UNKNOWN else InlineRemoteControlPhase.INTERRUPTED,
                if (complete) { if (accepted) INLINE_REMO_ACCEPTED_STATUS else "送信処理済み" } else "途中停止（${confirmed}/${actions.size}回）",
                writeAttempted = true, emitted = confirmed > 0 || uncertain,
                remoReceipt = if (complete && accepted) InlineRemoteControlRemoReceipt.ACCEPTED else null,
            ) to message
        }
    }

    /** Explicit automatic setup only; neither opening Home nor reading saved calibration starts this job. */
    private suspend fun operateLightingAutoCalibration(
        current: Session, direct: DirectLightingPercent, device: RemoteControlDeviceInfo, active: () -> Boolean,
    ): Pair<InlineRemoteControlCardMetadata, String> {
        val store = lightingPercentStore ?: return noSend("％設定を保存できません。")
        val factory = lightingLuxMeterFactory ?: return noSend("照度センサーを利用できません。手動の％設定をご利用ください。")
        val actions = listOf(PanasonicLightingOperation.FULL_ON, PanasonicLightingOperation.DIMMER, PanasonicLightingOperation.BRIGHTER)
            .associateWith { lightingPercentAction(device, it, direct.channel) }
        if (actions.values.any { it == null }) return noSend("同じCHの全灯・暗い・明るいボタンを確認できません。")
        val authorization = when (val decision = authorize(current, device,
            "明るさの自動登録（全灯から調光して測定し、最後に全灯へ戻す）", true, active)) {
            is RemoteChatAuthorization.Allowed -> decision
            is RemoteChatAuthorization.Denied -> return noSend(decision.reason)
        }
        val existing = withContext(Dispatchers.IO) { store.read(device.id) }
        val pending = LightingPercentProfile(device.revision, direct.channel,
            existing?.takeIf { it.revision == device.revision && it.channel == direct.channel }?.calibratedSteps,
            calibrationPresses = 0, pending = true)
        var meter: LightingLuxMeter? = null
        var pendingSaved = false
        var saved = false
        var confirmed = 0
        var uncertain = false
        var attempts = 0
        val setupStartedMs = elapsedMs()
        fun interrupted(reason: String? = null): Pair<InlineRemoteControlCardMetadata, String> {
            val message = listOfNotNull("明るさの自動登録は完了していません。送信完了を確認した操作は${confirmed}回です。",
                if (uncertain) "次の1回は送信結果未確認です。" else null, reason,
                "以前に保存した換算設定は保持します。追加の送信や自動再開は行いません。必要なら『${device.name}を100％にして』で全灯にできます。")
                .joinToString("\n")
            return InlineRemoteControlCardMetadata(if (uncertain) InlineRemoteControlPhase.UNKNOWN else InlineRemoteControlPhase.INTERRUPTED,
                "自動登録を停止", writeAttempted = true, emitted = confirmed > 0 || uncertain) to message
        }
        try {
            synchronized(monitor) {
                if (!active()) throw CancellationException("Lighting setup was stopped")
                mutableState.value = mutableState.value.copy(lightingAutoCalibration = true)
            }
            publish(current, working(), "スマホを画面が上になるように置き、照明の光が届く位置で固定してください。数秒後に自動測定を始めます。調整幅によって数分かかることがあります。最後は全灯へ戻します。『中止』で止められます。")
            withContext(NonCancellable + Dispatchers.IO) {
                if (!active()) throw CancellationException("Lighting setup was stopped")
                meter = factory()
            }
            ensureActive(current)
            val api = apiFactory { active() && authorization.isCurrent() }
            val measured = LightingAutoCalibration(checkNotNull(meter), send = { operation ->
                    ensureActive(current)
                    withContext(NonCancellable + Dispatchers.IO) {
                        if (!active()) throw CancellationException("Lighting setup was stopped")
                        if (!authorization.isCurrent()) throw LightingAutoCalibrationException("家電操作の許可が変わりました。")
                        if (attempts >= MAX_AUTO_LIGHTING_SENDS) throw LightingAutoCalibrationException("自動測定の送信上限に達しました。")
                        if (!pendingSaved) {
                            if (!store.compareAndSet(device.id, existing, pending)) throw LightingAutoCalibrationException("照明の％設定が変わりました。")
                            pendingSaved = true
                        } else if (store.read(device.id) != pending) throw LightingAutoCalibrationException("照明の％設定が変わりました。")
                        val requestId = if (attempts == 0) current.requestId else newRemoteControlRequestId()
                        attempts++
                        traceLightingCalibration(meter, "send.start", operation = operation, sends = confirmed)
                        current.writeStarted.set(true)
                        uncertain = true
                        current.completedResult.set(interrupted())
                        publish(current, working(writeAttempted = true), "${device.name}の明るさを自動測定しています… ${operation.label}（中止できます）")
                        val result = api.press(device.id, checkNotNull(actions[operation]).id, requestId, expectedRevision = device.revision)
                        uncertain = result.emitted || result.status == RemoteControlStatus.INDETERMINATE
                        if (!result.ok || !result.emitted) {
                            current.completedResult.set(interrupted(result.message))
                            throw LightingAutoCalibrationException(result.message)
                        }
                        confirmed++
                        traceLightingCalibration(meter, "send.accepted", operation = operation, sends = confirmed)
                        uncertain = false
                        current.completedResult.set(interrupted())
                    }
                }, progress = { steps, _ ->
                    val seconds = ((elapsedMs() - setupStartedMs) / 1_000).coerceAtLeast(0)
                    publish(current, working(writeAttempted = true), "${device.name}の明るさを自動測定中：${steps}段階を確認、送信${confirmed}回（${seconds / 60}分${seconds % 60}秒）。スマホを動かさずにお待ちください。")
                }).run()
            ensureActive(current)
            return withContext(NonCancellable + Dispatchers.IO) {
                val latest = api.catalog()
                if (!latest.ok || latest.devices.none { it.id == device.id && it.revision == device.revision })
                    throw LightingAutoCalibrationException("測定中に照明の登録内容が変わりました。")
                synchronized(monitor) {
                    if (!active()) throw CancellationException("Lighting setup was stopped")
                    if (!authorization.isCurrent()) throw LightingAutoCalibrationException("家電操作の許可が変わりました。")
                    if (!store.compareAndSet(device.id, pending, pending.copy(calibratedSteps = measured.steps,
                            calibrationPresses = null, pending = false))) throw LightingAutoCalibrationException("測定した調整幅を保存できませんでした。")
                    saved = true
                    traceLightingCalibration(meter, "result.saved", steps = measured.steps, sends = confirmed)
                    val completed = InlineRemoteControlCardMetadata(InlineRemoteControlPhase.COMPLETED, "％設定を自動登録",
                        writeAttempted = true, emitted = true) to
                        "明るさの自動登録が完了しました。全灯から最小まで${measured.steps}段階の変化を測定し、保存しました。最後は全灯へ戻しました。\n『${device.name}の明るさを70％にして』などで指定できます。％は調整幅から換算する目安です。"
                    current.completedResult.set(completed)
                    completed
                }
            }
        } catch (cancel: CancellationException) {
            traceLightingCalibration(meter, "result.cancelled", sends = confirmed)
            throw cancel
        }
        catch (error: Exception) {
            val explanation = (error as? LightingAutoCalibrationException)?.explanation ?: "明るさの測定を完了できませんでした。"
            traceLightingCalibration(meter, "result.failed", sends = confirmed, detail = explanation)
            val result = if (current.writeStarted.get()) interrupted(explanation)
                else noSend("$explanation\n自動登録は行っていません。以前の換算設定は保持します。")
            current.completedResult.set(result)
            return result
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                try { meter?.close() } finally {
                    if (pendingSaved && !saved) runCatching { store.compareAndSet(device.id, pending, pending.withoutCalibration()) }
                    synchronized(monitor) {
                        if (session === current) mutableState.value = mutableState.value.copy(lightingAutoCalibration = false)
                    }
                }
            }
        }
    }

    private fun brightnessResult(
        name: String, change: LightingBrightnessChange, confirmed: Int, source: InfraredTransmitSource?,
        uncertain: Boolean = false, reason: String? = null,
    ): Pair<InlineRemoteControlCardMetadata, String> {
        val complete = confirmed == change.steps && !uncertain
        val accepted = source == InfraredTransmitSource.NATURE_REMO
        val sent = if (accepted) "Nature Remoが「$name」への${change.label}信号${confirmed}回の送信要求を受け付けました。"
            else "「$name」への${change.label}信号を${confirmed}回送信しました。"
        val message = if (complete) sent else listOfNotNull(
            if (confirmed > 0) sent else "完了を確認できた送信は0回です。",
            "指定${change.steps}回のうち${confirmed}回を確認して停止しました。",
            if (uncertain) "次の1回は送信結果未確認です。残り${(change.steps - confirmed - 1).coerceAtLeast(0)}回は送信していません。"
                else "残り${change.steps - confirmed}回は送信していません。",
            reason, "自動では再送しません。",
        ).joinToString("\n")
        return InlineRemoteControlCardMetadata(
            if (complete) InlineRemoteControlPhase.COMPLETED else if (uncertain) InlineRemoteControlPhase.UNKNOWN else InlineRemoteControlPhase.INTERRUPTED,
            if (complete) { if (accepted) INLINE_REMO_ACCEPTED_STATUS else "送信処理済み" } else "途中停止（${confirmed}/${change.steps}回）",
            writeAttempted = true, emitted = confirmed > 0 || uncertain,
            remoReceipt = if (complete && accepted) InlineRemoteControlRemoReceipt.ACCEPTED else null,
        ) to message
    }

    private suspend fun operateDirectAcMode(
        current: Session,
        direct: DirectRemoteAcMode,
        device: RemoteControlDeviceInfo,
        active: () -> Boolean,
    ): Pair<InlineRemoteControlCardMetadata, String> {
        val label = direct.fixedButton?.label ?: direct.settings?.let { settings ->
            listOfNotNull(direct.mode?.label ?: settings.expectedMode?.label ?: "運転".takeIf { settings.start },
                settings.temperatureC?.let { "温度${it}℃" },
                "温度を${kotlin.math.abs(settings.temperatureStepHalfDegrees) / 2.0}℃${if (settings.temperatureStepHalfDegrees > 0) "上げる" else "下げる"}".takeIf { settings.temperatureStepHalfDegrees != 0 },
                settings.fan?.let { fan -> "風量${fan.natureCloudLevel?.let { "${it}段階目" } ?: fan.label}" },
                "風量を${kotlin.math.abs(settings.fanStep)}段階${if (settings.fanStep > 0) "上げる" else "下げる"}".takeIf { settings.fanStep != 0 },
            ).joinToString("・").ifBlank { "設定変更" }
        } ?: direct.mode?.label ?: "停止"
        val authorization = authorize(current, device, label, daily = true, active = active)
        if (authorization is RemoteChatAuthorization.Denied) return noSend(authorization.reason)
        check(authorization is RemoteChatAuthorization.Allowed)
        return withContext(NonCancellable + Dispatchers.IO) {
            if (!active()) throw CancellationException("Inline remote request is no longer active")
            if (!authorization.isCurrent()) return@withContext noSend("家電操作の許可が変わりました。")
            val api = apiFactory { active() && authorization.isCurrent() }
            current.writeStarted.set(true)
            publish(current, working(writeAttempted = true), "エアコンへ送信しています…")
            val mode = direct.mode
            val settings = direct.settings
            val fixedButton = direct.fixedButton
            val result = direct.execute(api, current.requestId)
            val terminal = if (result.ok && !result.emitted) {
                InlineRemoteControlCardMetadata(InlineRemoteControlPhase.COMPLETED, "設定を保存") to result.message
            } else if (!result.emitted && result.status != RemoteControlStatus.INDETERMINATE) {
                noSend(result.message)
            } else {
                val operation = when (fixedButton) {
                    NatureCloudAcFixedButton.SWING -> "スイング切替"
                    NatureCloudAcFixedButton.TILT -> "風向切替"
                    null -> result.acState?.let { remoteControlAcStateLabel(it, result.remoCloudAccepted) } ?: mode?.label
                        ?: if (settings != null) "設定変更" else "停止"
                }
                val outcome = remoteControlSendOutcome(result, current.requestId, 0, device.name, operation, device.id)
                metadata(outcome) to fallbackRemoteControlConversationReply(outcome)
            }
            current.completedResult.set(terminal)
            terminal
        }
    }

    private fun metadata(outcome: RemoteControlChatOutcome): InlineRemoteControlCardMetadata {
        if (outcome.sendCompleted) {
            val receipt = when {
                outcome.executionSummary?.remoCloudAccepted == true -> InlineRemoteControlRemoReceipt.CLOUD_ACCEPTED
                outcome.executionSummary?.remoAccepted == true -> InlineRemoteControlRemoReceipt.ACCEPTED
                else -> null
            }
            if (receipt != null) return InlineRemoteControlCardMetadata(
                InlineRemoteControlPhase.COMPLETED, receipt.status,
                writeAttempted = true, emitted = true, remoReceipt = receipt,
                cloudOperationLabel = outcome.executionSummary?.takeIf { it.remoCloudAccepted }
                    ?.operationLabel?.let(::cleanRemoteControlReplyLabel),
                target = outcome.target,
            )
        }
        val phase = when {
            outcome.writeAttempted && !outcome.sendCompleted &&
                (outcome.emitted || outcome.deliveryStatus == null || outcome.deliveryStatus == RemoteControlStatus.INDETERMINATE) ->
                InlineRemoteControlPhase.UNKNOWN
            outcome.diagnosticCode != null -> InlineRemoteControlPhase.FAILED
            else -> InlineRemoteControlPhase.COMPLETED
        }
        return InlineRemoteControlCardMetadata(phase, outcome.statusLabel, outcome.writeAttempted, outcome.emitted, target = outcome.target)
    }

    private fun valid(current: Session): Boolean = open.get() && foreground.get() && isForeground() &&
        current.valid.get() && isChatCurrent(current.chatId) && synchronized(monitor) { session === current }

    private suspend fun ensureActive(current: Session) {
        currentCoroutineContext().ensureActive()
        if (!valid(current)) throw CancellationException("Inline remote request is no longer active")
    }

    private fun publish(current: Session, card: InlineRemoteControlCardMetadata, message: String, active: Boolean = true) {
        synchronized(monitor) {
            if (session === current) mutableState.value = mutableState.value.copy(
                currentMessageId = current.messageId, card = card, message = message, active = active && valid(current),
                sparkConfirmation = null, remoteConfirmation = null)
        }
    }

    private fun working(writeAttempted: Boolean = false) = InlineRemoteControlCardMetadata(
        InlineRemoteControlPhase.WORKING, if (writeAttempted) "送信中" else "確認中", writeAttempted)

    private fun sensorCard(current: Session, phase: InlineRemoteControlPhase, status: String) = InlineRemoteControlCardMetadata(
        phase, status, roomTemperature = current.route is RemoteControlConversationRoute.RoomTemperature,
        roomHumidity = current.route is RemoteControlConversationRoute.RoomHumidity,
        currentLocation = current.route is RemoteControlConversationRoute.CurrentLocation || current.route is RemoteControlConversationRoute.GpsLocation)

    private fun initialCard(current: Session) = if (current.route is RemoteControlConversationRoute.Timer)
        InlineRemoteControlCardMetadata(InlineRemoteControlPhase.WORKING,
            if (current.route.request is ChatTimerRequest.CancelLighting) "予約を取り消し中" else "タイマーを処理中", timer = true,
            lightingCancellation = current.route.request is ChatTimerRequest.CancelLighting)
        else if (current.sensorLabel != null)
        sensorCard(current, InlineRemoteControlPhase.WORKING, "${current.sensorLabel}を取得中") else working()

    private fun cancelled(current: Session): Pair<InlineRemoteControlCardMetadata, String> =
        if (current.route is RemoteControlConversationRoute.Timer)
            InlineRemoteControlCardMetadata(InlineRemoteControlPhase.CANCELLED, "処理を中止", timer = true,
                lightingCancellation = current.route.request is ChatTimerRequest.CancelLighting) to
                if (current.route.request is ChatTimerRequest.CancelLighting) "予約の取り消し処理を中止しました。" else "タイマー操作を中止しました。"
        else if (current.sensorLabel != null)
            sensorCard(current, InlineRemoteControlPhase.CANCELLED, "取得を中止") to "${current.sensorLabel}の取得を中止しました。"
        else if (current.writeStarted.get()) InlineRemoteControlCardMetadata(InlineRemoteControlPhase.UNKNOWN,
            "送信結果未確認", writeAttempted = true) to
            "中止を要求しました。既に始まった送信は完了する場合があります。家電の反応を確認してください。自動では再送しません。"
        else InlineRemoteControlCardMetadata(InlineRemoteControlPhase.CANCELLED, "中止・送信なし") to
            "処理を中止しました。送信は行っていません。"

    private fun noSend(message: String) = InlineRemoteControlCardMetadata(InlineRemoteControlPhase.COMPLETED, "送信なし") to
        "$message\n送信は行っていません。"

    private fun snapshot(catalog: RemoteControlCatalogResult) = catalog.devices.associate { it.id to it.revision }

    private class Session(
        val chatId: Int,
        val route: RemoteControlConversationRoute?,
        val text: String,
        val model: Result<RemoteControlChatModel>?,
        val sparkLighting: SparkLightingRequest?,
        val beforeOperation: suspend () -> String?,
        val requestId: String = newRemoteControlRequestId(),
        val valid: AtomicBoolean = AtomicBoolean(true),
        val writeStarted: AtomicBoolean = AtomicBoolean(false),
        var messageId: Int? = null,
        var job: Job? = null,
        var sparkPending: SparkPending? = null,
        val completedResult: AtomicReference<Pair<InlineRemoteControlCardMetadata, String>?> = AtomicReference(null),
    ) {
        val sensorLabel = when (route) {
            is RemoteControlConversationRoute.RoomTemperature -> "室温"
            is RemoteControlConversationRoute.RoomHumidity -> "湿度"
            is RemoteControlConversationRoute.CurrentLocation -> "現在地"
            is RemoteControlConversationRoute.GpsLocation -> "GPSの現在地"
            else -> null
        }
        val initialMessage = when {
            route is RemoteControlConversationRoute.Timer && route.request is ChatTimerRequest.CancelLighting -> "照明の予約を取り消しています…"
            route is RemoteControlConversationRoute.Timer -> "タイマーを処理しています…"
            route is RemoteControlConversationRoute.GpsLocation -> "GPS衛星による現在地を取得しています…\n最大40秒程度、LAMIの画面を開いたままお待ちください。"
            route is RemoteControlConversationRoute.CurrentLocation -> "Androidの現在地を取得しています…"
            sensorLabel != null -> "Nature Remoの${sensorLabel}を取得しています…"
            sparkLighting != null -> "操作の種類を確認しています…"
            else -> "機器と操作を確認しています…"
        }
    }

    private class SparkPending(
        val id: String,
        val canRemember: Boolean,
        val deadlineMs: Long,
        val accepted: CompletableDeferred<Boolean> = CompletableDeferred(),
    )

    private class SparkLightingRequest(
        val operation: SparkLightingOperation,
        val transmitSnapshot: () -> InfraredTransmitSnapshot,
        val confirmationBlockReason: suspend () -> String?,
        val isDirectExecutionAllowed: (SparkLightingApprovalTarget) -> Boolean,
        val allowDirectExecution: (SparkLightingApprovalTarget) -> Boolean,
        val deviceName: String?,
        val channel: Int?,
    ) {
        fun isDirectAllowed(target: SparkLightingApprovalTarget): Boolean =
            try { isDirectExecutionAllowed(target) } catch (_: Exception) { false }

        fun rememberDirectApproval(target: SparkLightingApprovalTarget): Boolean =
            try { allowDirectExecution(target) } catch (_: Exception) { false }
    }
}
