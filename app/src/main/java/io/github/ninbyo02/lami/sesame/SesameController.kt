package io.github.ninbyo02.lami.sesame

import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal enum class SesameOperationPhase {
    IDLE,
    READING,
    AWAITING_CONFIRMATION,
    AUTHENTICATING,
    SENDING,
    VERIFYING,
    CONFIRMED,
    UNKNOWN,
    ERROR
}

internal data class SesamePendingAction(
    val id: String,
    val registration: SesameRegistration,
    val action: SesameAction,
    val expiresAtMonotonicMs: Long,
)

internal data class SesameUiState(
    val registration: SesameRegistration? = null,
    val snapshot: SesameSnapshot? = null,
    val busy: Boolean = false,
    val message: String? = null,
    val pending: SesamePendingAction? = null,
    val phase: SesameOperationPhase = SesameOperationPhase.IDLE,
)

/**
 * One registered lock, one explicit command, and an independently verified result.
 *
 * This controller owns no background scope or persisted action queue. The UI must revoke its
 * pending action when it leaves the foreground. A confirmation is bound to the exact registration
 * and credentials, expires on the monotonic clock, and is consumed even when authentication fails.
 * The Android owner should inject elapsedRealtime for a deadline that includes device sleep.
 */
internal class SesameController(
    private val store: SesameConfigStore,
    private val api: SesameApi,
    private val wallClockMs: () -> Long = { System.currentTimeMillis() },
    private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val waitMs: suspend (Long) -> Unit = { delay(it) },
) {
    private val operationMutex = Mutex()
    private val stateGuard = Any()
    private val mutableState = MutableStateFlow(SesameUiState())
    val state: StateFlow<SesameUiState> = mutableState.asStateFlow()

    // Credentials stay private and are released when the pending action is consumed.
    private var pendingConfig: SesameConfig? = null
    private var dispatchId: String? = null

    suspend fun reload() {
        revokeCurrentPending("登録情報を再読み込みしたため、操作の確認を取り消しました。")
        if (!operationMutex.tryLock()) return
        updateState { it.copy(busy = true, phase = SesameOperationPhase.READING, message = null) }
        try {
            val config = readConfig()
            currentCoroutineContext().ensureActive()
            publishRegistration(config)
            // Reloading local settings is not a new device observation. In particular, reopening
            // after an uncertain command or failed refresh must not revalidate its cached shadow.
            updateState { it.copy(snapshot = null, phase = SesameOperationPhase.IDLE) }
        } catch (cancelled: CancellationException) {
            updateState { it.copy(phase = SesameOperationPhase.IDLE, message = "読み込みを中断しました。") }
            throw cancelled
        } catch (_: Exception) {
            updateState {
                it.copy(
                    registration = null,
                    snapshot = null,
                    phase = SesameOperationPhase.ERROR,
                    message = "登録情報を読み込めませんでした。セサミの設定を確認してください。",
                )
            }
        } finally {
            updateState { it.copy(busy = false) }
            operationMutex.unlock()
        }
    }

    /**
     * Empty credentials preserve only the matching device's stored values.
     * A new device without a secret is deliberately registered for read-only use.
     */
    suspend fun save(name: String, deviceId: String, apiKey: String, secretKey: String): Boolean {
        revokeCurrentPending("設定の変更が要求されたため、操作の確認を取り消しました。")
        if (!operationMutex.tryLock()) return false
        updateState { it.copy(busy = true, phase = SesameOperationPhase.READING, message = null) }
        try {
            val normalizedId = normalizeSesameDeviceId(deviceId)
            if (normalizedId == null) {
                failBeforeSending("セサミ本体のUUIDを正しい形式で入力してください。")
                return false
            }
            val previous = withContext(Dispatchers.IO) { store.load() }
            val sameDevice = previous?.takeIf {
                normalizeSesameDeviceId(it.deviceId) == normalizedId
            }
            val config = SesameConfig(
                name = name.trim(),
                deviceId = normalizedId,
                apiKey = apiKey.trim().ifEmpty { sameDevice?.apiKey.orEmpty() },
                secretKey = secretKey.trim().ifEmpty { sameDevice?.secretKey.orEmpty() },
            )
            val validationMessage = validateSesameConfig(config)
            if (validationMessage != null) {
                failBeforeSending(validationMessage)
                return false
            }
            withContext(Dispatchers.IO) { store.save(config) }
            currentCoroutineContext().ensureActive()
            publishRegistration(config)
            updateState {
                it.copy(
                    snapshot = null,
                    phase = SesameOperationPhase.IDLE,
                    message = if (config.registration().canOperate) {
                        "セサミの設定を保存しました。鍵の操作は送信していません。"
                    } else {
                        "状態確認用の設定を保存しました。操作にはシークレットキーが必要です。"
                    },
                )
            }
            return true
        } catch (cancelled: CancellationException) {
            updateState { it.copy(phase = SesameOperationPhase.IDLE, message = "設定の保存を中断しました。再読み込みして確認してください。") }
            throw cancelled
        } catch (_: Exception) {
            failBeforeSending("設定を保存できませんでした。入力内容と端末の保存状態を確認してください。")
            return false
        } finally {
            updateState { it.copy(busy = false) }
            operationMutex.unlock()
        }
    }

    suspend fun clear(): Boolean {
        revokeCurrentPending("登録解除が要求されたため、操作の確認を取り消しました。")
        if (!operationMutex.tryLock()) return false
        updateState { it.copy(busy = true, phase = SesameOperationPhase.READING, message = null) }
        try {
            withContext(Dispatchers.IO) { store.clear() }
            currentCoroutineContext().ensureActive()
            publishRegistration(null)
            updateState {
                it.copy(
                    snapshot = null,
                    phase = SesameOperationPhase.IDLE,
                    message = "この端末のセサミ登録を解除しました。鍵の操作は送信していません。",
                )
            }
            return true
        } catch (cancelled: CancellationException) {
            updateState { it.copy(phase = SesameOperationPhase.IDLE, message = "登録解除を中断しました。再読み込みして確認してください。") }
            throw cancelled
        } catch (_: Exception) {
            failBeforeSending("登録を解除できませんでした。もう一度お試しください。")
            return false
        } finally {
            updateState { it.copy(busy = false) }
            operationMutex.unlock()
        }
    }

    suspend fun refresh() {
        if (!operationMutex.tryLock()) return
        revokeCurrentPending("状態を更新するため、操作の確認を取り消しました。")
        updateState { it.copy(busy = true, phase = SesameOperationPhase.READING, message = "状態を確認しています。") }
        try {
            val config = readConfig()
            currentCoroutineContext().ensureActive()
            publishRegistration(config)
            if (config == null) {
                failBeforeSending("先にセサミを登録してください。")
                return
            }
            val snapshot = readStatus(config)
            currentCoroutineContext().ensureActive()
            updateState {
                it.copy(
                    snapshot = snapshot,
                    phase = if (isCurrent(snapshot) && snapshot.wifiConnected != false &&
                        snapshot.lockState in setOf(SesameLockState.LOCKED, SesameLockState.UNLOCKED)
                    ) SesameOperationPhase.IDLE else SesameOperationPhase.UNKNOWN,
                    message = snapshotMessage(snapshot),
                )
            }
        } catch (cancelled: CancellationException) {
            updateState { it.copy(phase = SesameOperationPhase.IDLE, message = "状態の確認を中断しました。") }
            throw cancelled
        } catch (_: Exception) {
            // A failed refresh must not make a previously fetched shadow look newly confirmed.
            updateState {
                it.copy(
                    phase = SesameOperationPhase.ERROR,
                    message = "状態を取得できませんでした。表示中の情報は前回の状態です。接続とAPIキーを確認してください。",
                )
            }
        } finally {
            updateState { it.copy(busy = false) }
            operationMutex.unlock()
        }
    }

    /** Preparing an action never sends a command or asks for biometric authentication. */
    suspend fun prepare(action: SesameAction) {
        if (!operationMutex.tryLock()) return
        revokeCurrentPending("操作の確認をやり直しました。")
        updateState { it.copy(busy = true, phase = SesameOperationPhase.READING, message = null) }
        try {
            val config = readConfig()
            currentCoroutineContext().ensureActive()
            publishRegistration(config)
            if (config == null) {
                failBeforeSending("先にセサミを登録してください。")
                return
            }
            val registration = config.registration()
            if (!registration.canOperate) {
                failBeforeSending("この登録は状態確認専用です。操作にはシークレットキーを登録してください。")
                return
            }
            val pending = SesamePendingAction(
                id = UUID.randomUUID().toString(),
                registration = registration,
                action = action,
                expiresAtMonotonicMs = monotonicMs() + CONFIRMATION_LIFETIME_MS,
            )
            synchronized(stateGuard) {
                pendingConfig = config
                mutableState.value = mutableState.value.copy(
                    pending = pending,
                    phase = SesameOperationPhase.AWAITING_CONFIRMATION,
                    message = confirmationMessage(mutableState.value.snapshot, action),
                )
            }
        } catch (cancelled: CancellationException) {
            updateState { it.copy(phase = SesameOperationPhase.IDLE, message = "操作の準備を中断しました。") }
            throw cancelled
        } catch (_: Exception) {
            failBeforeSending("登録情報を確認できませんでした。鍵の操作は送信していません。")
        } finally {
            updateState { it.copy(busy = false) }
            operationMutex.unlock()
        }
    }

    /** Safe to call from a lifecycle callback while authentication or network I/O is suspended. */
    fun cancelPending(id: String) {
        revokePending(id, "操作を取り消しました。鍵の操作は送信していません。")
    }

    suspend fun confirm(
        pendingId: String,
        authorize: suspend (SesamePendingAction) -> Boolean,
    ) {
        // Never queue a second physical action behind an in-flight one.
        if (!operationMutex.tryLock()) return
        var claimed: SesamePendingAction? = null
        var sendAttempted = false
        try {
            val captured = synchronized(stateGuard) {
                val pending = mutableState.value.pending
                val config = pendingConfig
                if (pending?.id == pendingId && config != null &&
                    mutableState.value.phase == SesameOperationPhase.AWAITING_CONFIRMATION
                ) pending to config else null
            } ?: return
            val (pending, originalConfig) = captured
            claimed = pending
            updateState {
                it.copy(busy = true, phase = SesameOperationPhase.READING, message = "操作前に接続と状態を確認しています。")
            }
            if (!pendingIsValid(pending)) return
            val config = matchingConfig(pending, originalConfig) ?: return
            val before = readStatus(config)
            currentCoroutineContext().ensureActive()
            if (!pendingIsValid(pending)) return
            updateState { it.copy(snapshot = before) }
            if (before.wifiConnected == false) {
                failBeforeSending("Wi-Fi機器が切断されています。鍵の操作は送信していません。")
                return
            }
            if (isCurrent(before) && isDesired(before, pending.action)) {
                updateState {
                    it.copy(
                        phase = SesameOperationPhase.CONFIRMED,
                        message = "直近の情報で、すでに" + actionLabel(pending.action) +
                            "状態であることを確認しました。操作は送信していません。",
                    )
                }
                return
            }

            if (pending.action == SesameAction.UNLOCK) {
                updateState {
                    it.copy(
                        phase = SesameOperationPhase.AUTHENTICATING,
                        message = if (isCurrent(before)) {
                            "解錠するには端末の本人確認が必要です。"
                        } else {
                            "現在の鍵の状態は未確認です。指定した鍵を解錠するには端末の本人確認が必要です。"
                        },
                    )
                }
                if (!pendingIsValid(pending)) return
                val remainingMs = pending.expiresAtMonotonicMs - monotonicMs()
                if (remainingMs !in 1L..CONFIRMATION_LIFETIME_MS) {
                    revokePending(pending.id, "操作の確認期限が切れました。操作を選び直してください。")
                    return
                }
                val authorized = withTimeoutOrNull(remainingMs) { authorize(pending) }
                currentCoroutineContext().ensureActive()
                if (!pendingIsValid(pending)) return
                if (authorized != true) {
                    updateState {
                        it.copy(
                            phase = SesameOperationPhase.IDLE,
                            message = if (authorized == null) {
                                "本人確認の時間が切れました。鍵の操作は送信していません。"
                            } else {
                                "本人確認が完了しなかったため、鍵の操作は送信していません。"
                            },
                        )
                    }
                    return
                }
            }

            // Re-read after authentication. Even a same-revision credential replacement revokes
            // this approval; UI state and device names alone are not authority to send a command.
            val currentConfig = matchingConfig(pending, originalConfig) ?: return
            currentCoroutineContext().ensureActive()
            if (!pendingIsValid(pending)) return
            val sentAtMs = wallClockMs()
            if (sentAtMs < 0) {
                failBeforeSending("端末の日時を確認してください。鍵の操作は送信していません。")
                return
            }
            val admitted = synchronized(stateGuard) {
                if (!pendingIsValid(pending)) {
                    false
                } else {
                    dispatchId = pending.id
                    sendAttempted = true
                    mutableState.value = mutableState.value.copy(
                        phase = SesameOperationPhase.SENDING,
                        message = actionLabel(pending.action) + "を要求しています。",
                    )
                    true
                }
            }
            if (!admitted) return

            var commandResponseMissing = false
            try {
                // This is the only mutating API call. A timeout or lost response is not retried.
                api.sendCommand(currentConfig, pending.action)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                commandResponseMissing = true
            }
            currentCoroutineContext().ensureActive()
            if (!pendingIsAttached(pending)) return
            updateState {
                it.copy(
                    phase = SesameOperationPhase.VERIFYING,
                    message = if (commandResponseMissing) {
                        "送信の応答を確認できませんでした。再送せず、状態だけを確認しています。"
                    } else {
                        "要求は受け付けられました。実際の鍵の状態を確認しています。"
                    },
                )
            }
            val verified = verifyAfterCommand(currentConfig, pending, sentAtMs)
            currentCoroutineContext().ensureActive()
            if (!pendingIsAttached(pending)) return
            updateState {
                it.copy(
                    phase = if (verified) SesameOperationPhase.CONFIRMED else SesameOperationPhase.UNKNOWN,
                    message = if (verified) {
                        if (commandResponseMissing) {
                            "送信の応答は不明ですが、取得した最新の情報で" +
                                actionLabel(pending.action) + "状態を確認しました。"
                        } else {
                            "取得した最新の情報で" + actionLabel(pending.action) + "状態を確認しました。"
                        }
                    } else {
                        "操作後の状態を確認できませんでした。再送はしていません。状態を更新するか、公式アプリや実際の鍵で確認してください。"
                    },
                )
            }
        } catch (cancelled: CancellationException) {
            if (claimed != null) {
                updateState {
                    it.copy(
                        phase = if (sendAttempted) SesameOperationPhase.UNKNOWN else SesameOperationPhase.IDLE,
                        message = if (sendAttempted) RESULT_UNKNOWN_MESSAGE
                            else "操作を中断しました。鍵の操作は送信していません。",
                    )
                }
            }
            throw cancelled
        } catch (_: Exception) {
            if (claimed != null) {
                updateState {
                    it.copy(
                        phase = if (sendAttempted) SesameOperationPhase.UNKNOWN else SesameOperationPhase.ERROR,
                        message = if (sendAttempted) RESULT_UNKNOWN_MESSAGE
                            else "接続・登録情報・本人確認を確認できませんでした。鍵の操作は送信していません。",
                    )
                }
            }
        } finally {
            val pending = claimed
            if (pending != null) {
                synchronized(stateGuard) {
                    if (mutableState.value.pending?.id == pending.id) {
                        pendingConfig = null
                        mutableState.value = mutableState.value.copy(pending = null)
                    }
                    if (dispatchId == pending.id) dispatchId = null
                    mutableState.value = mutableState.value.copy(busy = false)
                }
            }
            operationMutex.unlock()
        }
    }

    private suspend fun verifyAfterCommand(
        config: SesameConfig,
        pending: SesamePendingAction,
        sentAtMs: Long,
    ): Boolean = withTimeoutOrNull(VERIFICATION_WINDOW_MS) {
        // The cloud timestamp has second precision. Do not manufacture an observation timestamp
        // from the HTTP receipt time, and do not treat a pre-command cached state as confirmation.
        val earliestObservationMs = sentAtMs - sentAtMs % 1_000L
        repeat(VERIFICATION_READS) { attempt ->
            currentCoroutineContext().ensureActive()
            if (!pendingIsAttached(pending)) return@withTimeoutOrNull false
            if (attempt > 0) waitMs(VERIFICATION_INTERVAL_MS)
            if (!pendingIsAttached(pending)) return@withTimeoutOrNull false
            val snapshot = try {
                withTimeoutOrNull(VERIFICATION_READ_TIMEOUT_MS) { api.getStatus(config) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (snapshot != null && pendingIsAttached(pending)) {
                updateState { it.copy(snapshot = snapshot) }
                if (snapshot.wifiConnected != false && isCurrent(snapshot) &&
                    isDesired(snapshot, pending.action) &&
                    snapshot.receivedAtMs >= sentAtMs &&
                    (snapshot.observedAtMs ?: -1L) >= earliestObservationMs
                ) return@withTimeoutOrNull true
            }
        }
        false
    } ?: false

    private suspend fun readStatus(config: SesameConfig): SesameSnapshot =
        withTimeoutOrNull(READ_TIMEOUT_MS) { api.getStatus(config) }
            ?: throw IllegalStateException("Sesame status unavailable")

    private suspend fun readConfig(): SesameConfig? {
        val config = withContext(Dispatchers.IO) { store.load() }
        if (config != null && validateSesameConfig(config) != null) {
            throw IllegalStateException("Invalid Sesame registration")
        }
        return config
    }

    private suspend fun matchingConfig(
        pending: SesamePendingAction,
        original: SesameConfig,
    ): SesameConfig? {
        val current = readConfig()
        currentCoroutineContext().ensureActive()
        if (!pendingIsValid(pending)) return null
        if (current == null || current.registration() != pending.registration ||
            current.revision != original.revision ||
            current.name != original.name ||
            current.deviceId != original.deviceId ||
            current.apiKey != original.apiKey ||
            current.secretKey != original.secretKey
        ) {
            publishRegistration(current)
            failBeforeSending("登録情報が変更されたため、操作の確認を取り消しました。操作を選び直してください。")
            return null
        }
        return current
    }

    private fun publishRegistration(config: SesameConfig?) {
        val registration = config?.registration()
        updateState {
            it.copy(
                registration = registration,
                snapshot = it.snapshot.takeIf { _ -> it.registration == registration },
            )
        }
    }

    private fun pendingIsValid(pending: SesamePendingAction): Boolean = synchronized(stateGuard) {
        if (mutableState.value.pending != pending || pendingConfig == null) return@synchronized false
        val remaining = pending.expiresAtMonotonicMs - monotonicMs()
        if (remaining !in 1L..CONFIRMATION_LIFETIME_MS) {
            revokePending(pending.id, "操作の確認期限が切れました。操作を選び直してください。")
            return@synchronized false
        }
        true
    }

    private fun pendingIsAttached(pending: SesamePendingAction): Boolean =
        synchronized(stateGuard) { mutableState.value.pending == pending }

    private fun revokeCurrentPending(message: String) {
        synchronized(stateGuard) {
            mutableState.value.pending?.id?.let { revokePending(it, message) }
        }
    }

    private fun revokePending(id: String, message: String) {
        synchronized(stateGuard) {
            if (mutableState.value.pending?.id != id) return
            val mayHaveBeenSent = dispatchId == id
            pendingConfig = null
            mutableState.value = mutableState.value.copy(
                pending = null,
                phase = if (mayHaveBeenSent) SesameOperationPhase.UNKNOWN else SesameOperationPhase.IDLE,
                message = if (mayHaveBeenSent) RESULT_UNKNOWN_MESSAGE else message,
            )
        }
    }

    private fun failBeforeSending(message: String) {
        updateState { it.copy(phase = SesameOperationPhase.ERROR, message = message) }
    }

    private fun updateState(transform: (SesameUiState) -> SesameUiState) {
        synchronized(stateGuard) {
            mutableState.value = transform(mutableState.value)
        }
    }

    private fun isCurrent(snapshot: SesameSnapshot): Boolean {
        val now = wallClockMs()
        return snapshot.isFresh(now) &&
            snapshot.observedAtMs?.let { it <= now } == true &&
            snapshot.receivedAtMs <= now
    }

    private fun isDesired(snapshot: SesameSnapshot, action: SesameAction): Boolean =
        snapshot.lockState == when (action) {
            SesameAction.LOCK -> SesameLockState.LOCKED
            SesameAction.UNLOCK -> SesameLockState.UNLOCKED
        }

    private fun snapshotMessage(snapshot: SesameSnapshot): String = when {
        snapshot.wifiConnected == false ->
            "Wi-Fi機器が切断されています。表示中の情報は前回の状態です。"
        !isCurrent(snapshot) ->
            "クラウドの前回の状態です。現在の鍵の状態は確認できていません。"
        snapshot.lockState !in setOf(SesameLockState.LOCKED, SesameLockState.UNLOCKED) ->
            "施錠・解錠のどちらの状態か確認できませんでした。"
        else -> "鍵の状態を取得しました。"
    }

    private fun confirmationMessage(snapshot: SesameSnapshot?, action: SesameAction): String {
        val prefix = if (snapshot == null || !isCurrent(snapshot) || snapshot.wifiConnected == false) {
            "現在の鍵の状態は未確認です。"
        } else {
            ""
        }
        return prefix + "対象の鍵と" + actionLabel(action) + "操作を確認してください。" +
            if (action == SesameAction.UNLOCK) "解錠には端末の本人確認が必要です。" else ""
    }

    private fun actionLabel(action: SesameAction): String =
        if (action == SesameAction.LOCK) "施錠" else "解錠"

    private companion object {
        const val CONFIRMATION_LIFETIME_MS = 60_000L
        const val READ_TIMEOUT_MS = 8_000L
        const val VERIFICATION_WINDOW_MS = 6_000L
        const val VERIFICATION_READ_TIMEOUT_MS = 2_000L
        const val VERIFICATION_INTERVAL_MS = 1_000L
        const val VERIFICATION_READS = 3
        const val RESULT_UNKNOWN_MESSAGE =
            "鍵への要求が届いた可能性があります。操作結果は未確認で、再送はしていません。状態を更新して確認してください。"
    }
}
