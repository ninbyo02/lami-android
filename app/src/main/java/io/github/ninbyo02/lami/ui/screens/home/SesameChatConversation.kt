package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.ninbyo02.lami.sesame.*
import io.github.ninbyo02.lami.laya.LayaDeviceProposal
import io.github.ninbyo02.lami.laya.LayaDeviceGate
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class SesameChatInput(
    val chatId: Int,
    val sessionId: Long?,
    val turnId: String,
    val text: String,
    val voice: Boolean = false,
    val isCurrent: () -> Boolean = { true },
    val onAccepted: () -> Unit = {},
    val onReply: (String, String) -> Unit = { _, _ -> },
    val onDiscard: () -> Unit = {},
)

internal data class SesameChatDialogRequest(
    val id: String,
    val input: SesameChatInput,
    val entry: SesameChatEntry,
    val expectedRegistration: SesameRegistration?,
    val deviceProposal: LayaDeviceProposal? = null,
) {
    // Only the exact pending object returned by prepare() for this request may be attached.
    val ownedPending = AtomicReference<SesamePendingAction?>(null)
}

internal data class SesameLiveResultCard(val reply: String, val metadata: SesameResultCardMetadata)

private class PendingSesameReply(
    val input: SesameChatInput,
    val reply: String,
    val speech: String,
    val metadata: SesameResultCardMetadata?,
) {
    var saved = false
    var messageId: Int? = null
}

/** Owns only public registration and conversation receipts. It never receives a lock credential. */
internal class SesameChatConversation(
    private val context: Context,
    private val scope: CoroutineScope,
    private val lifecycle: Lifecycle,
    private val createModel: () -> RemoteControlChatModel,
    private val saveReply: suspend (SesameChatInput, String, SesameResultCardMetadata?) -> Int,
    private val speakComposerReply: (Int, Int?, String) -> Unit,
    private val presentLiveCardReply: (String, String) -> Unit,
    private val beforeRequest: () -> Unit,
    private val voiceSpeaking: () -> Boolean,
    private val saveFailure: (String) -> Unit,
    private val loadRegistration: suspend () -> SesameRegistration? = { SesameFeature.readRegistration(context) },
) {
    var active by mutableStateOf<SesameChatDialogRequest?>(null)
        private set
    var classifying by mutableStateOf(false)
        private set
    var clarificationPending by mutableStateOf(false)
        private set
    var liveResult by mutableStateOf<SesameLiveResultCard?>(null)
        private set
    var registration by mutableStateOf<SesameRegistration?>(null)
        private set
    private var pendingReply by mutableStateOf<PendingSesameReply?>(null)
    private var speechHoldSession by mutableStateOf<Long?>(null)
    private var disposed = false
    private var routingJob: Job? = null
    private var speechJob: Job? = null
    private var clarificationJob: Job? = null
    private var routingInput: SesameChatInput? = null
    private var routingRequestId: String? = null
    private var currentChatId: Int? = null
    private var currentSessionId: Long? = null
    private var currentModel = ""
    private var generation = 0L
    private val clarification = SesameConversationContext(SystemClock::elapsedRealtime)
    private val receipts = SesameConversationDeliveryGuard(SystemClock::elapsedRealtime)
    val busy get() = active != null || classifying || pendingReply != null

    private fun target() = registration?.let {
        SesameConversationTarget(name = it.name, revision = it.revision)
    }
    private fun owner(input: SesameChatInput) =
        SesameConversationScope(input.chatId.toString(), input.sessionId?.toString() ?: "composer")
    private fun foreground() = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    private fun sameConversation(input: SesameChatInput) = !disposed && input.chatId == currentChatId &&
        input.sessionId == currentSessionId && input.isCurrent()

    fun captureSuspended(sessionId: Long): Boolean =
        active?.input?.sessionId == sessionId || pendingReply?.input?.sessionId == sessionId ||
            classifying && routingInput?.sessionId == sessionId || speechHoldSession == sessionId

    fun updateOwner(chatId: Int?, sessionId: Long?, model: String) {
        if (currentChatId == chatId && currentSessionId == sessionId && currentModel == model) return
        // Invalidate delivery before cancelling old work; its result still belongs to the old chat.
        currentChatId = chatId
        currentSessionId = sessionId
        currentModel = model
        generation++
        cancelClassification()
        clearClarification()
        active?.let(::closed)
        discardPendingReply()
        speechJob?.cancel()
        speechHoldSession = null
        liveResult = null
    }

    suspend fun readRegistration() {
        val loaded = try { loadRegistration() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
        if (registration != loaded) {
            clearClarification()
        }
        registration = loaded
    }

    fun acceptsText(text: String): Boolean = text.isNotBlank() && (
        clarificationPending ||
            sesameConversationIntent(text, target()).kind != SesameConversationIntentKind.UNKNOWN ||
            shouldClassifySesameIntent(text, target())
        )

    fun submit(input: SesameChatInput): Boolean {
        if (busy) return false
        val knownTarget = target()
        val followUp = clarification.resolve(input.text, owner(input), knownTarget)
        if (followUp == null) {
            clarificationJob?.cancel()
            clarificationJob = null
        }
        clarificationPending = false
        val intent = followUp ?: sesameConversationIntent(input.text, knownTarget)
        val classify = intent.kind == SesameConversationIntentKind.UNKNOWN &&
            shouldClassifySesameIntent(input.text, knownTarget)
        if (intent.kind == SesameConversationIntentKind.UNKNOWN && !classify) return false
        if (!sameConversation(input) ||
            !receipts.accept(SesameUserTurn(input.chatId, input.sessionId, input.turnId), input.text,
                foreground(), input.voice)) return true
        val requestId = UUID.randomUUID().toString()
        liveResult = null
        beforeRequest()
        input.onAccepted()
        if (!classify) {
            acceptIntent(requestId, input, intent)
            return true
        }
        classifying = true
        routingInput = input
        routingRequestId = requestId
        val epoch = generation
        val started = SystemClock.elapsedRealtime()
        routingJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val candidate = withTimeoutOrNull(15_000L) {
                    RemoteControlChatModelLease.run {
                        val model = createModel()
                        try {
                            decodeSesameModelIntent(model.generate(sesameModelIntentPrompt(input.text, knownTarget)))
                        } finally {
                            withContext(NonCancellable) { model.finishSession() }
                        }
                    }
                }
                if (epoch != generation || !sameConversation(input) ||
                    !sesameConversationMayClassify(input.chatId, input.sessionId, currentChatId,
                        currentSessionId, foreground(), started, SystemClock.elapsedRealtime()) ||
                    knownTarget != target()) return@launch
                val validated = candidate?.let { validateSesameModelIntent(input.text, knownTarget, it) }
                acceptIntent(requestId, input, validated?.takeUnless {
                    it.kind == SesameConversationIntentKind.UNKNOWN
                } ?: unclear(knownTarget))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (epoch == generation && sameConversation(input) && foreground()) {
                    acceptIntent(requestId, input, unclear(knownTarget))
                }
            } finally {
                if (routingRequestId == requestId) {
                    if (active?.id != requestId) {
                        finishText(requestId, input, "鍵の依頼を取り消しました。操作は送信していません。")
                    }
                    classifying = false
                    routingInput = null
                    routingRequestId = null
                    routingJob = null
                }
            }
        }
        return true
    }

    private fun unclear(target: SesameConversationTarget?) = SesameConversationIntent(
        kind = SesameConversationIntentKind.CLARIFY,
        targetName = target?.name,
        clarification = if (target == null) "鍵の操作ですか。施錠・解錠・状態確認のどれをしたいか教えてください。"
            else "「" + target.name + "」の鍵を、施錠・解錠・状態確認のどれにしますか。",
    )

    private fun acceptIntent(requestId: String, input: SesameChatInput, intent: SesameConversationIntent) {
        if (!sameConversation(input) || !foreground()) return
        if (intent.kind == SesameConversationIntentKind.CLARIFY) {
            clarificationPending = clarification.remember(intent, owner(input), target())
            if (clarificationPending && clarificationJob?.isActive != true) {
                clarificationJob = scope.launch {
                    delay(60_000L)
                    clearClarification()
                }
            }
            finishText(requestId, input, intent.clarification ?: "施錠・解錠・状態確認のどれをしたいか教えてください。")
            return
        }
        val entry = intent.toChatEntry() ?: return
        clearClarification()
        openDeviceRequest(requestId, input, entry)
    }

    private fun openDeviceRequest(requestId: String, input: SesameChatInput, entry: SesameChatEntry) {
        val registered = registration
        val proposal = sesameDeviceProposal(input.text, entry.request, entry.targetName, registered)
        if (entry.request != SesameChatRequest.OPEN &&
            (proposal == null || !LayaDeviceGate.matches(proposal,
                sesameDeviceProposal(input.text, entry.request, entry.targetName, registration)) { sameConversation(input) && foreground() })) {
            finishText(requestId, input, "登録済みの鍵と依頼を照合できません。セサミの登録名と操作を確認してください。送信していません。")
            return
        }
        active = SesameChatDialogRequest(requestId, input, entry, registered, proposal)
    }

    fun prepared(request: SesameChatDialogRequest, pending: SesamePendingAction) {
        if (active?.id == request.id && (request.ownedPending.get() === pending ||
                request.ownedPending.compareAndSet(null, pending))) return
        // A late preparation belongs to the dismissed request, never to the new active dialog.
        SesameFeature.controller(context).interruptOwned(pending)
    }

    fun completed(request: SesameChatDialogRequest, result: SesameOperationResult) {
        if (active?.id != request.id) return
        if (!receipts.complete(request.id, result.operationId)) return
        active = null
        registration = result.registration ?: registration
        deliver(request.input, result.formatChatMessage(), result.spokenMessage(), result.cardMetadata())
    }

    fun closed(request: SesameChatDialogRequest) {
        if (active?.id != request.id) return
        if (request.entry.request == SesameChatRequest.OPEN) {
            active = null
            finishText(request.id, request.input, "セサミの設定画面を閉じました。")
            scope.launch { readRegistration() }
            return
        }
        // A dismissed request only owns its prepare() result, including a retained completion.
        // Before prepare(), no global controller phase, observation, or operation ID is evidence.
        val action = when (request.entry.request) {
            SesameChatRequest.LOCK -> SesameAction.LOCK
            SesameChatRequest.UNLOCK -> SesameAction.UNLOCK
            else -> null
        }
        val result = request.ownedPending.get()?.let { SesameFeature.controller(context).interruptOwned(it) }
            ?: unpreparedSesameCancellation(request.id, request.expectedRegistration, action, System.currentTimeMillis())
        completed(request, result)
    }

    private fun finishText(requestId: String, input: SesameChatInput, reply: String) {
        if (!receipts.complete(requestId, requestId)) return
        deliver(input, reply, reply)
    }

    private fun deliver(
        input: SesameChatInput,
        reply: String,
        speech: String,
        metadata: SesameResultCardMetadata? = null,
    ) {
        // A system confirmation window can pause the Activity without leaving this conversation.
        val pending = PendingSesameReply(input, reply, speech, metadata).takeIf {
            sameConversation(input) && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        }
        if (pending != null) pendingReply = pending else input.onDiscard()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            // History belongs to the original chat even if the user has since left it.
            val messageId = try {
                withContext(NonCancellable) { saveReply(input, reply, metadata) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (pending != null && pendingReply === pending) {
                pending.messageId = messageId
                pending.saved = true
                deliverSavedReply()
            }
        }
    }

    fun deliverSavedReply() {
        val pending = pendingReply?.takeIf { it.saved && foreground() } ?: return
        pendingReply = null
        val input = pending.input
        if (!sameConversation(input)) {
            input.onDiscard()
            return
        }

        val sessionId = input.sessionId
        liveResult = pending.metadata?.takeIf { sessionId != null }?.let { SesameLiveResultCard(pending.reply, it) }
        if (input.voice || sessionId != null) receipts.noteSpeech(pending.speech)
        speechHoldSession = sessionId
        input.onReply(pending.reply, pending.speech)
        if (sessionId == null) {
            speakComposerReply(input.chatId, pending.messageId, pending.speech)
        } else {
            speechJob?.cancel()
            speechJob = scope.launch {
                // Playback publishes its preparing/speaking state before the reply callback returns.
                while (sameConversation(input) && foreground() && voiceSpeaking()) delay(50)
                delay(250)
                if (speechHoldSession == sessionId) speechHoldSession = null
            }
        }
        if (pending.messageId == null) saveFailure(pending.reply)
    }

    private fun discardPendingReply() {
        val pending = pendingReply ?: return
        pendingReply = null
        pending.input.onDiscard()
    }

    fun refreshResult(chatId: Int, metadata: SesameResultCardMetadata) {
        if (busy || !foreground() || currentChatId != chatId) return
        val registered = registration
        if (registered == null || registered.revision != metadata.registrationRevision) {
            openSettings(chatId)
            return
        }
        submitButton(SesameChatEntry(SesameChatRequest.STATUS, registered.name), registered.name + "の状態を再確認")
    }

    fun openSettings(chatId: Int) {
        if (busy || !foreground() || currentChatId != chatId) return
        submitButton(SesameChatEntry(SesameChatRequest.OPEN, null), "セサミの設定を開いて")
    }

    private fun submitButton(entry: SesameChatEntry, text: String) {
        val chatId = currentChatId ?: return
        val token = UUID.randomUUID().toString()
        val sessionId = currentSessionId
        val input = SesameChatInput(chatId, sessionId, token, text, onReply = { reply, spoken ->
            if (sessionId != null) presentLiveCardReply(reply, spoken)
        })
        if (!receipts.accept(SesameUserTurn(chatId, currentSessionId, token), text, foreground(), false)) return
        liveResult = null
        beforeRequest()
        openDeviceRequest(token, input, entry)
    }

    fun background() {
        cancelClassification()
        clearClarification()
        discardPendingReply()
    }

    /** A new, accepted non-key device turn must not leave an earlier key question armed. */
    fun cancelClarificationForOtherDevice() = clearClarification()

    private fun clearClarification() {
        clarification.clear()
        clarificationPending = false
        clarificationJob?.cancel()
        clarificationJob = null
    }

    private fun cancelClassification() {
        val input = routingInput
        val requestId = routingRequestId
        generation++
        routingJob?.cancel()
        routingJob = null
        routingInput = null
        routingRequestId = null
        classifying = false
        if (input != null && requestId != null) finishText(requestId, input, "鍵の依頼を取り消しました。操作は送信していません。")
    }

    fun dispose() {
        disposed = true
        background()
        active?.let(::closed)
        speechJob?.cancel()
        speechHoldSession = null
    }
}

@Composable
internal fun rememberSesameChatConversation(
    chatId: Int?,
    sessionId: Long?,
    modelKey: String,
    createModel: () -> RemoteControlChatModel,
    saveReply: suspend (SesameChatInput, String, SesameResultCardMetadata?) -> Int,
    speakComposerReply: (Int, Int?, String) -> Unit,
    presentLiveCardReply: (String, String) -> Unit,
    beforeRequest: () -> Unit,
    voiceSpeaking: () -> Boolean,
    saveFailure: (String) -> Unit,
): SesameChatConversation {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val latestModel by rememberUpdatedState(createModel)
    val latestSave by rememberUpdatedState(saveReply)
    val latestComposerSpeech by rememberUpdatedState(speakComposerReply)
    val latestLiveCardReply by rememberUpdatedState(presentLiveCardReply)
    val latestBefore by rememberUpdatedState(beforeRequest)
    val latestSpeaking by rememberUpdatedState(voiceSpeaking)
    val latestFailure by rememberUpdatedState(saveFailure)
    val handler = remember(context, lifecycle) {
        SesameChatConversation(
            context, scope, lifecycle,
            createModel = { latestModel() },
            saveReply = { input, reply, metadata -> latestSave(input, reply, metadata) },
            speakComposerReply = { chat, message, speech -> latestComposerSpeech(chat, message, speech) },
            presentLiveCardReply = { reply, speech -> latestLiveCardReply(reply, speech) },
            beforeRequest = { latestBefore() },
            voiceSpeaking = { latestSpeaking() },
            saveFailure = { latestFailure(it) },
        )
    }
    SideEffect { handler.updateOwner(chatId, sessionId, modelKey) }
    val state by lifecycle.currentStateFlow.collectAsState()
    LaunchedEffect(handler, state, chatId) {
        if (state.isAtLeast(Lifecycle.State.RESUMED)) {
            handler.deliverSavedReply()
            handler.readRegistration()
        }
    }
    DisposableEffect(handler, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) handler.background()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            handler.dispose()
        }
    }
    return handler
}

@Composable
internal fun SesameConversationDialogs(handler: SesameChatConversation) {
    handler.active?.let { request ->
        key(request.id) {
            SesameFeatureDialog(
                request = request.entry.request,
                requestedTargetName = request.entry.targetName,
                conversationMode = true,
                forceConfirmation = request.entry.forceConfirmation,
                confirmedInConversation = request.entry.confirmedInConversation,
                expectedRegistration = request.expectedRegistration,
                expectedDeviceProposal = request.deviceProposal,
                conversationRequestId = request.id,
                onPendingPrepared = { handler.prepared(request, it) },
                onOperationFinished = { handler.completed(request, it) },
                onClose = { handler.closed(request) },
            )
        }
    }
}
