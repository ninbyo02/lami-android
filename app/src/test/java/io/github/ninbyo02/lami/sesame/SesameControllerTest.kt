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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SesameControllerTest {
    @Test
    fun registrationAndStatusNeverExposeCredentials() = runTest {
        val f = Fixture()
        f.controller.reload()
        val result = requireNotNull(f.controller.refresh())

        assertEquals(SesameOperationOutcome.CONFIRMED, result.outcome)
        assertNull(result.action)
        assertFalse(result.commandAttempted)
        assertEquals(f.clock.wallMs, result.completedAtMs)
        assertEquals(f.controller.state.value.snapshot, result.snapshot)
        assertFalse(result.toString().contains(API_KEY))
        assertFalse(result.toString().contains(SECRET_KEY))
        val state = f.controller.state.value
        assertEquals("玄関", state.registration?.name)
        assertEquals(SesameLockState.LOCKED, state.snapshot?.lockState)
        assertFalse(state.toString().contains(API_KEY))
        assertFalse(state.toString().contains(SECRET_KEY))
        assertTrue(f.api.commands.isEmpty())
        f.assertFinished()
    }

    @Test
    fun changedRegistrationCannotEnterConversationReadOrPrepare() = runTest {
        val f = Fixture()
        val original = requireNotNull(f.store.config).registration()
        val changed = original.copy(revision = "previous-revision")
        val status = requireNotNull(f.controller.refresh(expectedRegistration = changed))
        assertEquals(SesameOperationOutcome.CANCELLED, status.outcome)
        assertFalse(status.commandAttempted)
        assertNull(f.controller.prepare(SesameAction.UNLOCK, expectedRegistration = changed))
        assertEquals(0, f.api.reads)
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
        val result = requireNotNull(f.controller.confirm(pending.id) { false })
        assertNull(f.controller.confirm(pending.id) { error("failed approval was reused") })

        assertEquals(SesameOperationOutcome.CANCELLED, result.outcome)
        assertEquals(pending.id, result.operationId)
        assertEquals(pending.registration, result.registration)
        assertEquals(SesameAction.UNLOCK, result.action)
        assertFalse(result.commandAttempted)
        assertTrue(f.api.commands.isEmpty())
        assertTrue(f.controller.state.value.message.orEmpty().contains("本人確認"))
        f.assertFinished()
    }

    @Test
    fun cancellationBeforeConfirmationDoesNotAuthenticateOrSend() = runTest {
        val f = Fixture()
        val pending = f.prepare(SesameAction.UNLOCK)
        f.controller.cancelPending(pending.id)
        assertNull(f.controller.confirm(pending.id) { error("cancelled approval reached authentication") })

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
        assertNull(f.controller.confirm(first.id) { error("obsolete approval was accepted") })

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
        var result: SesameOperationResult? = null
        val confirmation = launch {
            result = f.controller.confirm(pending.id) {
                entered.complete(Unit)
                authorized.await()
            }
        }
        entered.await()
        assertEquals(SesameOperationPhase.AUTHENTICATING, f.controller.state.value.phase)
        f.controller.cancelPending(pending.id)
        authorized.complete(true)
        confirmation.join()

        assertEquals(SesameOperationOutcome.CANCELLED, result?.outcome)
        assertFalse(requireNotNull(result).commandAttempted)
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
        val result = f.controller.confirm(pending.id) {
            f.store.config = config(revision = "replacement")
            true
        }

        assertEquals(SesameOperationOutcome.CANCELLED, result?.outcome)
        assertEquals(pending.registration, result?.registration)
        assertFalse(requireNotNull(result).commandAttempted)
        assertTrue(f.api.commands.isEmpty())
        assertEquals("replacement", f.controller.state.value.registration?.revision)
        assertEquals(SesameOperationPhase.ERROR, f.controller.state.value.phase)
        f.assertFinished()
    }

    @Test
    fun changedCredentialsCannotReuseAnApprovalEvenWithTheSameRevision() = runTest {
        val f = Fixture()
        val pending = f.prepare(SesameAction.UNLOCK)
        val result = f.controller.confirm(pending.id) {
            f.store.config = config(apiKey = "replacement-test-api-key", revision = "original")
            true
        }

        assertEquals(SesameOperationOutcome.CANCELLED, result?.outcome)
        assertFalse(requireNotNull(result).commandAttempted)
        assertFalse(result.toString().contains("replacement-test-api-key"))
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
        val result = f.controller.confirm(pending.id) { error("expired approval reached authentication") }

        assertEquals(0, f.api.reads)
        assertEquals(SesameOperationOutcome.CANCELLED, result?.outcome)
        assertFalse(requireNotNull(result).commandAttempted)
        assertTrue(f.api.commands.isEmpty())
        assertTrue(f.controller.state.value.message.orEmpty().contains("期限"))
        f.assertFinished()
    }

    @Test
    fun anApprovalThatExpiresDuringAuthenticationCannotSend() = runTest {
        val f = Fixture()
        val pending = f.prepare(SesameAction.UNLOCK)
        val result = f.controller.confirm(pending.id) {
            f.clock.advance(60_001L)
            true
        }

        assertEquals(SesameOperationOutcome.CANCELLED, result?.outcome)
        assertFalse(requireNotNull(result).commandAttempted)
        assertTrue(f.api.commands.isEmpty())
        assertTrue(f.controller.state.value.message.orEmpty().contains("期限"))
        f.assertFinished()
    }

    @Test
    fun aMonotonicClockRollbackCannotExtendApproval() = runTest {
        val f = Fixture()
        val pending = f.prepare(SesameAction.UNLOCK)
        f.clock.monotonicMs--
        val result = f.controller.confirm(pending.id) { error("invalid monotonic interval was accepted") }

        assertEquals(SesameOperationOutcome.CANCELLED, result?.outcome)
        assertFalse(requireNotNull(result).commandAttempted)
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
        var result: SesameOperationResult? = null
        val first = launch {
            result = f.controller.confirm(pending.id) {
                entered.complete(Unit)
                authorized.await()
            }
            f.assertFinished() // The result cannot be published before finally has cleaned up.
        }
        entered.await()
        assertNull(f.controller.confirm(pending.id) { error("concurrent confirmation was queued") })
        authorized.complete(true)
        first.join()
        assertNull(f.controller.confirm(pending.id) { error("consumed confirmation was reused") })

        assertEquals(SesameOperationOutcome.CONFIRMED, result?.outcome)
        assertEquals(pending.id, result?.operationId)
        assertTrue(requireNotNull(result).commandAttempted)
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
            val result = requireNotNull(f.controller.confirm(pending.id) { error("no-op operation asked for authentication") })

            assertEquals(SesameOperationOutcome.ALREADY_SATISFIED, result.outcome)
            assertEquals(action, result.action)
            assertEquals(pending.id, result.operationId)
            assertEquals(desiredState(action), result.snapshot?.lockState)
            assertFalse(result.commandAttempted)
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
        val result = requireNotNull(f.controller.confirm(pending.id) { error("offline operation reached authentication") })

        assertEquals(SesameOperationOutcome.FAILED, result.outcome)
        assertEquals(false, result.snapshot?.wifiConnected)
        assertFalse(result.commandAttempted)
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
        val result = requireNotNull(f.controller.confirm(pending.id) { error("failed status request reached authentication") })

        assertEquals(SesameOperationOutcome.FAILED, result.outcome)
        assertFalse(result.commandAttempted)
        assertNull(result.snapshot)
        assertFalse(result.toString().contains(API_KEY))
        assertFalse(result.toString().contains(SECRET_KEY))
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
        val result = requireNotNull(f.controller.confirm(pending.id) { true })

        assertEquals(SesameOperationOutcome.UNKNOWN, result.outcome)
        assertTrue(result.commandAttempted)
        assertEquals(pending.id, result.operationId)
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
        val result = requireNotNull(f.controller.confirm(pending.id) { true })

        assertEquals(SesameOperationOutcome.CONFIRMED, result.outcome)
        assertTrue(result.commandAttempted)
        assertEquals(pending.id, result.operationId)
        assertEquals(SesameLockState.UNLOCKED, result.snapshot?.lockState)
        assertEquals(f.clock.wallMs, result.completedAtMs)
        assertEquals(1, f.api.commands.size)
        assertEquals(SesameOperationPhase.CONFIRMED, f.controller.state.value.phase)
        f.assertFinished()
    }

    @Test
    fun aClockDifferenceWithTheCloudDoesNotHideTheConfirmedPosition() = runTest {
        for (cloudOffsetMs in listOf(2_000L, -2_000L)) {
            val f = Fixture()
            val localSecond = f.clock.wallMs - f.clock.wallMs % 1_000L
            val cloudSecond = localSecond + cloudOffsetMs
            f.api.status = { _, call ->
                f.snapshot(
                    state = if (call == 1) SesameLockState.LOCKED else SesameLockState.UNLOCKED,
                    observedAtMs = if (call == 1) cloudSecond - 8_000L else cloudSecond,
                ).copy(serverDateMs = cloudSecond)
            }
            val pending = f.prepare(SesameAction.UNLOCK)
            val result = requireNotNull(f.controller.confirm(pending.id) { true })

            assertEquals(SesameOperationOutcome.CONFIRMED, result.displayOutcome)
            assertTrue(result.formatChatMessage().contains("クラウドの観測時刻"))
            assertTrue(result.spokenMessage().contains("解錠状態を確認しました。"))
            assertEquals(1, f.api.commands.size)
            assertEquals(2, f.api.reads)
            f.assertFinished()
        }
    }

    @Test
    fun aCloudObservationBeforeDispatchStaysUnconfirmedWhenTheHandsetClockIsBehind() = runTest {
        val f = Fixture()
        val cloudSecond = f.clock.wallMs - f.clock.wallMs % 1_000L + 2_000L
        f.api.status = { _, call ->
            f.snapshot(
                state = if (call == 1) SesameLockState.LOCKED else SesameLockState.UNLOCKED,
                observedAtMs = if (call == 1) cloudSecond - 8_000L else cloudSecond - 1_000L,
            ).copy(serverDateMs = cloudSecond)
        }
        val pending = f.prepare(SesameAction.UNLOCK)
        val result = requireNotNull(f.controller.confirm(pending.id) { true })

        assertEquals(SesameOperationOutcome.UNKNOWN, result.displayOutcome)
        assertEquals(1, f.api.commands.size)
        assertEquals(4, f.api.reads)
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
        val result = requireNotNull(f.controller.confirm(pending.id) { true })

        assertEquals(SesameOperationOutcome.CONFIRMED, result.outcome)
        assertTrue(result.commandAttempted)
        assertEquals(pending.id, result.operationId)
        assertEquals(SesameLockState.UNLOCKED, result.snapshot?.lockState)
        assertEquals(f.clock.wallMs, result.completedAtMs)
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
        val result = requireNotNull(f.controller.confirm(pending.id) { true })

        assertEquals(SesameOperationOutcome.UNKNOWN, result.outcome)
        assertTrue(result.commandAttempted)
        assertEquals(pending.id, result.operationId)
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
        val result = requireNotNull(f.controller.confirm(pending.id) { true })

        assertEquals(SesameOperationOutcome.UNKNOWN, result.outcome)
        assertTrue(result.commandAttempted)
        assertEquals(pending.id, result.operationId)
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
        var returned = false
        val job = launch {
            f.controller.confirm(pending.id) { true }
            returned = true
        }
        entered.await()
        job.cancelAndJoin()
        assertFalse(returned)
        assertTrue(job.isCancelled)

        assertTrue(f.api.commands.isEmpty())
        assertEquals(SesameOperationPhase.IDLE, f.controller.state.value.phase)
        f.assertFinished()
        val retained = f.controller.interruptOwned(pending)
        assertEquals(pending.id, retained.operationId)
        assertEquals(SesameOperationOutcome.CANCELLED, retained.outcome)
        assertFalse(retained.commandAttempted)
        assertNull(retained.snapshot)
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
        var returned = false
        val job = launch {
            f.controller.confirm(pending.id) { true }
            returned = true
        }
        entered.await()
        job.cancelAndJoin()
        assertFalse(returned)
        assertTrue(job.isCancelled)

        assertEquals(1, f.api.commands.size)
        assertEquals(SesameOperationPhase.UNKNOWN, f.controller.state.value.phase)
        assertTrue(f.controller.state.value.message.orEmpty().contains("届いた可能性"))
        assertFalse(f.controller.state.value.message.orEmpty().contains("送信していません"))
        f.assertFinished()
        val retained = f.controller.interruptOwned(pending)
        assertEquals(pending.id, retained.operationId)
        assertEquals(SesameOperationOutcome.UNKNOWN, retained.outcome)
        assertTrue(retained.commandAttempted)
        assertSame(retained, f.controller.interruptOwned(pending))
    }

    @Test
    fun lifecycleCancellationAfterDispatchDoesNotPerformMoreReadsOrReportSuccess() = runTest {
        val f = Fixture()
        val pending = f.prepare(SesameAction.UNLOCK)
        f.api.onCommand = { _, _ -> f.controller.cancelPending(pending.id) }
        val result = requireNotNull(f.controller.confirm(pending.id) { true })

        assertEquals(SesameOperationOutcome.UNKNOWN, result.outcome)
        assertTrue(result.commandAttempted)
        assertEquals(pending.id, result.operationId)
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
        val result = requireNotNull(f.controller.refresh())

        assertEquals(SesameOperationOutcome.FAILED, result.outcome)
        assertEquals(old, result.snapshot)
        assertFalse(result.commandAttempted)
        assertNull(result.action)
        assertFalse(result.safeMessage.contains(API_KEY))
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

    @Test
    fun eachRefreshReturnsItsOwnStatusResultAndReleasesTheOperationLock() = runTest {
        val f = Fixture()
        val first = requireNotNull(f.controller.refresh())
        f.assertFinished()
        val second = requireNotNull(f.controller.refresh())
        f.assertFinished()

        assertNotEquals(first.operationId, second.operationId)
        assertEquals(SesameOperationOutcome.CONFIRMED, second.outcome)
        assertNull(second.action)
        assertFalse(second.commandAttempted)
        assertEquals(config().registration(), second.registration)
        assertEquals(f.clock.wallMs, second.snapshot?.observedAtMs)
        assertEquals(85, second.snapshot?.batteryPercent)
        assertEquals(2, f.api.reads)
        assertTrue(f.api.commands.isEmpty())
    }

    @Test
    fun uncertainStatusReadsReturnUnknownEvenWhenTheHttpReadSucceeded() = runTest {
        val f = Fixture()
        val observations = listOf(
            f.snapshot(SesameLockState.LOCKED, observedAtMs = f.clock.wallMs - 60_001L),
            f.snapshot(SesameLockState.LOCKED, observedAtMs = null),
            f.snapshot(SesameLockState.LOCKED, observedAtMs = f.clock.wallMs + 1L),
            f.snapshot(SesameLockState.LOCKED, receivedAtMs = f.clock.wallMs + 1L),
            f.snapshot(SesameLockState.LOCKED, wifiConnected = false),
            f.snapshot(SesameLockState.MOVED),
            f.snapshot(SesameLockState.UNKNOWN),
        )
        for (observation in observations) {
            f.api.status = { _, _ -> observation }
            val result = requireNotNull(f.controller.refresh())
            assertEquals(SesameOperationOutcome.UNKNOWN, result.outcome)
            assertEquals(observation, result.snapshot)
            assertNull(result.action)
            assertFalse(result.commandAttempted)
            f.assertFinished()
        }
        assertTrue(f.api.commands.isEmpty())
    }

    @Test
    fun unregisteredOrUnreadableSettingsProduceSafeStatusFailures() = runTest {
        val f = Fixture()
        f.store.config = null
        val unregistered = requireNotNull(f.controller.refresh())
        assertEquals(SesameOperationOutcome.FAILED, unregistered.outcome)
        assertNull(unregistered.registration)
        assertNull(unregistered.snapshot)
        assertFalse(unregistered.commandAttempted)
        f.assertFinished()

        f.store.loadFailure = IOException("unreadable settings " + API_KEY + SECRET_KEY)
        val unreadable = requireNotNull(f.controller.refresh())
        assertEquals(SesameOperationOutcome.FAILED, unreadable.outcome)
        assertFalse(unreadable.toString().contains(API_KEY))
        assertFalse(unreadable.toString().contains(SECRET_KEY))
        assertEquals(0, f.api.reads)
        assertTrue(f.api.commands.isEmpty())
        f.assertFinished()
    }

    @Test
    fun aConcurrentRefreshHasNoResultAndDoesNotQueueAnotherRead() = runTest {
        val f = Fixture()
        val entered = CompletableDeferred<Unit>()
        val response = CompletableDeferred<SesameSnapshot>()
        f.api.status = { _, _ ->
            entered.complete(Unit)
            response.await()
        }
        var result: SesameOperationResult? = null
        val first = launch { result = f.controller.refresh() }
        entered.await()
        assertNull(f.controller.refresh())
        assertEquals(1, f.api.reads)
        response.complete(f.snapshot(SesameLockState.LOCKED))
        first.join()
        assertEquals(SesameOperationOutcome.CONFIRMED, result?.outcome)
        f.assertFinished()
    }

    @Test
    fun aConfirmedResultIsReturnedAfterBothUiCleanupAndMutexRelease() = runTest {
        val f = Fixture()
        f.api.status = { _, call ->
            f.snapshot(if (call == 1) SesameLockState.LOCKED else SesameLockState.UNLOCKED)
        }
        val pending = f.prepare(SesameAction.UNLOCK)
        val result = requireNotNull(f.controller.confirm(pending.id) { true })
        f.assertFinished()
        assertEquals(SesameOperationOutcome.CONFIRMED, result.outcome)

        // An immediate next operation must run, not be rejected as still busy.
        val status = requireNotNull(f.controller.refresh())
        assertEquals(SesameOperationOutcome.CONFIRMED, status.outcome)
        assertNull(status.action)
        assertNotEquals(result.operationId, status.operationId)
        assertEquals(1, f.api.commands.size)
        f.assertFinished()
    }

    @Test
    fun anAuthenticationExceptionReturnsFailureWithoutExposingItsDetails() = runTest {
        val f = Fixture()
        val pending = f.prepare(SesameAction.UNLOCK)
        val result = requireNotNull(f.controller.confirm(pending.id) {
            throw IllegalStateException("private authentication detail " + API_KEY + SECRET_KEY)
        })
        assertEquals(SesameOperationOutcome.FAILED, result.outcome)
        assertFalse(result.commandAttempted)
        assertFalse(result.toString().contains(API_KEY))
        assertFalse(result.toString().contains(SECRET_KEY))
        assertTrue(f.api.commands.isEmpty())
        f.assertFinished()
    }

    @Test
    fun prepareReturnsOnlyANewPendingActionAndNeverClaimsAnotherRunningOperationsPending() = runTest {
        val f = Fixture()
        val original = f.prepare(SesameAction.UNLOCK)
        val entered = CompletableDeferred<Unit>()
        val authorized = CompletableDeferred<Boolean>()
        val confirmation = launch {
            f.controller.confirm(original.id) {
                entered.complete(Unit)
                authorized.await()
            }
        }
        entered.await()

        assertNull(f.controller.prepare(SesameAction.LOCK))
        assertEquals(original, f.controller.state.value.pending)
        assertEquals(SesameAction.UNLOCK, f.controller.state.value.pending?.action)
        assertTrue(f.api.commands.isEmpty())

        authorized.complete(false)
        confirmation.join()
        f.assertFinished()
    }

    @Test
    fun interruptingAnOldOwnerDoesNotCancelOrBorrowTheNewPendingAction() = runTest {
        val f = Fixture()
        val old = f.prepare(SesameAction.UNLOCK)
        val current = f.prepare(SesameAction.LOCK)

        val interrupted = f.controller.interruptOwned(old)

        assertEquals(old.id, interrupted.operationId)
        assertEquals(old.registration, interrupted.registration)
        assertEquals(SesameAction.UNLOCK, interrupted.action)
        assertEquals(SesameOperationOutcome.CANCELLED, interrupted.outcome)
        assertFalse(interrupted.commandAttempted)
        assertNull(interrupted.snapshot)
        assertSame(current, f.controller.state.value.pending)
        assertEquals(SesameOperationPhase.AWAITING_CONFIRMATION, f.controller.state.value.phase)
        assertTrue(f.api.commands.isEmpty())
    }

    @Test
    fun ownedInterruptionBeforeDispatchRevokesAuthenticationAndDoesNotSend() = runTest {
        val f = Fixture()
        val pending = f.prepare(SesameAction.UNLOCK)
        val entered = CompletableDeferred<Unit>()
        val authorized = CompletableDeferred<Boolean>()
        var completed: SesameOperationResult? = null
        val job = launch {
            completed = f.controller.confirm(pending.id) {
                entered.complete(Unit)
                authorized.await()
            }
        }
        entered.await()

        val interrupted = f.controller.interruptOwned(pending)
        assertEquals(SesameOperationOutcome.CANCELLED, interrupted.outcome)
        assertFalse(interrupted.commandAttempted)
        assertNull(f.controller.state.value.pending)
        authorized.complete(true)
        job.join()

        assertTrue(f.api.commands.isEmpty())
        assertSame(completed, f.controller.interruptOwned(pending))
        f.assertFinished()
    }

    @Test
    fun ownedInterruptionAfterDispatchKeepsUncertaintyAcrossControllerCleanup() = runTest {
        val f = Fixture()
        val pending = f.prepare(SesameAction.UNLOCK)
        val entered = CompletableDeferred<Unit>()
        val response = CompletableDeferred<Unit>()
        f.api.onCommand = { _, _ -> entered.complete(Unit); response.await() }
        var completed: SesameOperationResult? = null
        val job = launch { completed = f.controller.confirm(pending.id) { true } }
        entered.await()

        val interrupted = f.controller.interruptOwned(pending)
        assertEquals(pending.id, interrupted.operationId)
        assertEquals(SesameOperationOutcome.UNKNOWN, interrupted.outcome)
        assertTrue(interrupted.commandAttempted)
        response.complete(Unit)
        job.join()
        f.assertFinished()

        val next = f.prepare(SesameAction.LOCK)
        val retained = f.controller.interruptOwned(pending)
        assertSame(completed, retained)
        assertEquals(SesameOperationOutcome.UNKNOWN, retained.outcome)
        assertTrue(retained.commandAttempted)
        assertSame(next, f.controller.state.value.pending)
        assertEquals(1, f.api.commands.size)
        assertEquals(1, f.api.reads)
    }

    @Test
    fun completedOwnedReceiptRetainsTheExactTypedResultAfterANewActionStarts() = runTest {
        for (alreadySatisfied in listOf(false, true)) {
            val f = Fixture()
            f.api.status = { _, read ->
                f.snapshot(if (alreadySatisfied || read > 1) SesameLockState.UNLOCKED else SesameLockState.LOCKED)
            }
            val pending = f.prepare(SesameAction.UNLOCK)
            val result = requireNotNull(f.controller.confirm(pending.id) { true })
            f.assertFinished()
            assertEquals(
                if (alreadySatisfied) SesameOperationOutcome.ALREADY_SATISFIED else SesameOperationOutcome.CONFIRMED,
                result.outcome,
            )
            val next = f.prepare(SesameAction.LOCK)

            assertSame(result, f.controller.interruptOwned(pending))
            assertSame(next, f.controller.state.value.pending)
            assertEquals(pending, pending.copy()) // The mutable receipt is not part of value equality.
            assertFalse(pending.toString().contains("receipt"))
            assertFalse(pending.toString().contains(API_KEY))
            assertFalse(pending.toString().contains(SECRET_KEY))
        }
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
            val pending = controller.prepare(action)
            assertNotNull(pending)
            assertEquals(pending, controller.state.value.pending)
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
