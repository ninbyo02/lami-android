package io.github.ninbyo02.lami.sesame

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SesameControllerTest {
    @Test
    fun registrationAndStatusNeverExposeCredentials() = runTest {
        val f = Fixture()
        f.controller.reload()
        f.controller.refresh()

        val state = f.controller.state.value
        assertEquals("玄関", state.registration?.name)
        assertEquals(SesameLockState.LOCKED, state.snapshot?.lockState)
        assertFalse(state.toString().contains(API_KEY))
        assertFalse(state.toString().contains(SECRET_KEY))
        assertTrue(f.api.commands.isEmpty())
        f.assertFinished()
    }

    @Test
    fun readOnlyRegistrationCanRefreshButCannotPrepareAnOperation() = runTest {
        val f = Fixture(config(secretKey = ""))
        f.controller.refresh()
        assertEquals(SesameLockState.LOCKED, f.controller.state.value.snapshot?.lockState)
        assertEquals(false, f.controller.state.value.registration?.canOperate)

        f.controller.prepare(SesameAction.UNLOCK)
        assertNull(f.controller.state.value.pending)
        assertEquals(SesameOperationPhase.ERROR, f.controller.state.value.phase)
        assertTrue(f.api.commands.isEmpty())
        f.assertFinished()
    }

    @Test
    fun sameDeviceBlankFieldsKeepCredentialsButIssueANewRevision() = runTest {
        val f = Fixture()
        val previousRevision = f.store.config!!.revision

        assertTrue(f.controller.save("勝手口", DEVICE_ID.lowercase(), "", ""))
        assertEquals(API_KEY, f.store.config?.apiKey)
        assertEquals(SECRET_KEY, f.store.config?.secretKey)
        assertEquals(DEVICE_ID, f.store.config?.deviceId)
        assertEquals("勝手口", f.controller.state.value.registration?.name)
        assertNotEquals(previousRevision, f.store.config?.revision)
        assertTrue(f.api.commands.isEmpty())
        f.assertFinished()
    }

    @Test
    fun newDeviceCannotInheritTheOldDevicesApiKey() = runTest {
        val f = Fixture()
        assertFalse(f.controller.save("別の鍵", OTHER_DEVICE_ID, "", ""))
        assertEquals(DEVICE_ID, f.store.config?.deviceId)
        assertEquals(API_KEY, f.store.config?.apiKey)
        assertTrue(f.api.commands.isEmpty())
        f.assertFinished()
    }

    @Test
    fun newDeviceWithoutASecretIsReadOnlyAndDoesNotInheritTheOldSecret() = runTest {
        val f = Fixture()
        assertTrue(f.controller.save("別の鍵", OTHER_DEVICE_ID, "new-test-api-key", ""))
        assertEquals("", f.store.config?.secretKey)
        assertEquals(false, f.controller.state.value.registration?.canOperate)
        assertEquals(OTHER_DEVICE_ID, f.controller.state.value.registration?.deviceId)
        assertTrue(f.api.commands.isEmpty())
        f.assertFinished()
    }

    @Test
    fun clearingRegistrationRevokesAnExistingConfirmation() = runTest {
        val f = Fixture()
        val pending = f.prepare(SesameAction.UNLOCK)
        assertTrue(f.controller.clear())

        f.controller.confirm(pending.id) { error("revoked approval reached authentication") }
        assertNull(f.store.config)
        assertNull(f.controller.state.value.registration)
        assertNull(f.controller.state.value.snapshot)
        assertTrue(f.api.commands.isEmpty())
        f.assertFinished()
    }

    @Test
    fun unreadableRegistrationCanBeClearedWithoutLoadingItsCredentials() = runTest {
        val f = Fixture()
        f.controller.reload()
        f.store.loadFailure = IOException("unreadable encrypted settings " + API_KEY)
        f.controller.reload()
        assertNull(f.controller.state.value.registration)
        assertEquals(SesameOperationPhase.ERROR, f.controller.state.value.phase)
        assertFalse(f.controller.state.value.toString().contains(API_KEY))

        assertTrue(f.controller.clear())
        assertNull(f.store.config)
        assertEquals(SesameOperationPhase.IDLE, f.controller.state.value.phase)
        assertTrue(f.api.commands.isEmpty())
        f.assertFinished()
    }

    @Test
    fun failedAuthenticationDoesNotSendAndConsumesTheApproval() = runTest {
        val f = Fixture()
        val pending = f.prepare(SesameAction.UNLOCK)
        f.controller.confirm(pending.id) { false }
        f.controller.confirm(pending.id) { error("failed approval was reused") }

        assertTrue(f.api.commands.isEmpty())
        assertTrue(f.controller.state.value.message.orEmpty().contains("本人確認"))
        f.assertFinished()
    }

    @Test
    fun cancellationBeforeConfirmationDoesNotAuthenticateOrSend() = runTest {
        val f = Fixture()
        val pending = f.prepare(SesameAction.UNLOCK)
        f.controller.cancelPending(pending.id)
        f.controller.confirm(pending.id) { error("cancelled approval reached authentication") }

        assertEquals(0, f.api.reads)
        assertTrue(f.api.commands.isEmpty())
        f.assertFinished()
    }

    @Test
    fun cancellingAnOldIdDoesNotCancelTheNewPendingAction() = runTest {
        val f = Fixture()
        val first = f.prepare(SesameAction.LOCK)
        val second = f.prepare(SesameAction.UNLOCK)
        f.controller.cancelPending(first.id)
        f.controller.confirm(first.id) { error("obsolete approval was accepted") }

        assertEquals(second, f.controller.state.value.pending)
        assertEquals(SesameOperationPhase.AWAITING_CONFIRMATION, f.controller.state.value.phase)
        assertTrue(f.api.commands.isEmpty())
    }

    @Test
    fun leavingTheScreenWhileAuthenticationIsOpenPreventsSending() = runTest {
        val f = Fixture()
        val pending = f.prepare(SesameAction.UNLOCK)
        val entered = CompletableDeferred<Unit>()
        val authorized = CompletableDeferred<Boolean>()
        val confirmation = launch {
            f.controller.confirm(pending.id) {
                entered.complete(Unit)
                authorized.await()
            }
        }
        entered.await()
        assertEquals(SesameOperationPhase.AUTHENTICATING, f.controller.state.value.phase)
        f.controller.cancelPending(pending.id)
        authorized.complete(true)
        confirmation.join()

        assertTrue(f.api.commands.isEmpty())
        assertEquals(SesameOperationPhase.IDLE, f.controller.state.value.phase)
        f.assertFinished()
    }

    @Test
    fun changingSettingsDuringAuthenticationRevokesApprovalEvenWhenSaveIsBusy() = runTest {
        val f = Fixture()
        val pending = f.prepare(SesameAction.UNLOCK)
        val entered = CompletableDeferred<Unit>()
        val authorized = CompletableDeferred<Boolean>()
        val confirmation = launch {
            f.controller.confirm(pending.id) {
                entered.complete(Unit)
                authorized.await()
            }
        }
        entered.await()
        assertFalse(f.controller.save("変更した鍵", DEVICE_ID, "", ""))
        authorized.complete(true)
        confirmation.join()

        assertTrue(f.api.commands.isEmpty())
        assertTrue(f.controller.save("変更した鍵", DEVICE_ID, "", ""))
        assertEquals("変更した鍵", f.controller.state.value.registration?.name)
        f.assertFinished()
    }

    @Test
    fun aChangedRegistrationRevisionInvalidatesAnAuthorizedOperation() = runTest {
        val f = Fixture()
        val pending = f.prepare(SesameAction.UNLOCK)
        f.controller.confirm(pending.id) {
            f.store.config = config(revision = "replacement")
            true
        }

        assertTrue(f.api.commands.isEmpty())
        assertEquals("replacement", f.controller.state.value.registration?.revision)
        assertEquals(SesameOperationPhase.ERROR, f.controller.state.value.phase)
        f.assertFinished()
    }

    @Test
    fun changedCredentialsCannotReuseAnApprovalEvenWithTheSameRevision() = runTest {
        val f = Fixture()
        val pending = f.prepare(SesameAction.UNLOCK)
        f.controller.confirm(pending.id) {
            f.store.config = config(apiKey = "replacement-test-api-key", revision = "original")
            true
        }

        assertTrue(f.api.commands.isEmpty())
        assertEquals(SesameOperationPhase.ERROR, f.controller.state.value.phase)
        f.assertFinished()
    }

    @Test
    fun confirmationExpiresOnMonotonicTimeEvenWhenWallClockMovesBack() = runTest {
        val f = Fixture()
        val pending = f.prepare(SesameAction.UNLOCK)
        f.clock.monotonicMs += 60_000L
        f.clock.wallMs -= 86_400_000L
        f.controller.confirm(pending.id) { error("expired approval reached authentication") }

        assertEquals(0, f.api.reads)
        assertTrue(f.api.commands.isEmpty())
        assertTrue(f.controller.state.value.message.orEmpty().contains("期限"))
        f.assertFinished()
    }

    @Test
    fun anApprovalThatExpiresDuringAuthenticationCannotSend() = runTest {
        val f = Fixture()
        val pending = f.prepare(SesameAction.UNLOCK)
        f.controller.confirm(pending.id) {
            f.clock.advance(60_001L)
            true
        }

        assertTrue(f.api.commands.isEmpty())
        assertTrue(f.controller.state.value.message.orEmpty().contains("期限"))
        f.assertFinished()
    }

    @Test
    fun aMonotonicClockRollbackCannotExtendApproval() = runTest {
        val f = Fixture()
        val pending = f.prepare(SesameAction.UNLOCK)
        f.clock.monotonicMs--
        f.controller.confirm(pending.id) { error("invalid monotonic interval was accepted") }

        assertTrue(f.api.commands.isEmpty())
        f.assertFinished()
    }

    @Test
    fun repeatedConfirmationsNeverQueueOrReuseAPhysicalCommand() = runTest {
        val f = Fixture()
        f.api.status = { _, call ->
            f.snapshot(if (call == 1) SesameLockState.LOCKED else SesameLockState.UNLOCKED)
        }
        val pending = f.prepare(SesameAction.UNLOCK)
        val entered = CompletableDeferred<Unit>()
        val authorized = CompletableDeferred<Boolean>()
        val first = launch {
            f.controller.confirm(pending.id) {
                entered.complete(Unit)
                authorized.await()
            }
        }
        entered.await()
        f.controller.confirm(pending.id) { error("concurrent confirmation was queued") }
        authorized.complete(true)
        first.join()
        f.controller.confirm(pending.id) { error("consumed confirmation was reused") }

        assertEquals(listOf(Command(DEVICE_ID, SesameAction.UNLOCK)), f.api.commands)
        assertEquals(SesameOperationPhase.CONFIRMED, f.controller.state.value.phase)
        f.assertFinished()
    }

    @Test
    fun freshDesiredStateNeedsNeitherACommandNorAuthentication() = runTest {
        for (action in SesameAction.entries) {
            val f = Fixture()
            f.api.status = { _, _ -> f.snapshot(desiredState(action)) }
            val pending = f.prepare(action)
            f.controller.confirm(pending.id) { error("no-op operation asked for authentication") }

            assertTrue(f.api.commands.isEmpty())
            assertEquals(SesameOperationPhase.CONFIRMED, f.controller.state.value.phase)
            assertTrue(f.controller.state.value.message.orEmpty().contains("操作は送信していません"))
            f.assertFinished()
        }
    }

    @Test
    fun oldMissingOrFuturePreflightTimestampsCannotSilentlySkipAnExplicitCommand() = runTest {
        for (timeKind in listOf("old", "missing", "future")) {
            val f = Fixture()
            f.api.status = { _, call ->
                if (call == 1) {
                    f.snapshot(
                        SesameLockState.LOCKED,
                        observedAtMs = when (timeKind) {
                            "old" -> f.clock.wallMs - 120_000L
                            "future" -> f.clock.wallMs + 1_000L
                            else -> null
                        },
                    )
                } else {
                    f.snapshot(SesameLockState.LOCKED)
                }
            }
            val pending = f.prepare(SesameAction.LOCK)
            f.controller.confirm(pending.id) { error("lock must not request unlock authentication") }

            assertEquals(listOf(Command(DEVICE_ID, SesameAction.LOCK)), f.api.commands)
            assertEquals(SesameOperationPhase.CONFIRMED, f.controller.state.value.phase)
            f.assertFinished()
        }
    }

    @Test
    fun anExplicitlyDisconnectedWifiBridgePreventsTheCommand() = runTest {
        val f = Fixture()
        f.api.status = { _, _ -> f.snapshot(SesameLockState.LOCKED, wifiConnected = false) }
        val pending = f.prepare(SesameAction.UNLOCK)
        f.controller.confirm(pending.id) { error("offline operation reached authentication") }

        assertTrue(f.api.commands.isEmpty())
        assertEquals(SesameOperationPhase.ERROR, f.controller.state.value.phase)
        f.assertFinished()
    }

    @Test
    fun absentWifiConnectivityFieldDoesNotPretendTheBridgeIsDisconnected() = runTest {
        val f = Fixture()
        f.api.status = { _, call ->
            f.snapshot(
                if (call == 1) SesameLockState.LOCKED else SesameLockState.UNLOCKED,
                wifiConnected = null,
            )
        }
        val pending = f.prepare(SesameAction.UNLOCK)
        f.controller.confirm(pending.id) { true }

        assertEquals(1, f.api.commands.size)
        assertEquals(SesameOperationPhase.CONFIRMED, f.controller.state.value.phase)
        f.assertFinished()
    }

    @Test
    fun failedPreflightNeverSendsOrExposesAnExceptionMessage() = runTest {
        val f = Fixture()
        f.api.status = { _, _ -> throw IOException("request failed: " + API_KEY + " / " + SECRET_KEY) }
        val pending = f.prepare(SesameAction.UNLOCK)
        f.controller.confirm(pending.id) { error("failed status request reached authentication") }

        assertTrue(f.api.commands.isEmpty())
        assertFalse(f.controller.state.value.toString().contains(API_KEY))
        assertFalse(f.controller.state.value.toString().contains(SECRET_KEY))
        assertEquals(SesameOperationPhase.ERROR, f.controller.state.value.phase)
        f.assertFinished()
    }

    @Test
    fun successfulPostDoesNotConfirmAnOlderButOtherwiseFreshCloudShadow() = runTest {
        val f = Fixture()
        val oldObservation = f.clock.wallMs - f.clock.wallMs % 1_000L - 1_000L
        f.api.status = { _, call ->
            f.snapshot(
                if (call == 1) SesameLockState.LOCKED else SesameLockState.UNLOCKED,
                observedAtMs = oldObservation,
            )
        }
        val pending = f.prepare(SesameAction.UNLOCK)
        f.controller.confirm(pending.id) { true }

        assertEquals(1, f.api.commands.size)
        assertEquals(4, f.api.reads)
        assertEquals(SesameOperationPhase.UNKNOWN, f.controller.state.value.phase)
        f.assertFinished()
    }

    @Test
    fun missingAndFuturePostCommandObservationsNeverConfirmSuccess() = runTest {
        for (future in listOf(false, true)) {
            val f = Fixture()
            f.api.status = { _, call ->
                if (call == 1) f.snapshot(SesameLockState.LOCKED)
                else f.snapshot(
                    SesameLockState.UNLOCKED,
                    observedAtMs = if (future) f.clock.wallMs + 1_000L else null,
                )
            }
            val pending = f.prepare(SesameAction.UNLOCK)
            f.controller.confirm(pending.id) { true }

            assertEquals(1, f.api.commands.size)
            assertEquals(SesameOperationPhase.UNKNOWN, f.controller.state.value.phase)
            f.assertFinished()
        }
    }

    @Test
    fun intermediateAndUnknownStatesDoNotConfirmACommand() = runTest {
        for (after in listOf(SesameLockState.MOVED, SesameLockState.UNKNOWN)) {
            val f = Fixture()
            f.api.status = { _, call ->
                f.snapshot(if (call == 1) SesameLockState.LOCKED else after)
            }
            val pending = f.prepare(SesameAction.UNLOCK)
            f.controller.confirm(pending.id) { true }

            assertEquals(1, f.api.commands.size)
            assertEquals(SesameOperationPhase.UNKNOWN, f.controller.state.value.phase)
            f.assertFinished()
        }
    }

    @Test
    fun disconnectedPostCommandShadowDoesNotConfirmSuccess() = runTest {
        val f = Fixture()
        f.api.status = { _, call ->
            f.snapshot(
                if (call == 1) SesameLockState.LOCKED else SesameLockState.UNLOCKED,
                wifiConnected = call == 1,
            )
        }
        val pending = f.prepare(SesameAction.UNLOCK)
        f.controller.confirm(pending.id) { true }

        assertEquals(1, f.api.commands.size)
        assertEquals(SesameOperationPhase.UNKNOWN, f.controller.state.value.phase)
        f.assertFinished()
    }

    @Test
    fun secondPrecisionObservationAtTheDispatchSecondCanConfirmTheState() = runTest {
        val f = Fixture()
        val dispatchSecond = f.clock.wallMs - f.clock.wallMs % 1_000L
        f.api.status = { _, call ->
            f.snapshot(
                if (call == 1) SesameLockState.LOCKED else SesameLockState.UNLOCKED,
                observedAtMs = dispatchSecond,
            )
        }
        val pending = f.prepare(SesameAction.UNLOCK)
        f.controller.confirm(pending.id) { true }

        assertEquals(1, f.api.commands.size)
        assertEquals(SesameOperationPhase.CONFIRMED, f.controller.state.value.phase)
        f.assertFinished()
    }

    @Test
    fun lostCommandResponseIsNotRetriedAndOnlyTheObservedStateIsConfirmed() = runTest {
        val f = Fixture()
        f.api.onCommand = { _, _ -> throw IOException("timeout with secret " + SECRET_KEY) }
        f.api.status = { _, call ->
            f.snapshot(if (call == 1) SesameLockState.LOCKED else SesameLockState.UNLOCKED)
        }
        val pending = f.prepare(SesameAction.UNLOCK)
        f.controller.confirm(pending.id) { true }

        assertEquals(1, f.api.commands.size)
        assertEquals(SesameOperationPhase.CONFIRMED, f.controller.state.value.phase)
        assertTrue(f.controller.state.value.message.orEmpty().contains("応答は不明"))
        assertFalse(f.controller.state.value.toString().contains(SECRET_KEY))
        f.assertFinished()
    }

    @Test
    fun lostCommandResponseWithoutStateConfirmationStaysUnknownAndIsNotRetried() = runTest {
        val f = Fixture()
        f.api.onCommand = { _, _ -> throw IOException("timeout") }
        val pending = f.prepare(SesameAction.UNLOCK)
        f.controller.confirm(pending.id) { true }

        assertEquals(1, f.api.commands.size)
        assertEquals(4, f.api.reads)
        assertEquals(SesameOperationPhase.UNKNOWN, f.controller.state.value.phase)
        f.assertFinished()
    }

    @Test
    fun wallClockRollbackAfterDispatchCannotConfirmWithAPreDispatchTimestamp() = runTest {
        val f = Fixture()
        f.api.onCommand = { _, _ -> f.clock.wallMs -= 5_000L }
        f.api.status = { _, call ->
            f.snapshot(if (call == 1) SesameLockState.LOCKED else SesameLockState.UNLOCKED)
        }
        val pending = f.prepare(SesameAction.UNLOCK)
        f.controller.confirm(pending.id) { true }

        assertEquals(1, f.api.commands.size)
        assertEquals(SesameOperationPhase.UNKNOWN, f.controller.state.value.phase)
        f.assertFinished()
    }

    @Test
    fun coroutineCancellationBeforeDispatchDoesNotSend() = runTest {
        val f = Fixture()
        val entered = CompletableDeferred<Unit>()
        f.api.status = { _, _ ->
            entered.complete(Unit)
            awaitCancellation()
        }
        val pending = f.prepare(SesameAction.UNLOCK)
        val job = launch { f.controller.confirm(pending.id) { true } }
        entered.await()
        job.cancelAndJoin()

        assertTrue(f.api.commands.isEmpty())
        assertEquals(SesameOperationPhase.IDLE, f.controller.state.value.phase)
        f.assertFinished()
    }

    @Test
    fun coroutineCancellationAfterDispatchNeverClaimsThatTheCommandWasCancelled() = runTest {
        val f = Fixture()
        val entered = CompletableDeferred<Unit>()
        f.api.onCommand = { _, _ ->
            entered.complete(Unit)
            awaitCancellation()
        }
        val pending = f.prepare(SesameAction.UNLOCK)
        val job = launch { f.controller.confirm(pending.id) { true } }
        entered.await()
        job.cancelAndJoin()

        assertEquals(1, f.api.commands.size)
        assertEquals(SesameOperationPhase.UNKNOWN, f.controller.state.value.phase)
        assertTrue(f.controller.state.value.message.orEmpty().contains("届いた可能性"))
        assertFalse(f.controller.state.value.message.orEmpty().contains("送信していません"))
        f.assertFinished()
    }

    @Test
    fun lifecycleCancellationAfterDispatchDoesNotPerformMoreReadsOrReportSuccess() = runTest {
        val f = Fixture()
        val pending = f.prepare(SesameAction.UNLOCK)
        f.api.onCommand = { _, _ -> f.controller.cancelPending(pending.id) }
        f.controller.confirm(pending.id) { true }

        assertEquals(1, f.api.commands.size)
        assertEquals(1, f.api.reads)
        assertEquals(SesameOperationPhase.UNKNOWN, f.controller.state.value.phase)
        f.assertFinished()
    }

    @Test
    fun aNewControllerDoesNotRestoreOrReplayAFormerProcessesConfirmation() = runTest {
        val f = Fixture()
        val pending = f.prepare(SesameAction.UNLOCK)
        val recreated = SesameController(
            store = f.store,
            api = f.api,
            wallClockMs = { f.clock.wallMs },
            monotonicMs = { f.clock.monotonicMs },
            waitMs = { f.clock.advance(it) },
        )
        recreated.reload()
        recreated.confirm(pending.id) { error("old process approval was restored") }

        assertNull(recreated.state.value.pending)
        assertTrue(f.api.commands.isEmpty())
        assertFalse(recreated.state.value.busy)
    }

    @Test
    fun refreshFailureKeepsItsOldObservationTimeAndDoesNotClaimANewState() = runTest {
        val f = Fixture()
        f.controller.refresh()
        val old = f.controller.state.value.snapshot
        f.clock.advance(120_000L)
        f.api.status = { _, _ -> throw IOException("read failed: " + API_KEY) }
        f.controller.refresh()

        assertEquals(old, f.controller.state.value.snapshot)
        assertEquals(SesameOperationPhase.ERROR, f.controller.state.value.phase)
        assertTrue(f.controller.state.value.message.orEmpty().contains("前回の状態"))
        assertFalse(f.controller.state.value.toString().contains(API_KEY))
        f.assertFinished()
    }

    @Test
    fun reopeningAfterAnUnknownCommandDiscardsEvenARecentSnapshotWithoutNetworkRequests() = runTest {
        val f = Fixture()
        val pending = f.prepare(SesameAction.UNLOCK)
        f.controller.confirm(pending.id) { true }
        assertEquals(SesameOperationPhase.UNKNOWN, f.controller.state.value.phase)
        assertTrue(requireNotNull(f.controller.state.value.snapshot).isFresh(f.clock.wallMs))
        assertEquals(1, f.api.commands.size)
        val readsBeforeReopen = f.api.reads

        f.controller.reload()

        assertNull(f.controller.state.value.snapshot)
        assertEquals(DEVICE_ID, f.controller.state.value.registration?.deviceId)
        assertEquals(SesameOperationPhase.IDLE, f.controller.state.value.phase)
        assertEquals(readsBeforeReopen, f.api.reads)
        assertEquals(1, f.api.commands.size)
        f.assertFinished()
    }

    @Test
    fun reopeningAfterAFailedRefreshCannotMakeItsRecentCachedSnapshotCurrentAgain() = runTest {
        val f = Fixture()
        f.controller.refresh()
        f.api.status = { _, _ -> throw IOException("read failed") }
        f.controller.refresh()
        assertEquals(SesameOperationPhase.ERROR, f.controller.state.value.phase)
        assertTrue(requireNotNull(f.controller.state.value.snapshot).isFresh(f.clock.wallMs))
        val readsBeforeReopen = f.api.reads

        f.controller.reload()

        assertNull(f.controller.state.value.snapshot)
        assertEquals(DEVICE_ID, f.controller.state.value.registration?.deviceId)
        assertEquals(SesameOperationPhase.IDLE, f.controller.state.value.phase)
        assertEquals(readsBeforeReopen, f.api.reads)
        assertTrue(f.api.commands.isEmpty())
        f.assertFinished()
    }

    private class Fixture(initialConfig: SesameConfig = config()) {
        val clock = FakeClock()
        val store = MemoryStore(initialConfig)
        val api = FakeApi(clock)
        val controller = SesameController(
            store = store,
            api = api,
            wallClockMs = { clock.wallMs },
            monotonicMs = { clock.monotonicMs },
            waitMs = { clock.advance(it) },
        )

        suspend fun prepare(action: SesameAction): SesamePendingAction {
            controller.prepare(action)
            val pending = controller.state.value.pending
            assertNotNull(pending)
            return requireNotNull(pending)
        }

        fun snapshot(
            state: SesameLockState,
            observedAtMs: Long? = clock.wallMs,
            receivedAtMs: Long = clock.wallMs,
            wifiConnected: Boolean? = true,
        ) = SesameSnapshot(
            lockState = state,
            batteryPercent = 85,
            batteryVoltage = 5.9,
            observedAtMs = observedAtMs,
            receivedAtMs = receivedAtMs,
            wifiConnected = wifiConnected,
        )

        fun assertFinished() {
            assertFalse(controller.state.value.busy)
            assertNull(controller.state.value.pending)
        }
    }

    private class FakeClock {
        var wallMs = 1_800_000_000_123L
        var monotonicMs = 10_000L

        fun advance(durationMs: Long) {
            wallMs += durationMs
            monotonicMs += durationMs
        }
    }

    private class MemoryStore(initial: SesameConfig?) : SesameConfigStore {
        @Volatile
        var config: SesameConfig? = initial
        var loadFailure: Exception? = null

        override fun load(): SesameConfig? {
            loadFailure?.let { throw it }
            return config
        }

        override fun save(config: SesameConfig) {
            this.config = config
        }

        override fun clear() {
            config = null
        }
    }

    private data class Command(val deviceId: String, val action: SesameAction)

    private class FakeApi(private val clock: FakeClock) : SesameApi {
        var reads = 0
        val commands = mutableListOf<Command>()
        var status: suspend (SesameConfig, Int) -> SesameSnapshot = { _, _ ->
            SesameSnapshot(
                lockState = SesameLockState.LOCKED,
                batteryPercent = 85,
                batteryVoltage = 5.9,
                observedAtMs = clock.wallMs,
                receivedAtMs = clock.wallMs,
                wifiConnected = true,
            )
        }
        var onCommand: suspend (SesameConfig, SesameAction) -> Unit = { _, _ -> }

        override suspend fun getStatus(config: SesameConfig): SesameSnapshot {
            reads++
            return status(config, reads)
        }

        override suspend fun sendCommand(config: SesameConfig, action: SesameAction) {
            commands += Command(config.deviceId, action)
            onCommand(config, action)
        }
    }

    private companion object {
        const val DEVICE_ID = "11111111-2222-3333-4444-555555555555"
        const val OTHER_DEVICE_ID = "AAAAAAAA-BBBB-CCCC-DDDD-EEEEEEEEEEEE"
        const val API_KEY = "unit-test-api-key"
        const val SECRET_KEY = "00112233445566778899aabbccddeeff"

        fun config(
            apiKey: String = API_KEY,
            secretKey: String = SECRET_KEY,
            revision: String = "original",
        ) = SesameConfig(
            name = "玄関",
            deviceId = DEVICE_ID,
            apiKey = apiKey,
            secretKey = secretKey,
            revision = revision,
        )

        fun desiredState(action: SesameAction): SesameLockState =
            if (action == SesameAction.LOCK) SesameLockState.LOCKED else SesameLockState.UNLOCKED
    }
}
