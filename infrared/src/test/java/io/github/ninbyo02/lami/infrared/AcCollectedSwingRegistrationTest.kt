package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class AcCollectedSwingRegistrationTest {
    private val model = RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id
    private val original = IrRemoteAction("old-bad-swing", "スイング（設定学習）",
        RemoSignal("us", 31, listOf(4350, 50, 65_535, 550, 550)),
        playbackMode = IrPlaybackMode.SHORT_PRESS, transmitFrequencyKhz = 33)
    private val device = IrRemoteDevice("ac-device", "リビングエアコン", "エアコン", listOf(original), model, original.id)

    @Test fun twoIndependentRealCapturesAppendOneOriginalLearnedActionAndBindIt() {
        val session = collected()
        val beforeSession = AcSettingLearningJson.encode(listOf(session))
        val beforeDevice = InfraredRemoteJson.encode(listOf(device))
        val plan = planAcCollectedSwingRegistration(device, session) { id(900) }
        assertTrue(plan.added)
        assertFalse(plan.reused)
        assertEquals(2, plan.device.actions.size)
        assertEquals(original, plan.device.actions.first())
        assertEquals(id(900), plan.action.id)
        assertEquals("スイング（設定学習） 2", plan.action.name)
        assertEquals(IrSignalSource.LEARNED, plan.action.signalSource)
        assertEquals(IrPlaybackMode.ORIGINAL, plan.action.playbackMode)
        assertNull(plan.action.transmitFrequencyKhz)
        assertEquals(RemoSignal("us", 38, secondRaw), plan.action.signal)
        assertEquals(199, plan.action.signal.data.size)
        assertEquals(178_544L, plan.action.signal.data.sumOf { it.toLong() })
        assertEquals(plan.action.id, plan.device.acSwingActionId)
        assertEquals(listOf(id(101), id(102)), plan.sourceCaptureIds)
        assertEquals(id(102), plan.sourceCaptureId)
        assertEquals(beforeSession, AcSettingLearningJson.encode(listOf(session)))
        assertEquals(beforeDevice, InfraredRemoteJson.encode(listOf(device)))
        assertEquals(device.copy(actions = listOf(original, plan.action), acSwingActionId = plan.action.id), plan.device)
    }

    @Test fun secondRegistrationReusesExactLearnedOriginalActionWithoutAllocatingOrRenaming() {
        val session = collected()
        val first = planAcCollectedSwingRegistration(device, session) { id(900) }
        val repeated = planAcCollectedSwingRegistration(first.device, session) { error("must not allocate another action") }
        assertFalse(repeated.added)
        assertTrue(repeated.reused)
        assertSame(first.action, repeated.action)
        assertEquals(first.device, repeated.device)
        assertEquals(first.sourceCaptureId, repeated.sourceCaptureId)
    }

    @Test fun matchingExistingBindingIsPreferredAndUnrelatedActionDetailsArePreserved() {
        val matchingA = IrRemoteAction("matching-a", "以前の名前", RemoSignal("us", 38, secondRaw), IrPlaybackMode.ORIGINAL)
        val matchingB = matchingA.copy(id = "matching-b", name = "使用中の名前")
        val current = device.copy(actions = listOf(original, matchingA, matchingB), acSwingActionId = matchingB.id)
        val plan = planAcCollectedSwingRegistration(current, collected()) { error("must reuse") }
        assertEquals(matchingB, plan.action)
        assertEquals(current, plan.device)
    }

    @Test fun matchingRawWithDifferentSourcePlaybackOrExplicitOverrideIsNeverRewrittenOrReused() {
        val matching = IrRemoteAction("similar", "既存スイング", RemoSignal("us", 38, secondRaw), IrPlaybackMode.ORIGINAL)
        val variants = listOf(matching.copy(signalSource = IrSignalSource.TOSHIBA_AC_COMPATIBLE),
            matching.copy(playbackMode = IrPlaybackMode.SHORT_PRESS), matching.copy(transmitFrequencyKhz = 38),
            matching.copy(signal = RemoSignal("us", 38, firstRaw)))
        variants.forEach { existing ->
            val current = device.copy(actions = device.actions + existing)
            val plan = planAcCollectedSwingRegistration(current, collected()) { id(900) }
            assertTrue(plan.added)
            assertEquals(current.actions, plan.device.actions.dropLast(1))
            assertEquals(id(900), plan.action.id)
            assertEquals(secondRaw, plan.action.signal.data)
        }
    }

    @Test fun targetCategoryDeviceModelModeAndIncompleteCollectionAreRejected() {
        val session = collected()
        val invalidDevices = listOf(device.copy(id = "other-device"), device.copy(category = "テレビ"),
            device.copy(remoteModelId = null), device.copy(remoteModelId = "unknown-model"))
        invalidDevices.forEach { target -> assertThrows(IllegalArgumentException::class.java) { planAcCollectedSwingRegistration(target, session) } }
        listOf(session.copy(deviceId = "other-device"), session.copy(remoteModelId = null), session.copy(remoteModelId = "unknown-model"),
            newAcSettingLearningSession(device.id, model, AcLearningMode.TEMPERATURE),
            newAcSettingLearningSession(device.id, model, AcLearningMode.SWING)).forEach { bad ->
            assertThrows(IllegalArgumentException::class.java) { planAcCollectedSwingRegistration(device, bad) }
        }
        var incomplete = newAcSettingLearningSession(device.id, model, AcLearningMode.SWING, 1000, id(100))
        incomplete = appendAcLearningDraft(incomplete, RemoSignal("us", 38, firstRaw), endpoint, "スイング", nowEpochMillis = 1001, captureId = id(101))
        incomplete = confirmAcLearningCapture(incomplete, id(101), nowEpochMillis = 1002)
        assertThrows(IllegalArgumentException::class.java) { planAcCollectedSwingRegistration(device, incomplete) }
    }

    @Test fun bothAcceptedSamplesMustHaveExactFrequencyAndCompleteTwoFrames() {
        val bad = listOf(RemoSignal("us", 31, firstRaw), RemoSignal("us", 37, firstRaw), RemoSignal("us", 39, firstRaw),
            RemoSignal("us", 38, firstRaw.dropLast(1)), RemoSignal("us", 38, firstRaw + 550),
            RemoSignal("us", 38, firstRaw + firstRaw), toshibaAcSignal(ToshibaAcState(power = true)))
        bad.forEach { signal ->
            assertThrows(IllegalArgumentException::class.java) { planAcCollectedSwingRegistration(device, collected(first = signal)) }
            assertThrows(IllegalArgumentException::class.java) { planAcCollectedSwingRegistration(device, collected(second = signal)) }
        }
    }

    @Test fun unknownCommandsMismatchedRepeatsAndInvalidComplementsAreRejectedWithoutRepair() {
        // Independent literal protocol bytes, with valid complements, are still not the learned swing command.
        val other = twoFrameSignal(listOf(0xC2, 0x3D, 0x0F, 0xF0, 0xE0, 0x1F))
        val repeatMismatch = twoFrameSignal(listOf(0xC2, 0x3D, 0x6B, 0x94, 0xE0, 0x1F),
            listOf(0xC2, 0x3D, 0x0F, 0xF0, 0xE0, 0x1F))
        val invalidComplement = twoFrameSignal(listOf(0xC2, 0x3D, 0x6B, 0x95, 0xE0, 0x1F))
        listOf(other, repeatMismatch, invalidComplement).forEach { bad ->
            val rawBefore = bad.data.toList()
            assertThrows(IllegalArgumentException::class.java) { planAcCollectedSwingRegistration(device, collected(first = bad)) }
            assertThrows(IllegalArgumentException::class.java) { planAcCollectedSwingRegistration(device, collected(second = bad)) }
            assertEquals(rawBefore, bad.data)
        }
    }

    @Test fun everyHeaderBitGapAndStopBoundaryIsValidatedIncludingTheSecondFrame() {
        val invalidIntervals = listOf(0 to 3499, 1 to 5501, 2 to 299, 3 to 1000, 98 to 901,
            99 to 3999, 99 to 7001, 100 to 5501, 101 to 3499, 102 to 901, 103 to 1299, 198 to 299)
        invalidIntervals.forEach { (index, value) ->
            val changed = firstRaw.toMutableList().also { it[index] = value }
            val bad = RemoSignal("us", 38, changed)
            assertThrows("Accepted invalid interval $index=$value", IllegalArgumentException::class.java) {
                planAcCollectedSwingRegistration(device, collected(first = bad))
            }
            assertEquals(value, changed[index])
        }
    }

    @Test fun invalidRawCannotBecomeConfirmedAndCannotBeRegisteredThroughForgedConfirmation() {
        listOf(firstRaw.toMutableList().also { it[2] = 65_535 }, firstRaw.toMutableList().also { it[3] = 0 }).forEach { data ->
            val valid = collected()
            val badCapture = valid.captures.first().copy(signal = RemoSignal("us", 38, data))
            val badSession = valid.copy(captures = listOf(badCapture) + valid.captures.drop(1))
            assertThrows(java.io.IOException::class.java) { planAcCollectedSwingRegistration(device, badSession) }
            assertEquals(data, badCapture.signal.data)
        }
    }

    @Test fun latestAcceptedSelectionUsesReceiveTimeThenHistoryOrderAndCopiesRawByValue() {
        val original = collected()
        val reversed = original.copy(captures = original.captures.reversed())
        assertEquals(id(102), planAcCollectedSwingRegistration(device, reversed).sourceCaptureId)
        val firstTime = original.captures.first().receivedAtEpochMillis
        val tied = original.copy(captures = listOf(original.captures[0], original.captures[1].copy(receivedAtEpochMillis = firstTime)))
        assertEquals(id(102), planAcCollectedSwingRegistration(device, tied).sourceCaptureId)
        val mutable = secondRaw.toMutableList()
        val copiedSession = original.copy(captures = listOf(original.captures[0], original.captures[1].copy(signal = RemoSignal("us", 38, mutable))))
        val plan = planAcCollectedSwingRegistration(device, copiedSession)
        mutable[0] = 999
        assertEquals(secondRaw, plan.action.signal.data)
    }

    @Test fun newActionIdsMustBeUniqueCanonicalUuidsAndNoOtherActionIsDropped() {
        assertThrows(IllegalArgumentException::class.java) { planAcCollectedSwingRegistration(device, collected()) { "not-a-uuid" } }
        val used = device.copy(actions = device.actions + original.copy(id = id(900), name = "別の既存操作"))
        assertThrows(IllegalArgumentException::class.java) { planAcCollectedSwingRegistration(used, collected()) { id(900) } }
        assertEquals(2, used.actions.size)
    }

    private fun collected(first: RemoSignal = RemoSignal("us", 38, firstRaw), second: RemoSignal = RemoSignal("us", 38, secondRaw)): AcSettingLearningSession {
        var session = newAcSettingLearningSession(device.id, model, AcLearningMode.SWING, 1000, id(100))
        session = appendAcLearningDraft(session, first, endpoint, "スイング", nowEpochMillis = 1001, captureId = id(101))
        session = confirmAcLearningCapture(session, id(101), acknowledgeSameSignal = true, nowEpochMillis = 1002)
        session = appendAcLearningDraft(session, second, endpoint, "スイング", nowEpochMillis = 1003, captureId = id(102))
        return confirmAcLearningCapture(session, id(102), acknowledgeSameSignal = true, nowEpochMillis = 1004)
    }

    private fun twoFrameSignal(first: List<Int>, second: List<Int> = first): RemoSignal {
        val raw = mutableListOf<Int>()
        listOf(first, second).forEachIndexed { index, bytes ->
            raw += listOf(4350, 4420)
            bytes.forEach { byte -> (7 downTo 0).forEach { bit -> raw += 500; raw += if (byte and (1 shl bit) == 0) 570 else 1645 } }
            raw += 500
            if (index == 0) raw += 5235
        }
        return RemoSignal("us", 38, raw)
    }
    private fun id(number: Long) = UUID(0, number).toString()

    companion object {
        private const val endpoint = "http://192.168.52.85/messages"
        // Independent original accepted captures 4e98... and c33b..., 2026-11-08.
        // No timings are normalized; both decode to C2 3D 6B 94 E0 1F twice.
        private val firstRaw = listOf(
            4358, 4422, 503, 1646, 504, 1648, 493, 580, 495, 578, 503, 571, 496, 581, 501, 1646,
            502, 572, 505, 572, 503, 568, 505, 1645, 504, 1644, 508, 1642, 505, 1643, 507, 571,
            501, 1644, 507, 571, 504, 1642, 506, 1646, 503, 574, 504, 1641, 504, 573, 504, 1644,
            524, 1625, 504, 1648, 496, 579, 502, 570, 504, 1643, 505, 569, 508, 1644, 522, 550,
            506, 569, 504, 1645, 506, 1643, 507, 1645, 495, 579, 503, 570, 507, 569, 496, 576,
            505, 570, 505, 571, 503, 573, 503, 573, 501, 1646, 496, 1647, 511, 1645, 503, 1644,
            497, 1652, 504, 5236, 4357, 4422, 506, 1645, 504, 1640, 509, 570, 497, 580, 502, 571,
            504, 571, 503, 1641, 508, 572, 504, 571, 503, 572, 502, 1646, 503, 1642, 507, 1642,
            500, 1650, 507, 571, 503, 1645, 496, 580, 504, 1643, 500, 1648, 499, 578, 503, 1646,
            507, 571, 500, 1644, 505, 1643, 508, 1644, 496, 580, 502, 571, 504, 1641, 508, 570,
            497, 1652, 506, 571, 502, 570, 507, 1643, 507, 1643, 503, 1644, 505, 570, 498, 576,
            503, 573, 500, 574, 501, 573, 504, 571, 503, 571, 503, 571, 504, 1646, 497, 1654,
            495, 1651, 510, 1640, 531, 1616, 501,
        )
        private val secondRaw = listOf(
            4379, 4403, 505, 1645, 503, 1643, 506, 573, 502, 572, 503, 571, 503, 571, 503, 1646,
            507, 566, 506, 570, 504, 569, 508, 1643, 503, 1644, 507, 1647, 502, 1644, 505, 571,
            504, 1641, 508, 571, 503, 1645, 504, 1643, 506, 570, 504, 1645, 505, 571, 503, 1644,
            505, 1644, 505, 1644, 507, 567, 506, 571, 496, 1651, 506, 571, 503, 1645, 505, 569,
            505, 570, 505, 1646, 496, 1653, 502, 1646, 497, 577, 504, 577, 501, 570, 502, 573,
            503, 571, 504, 570, 505, 571, 494, 578, 506, 1642, 505, 1644, 505, 1642, 508, 1641,
            508, 1644, 497, 5242, 4350, 4430, 507, 1641, 506, 1643, 506, 568, 506, 569, 508, 571,
            503, 573, 494, 1650, 498, 579, 502, 571, 506, 569, 508, 1640, 506, 1644, 504, 1644,
            507, 1644, 504, 571, 504, 1641, 500, 578, 505, 1644, 504, 1645, 505, 571, 504, 1642,
            506, 573, 494, 1652, 506, 1643, 499, 1649, 506, 573, 523, 550, 504, 1641, 507, 571,
            496, 1652, 506, 570, 504, 570, 494, 1655, 505, 1640, 510, 1645, 504, 568, 506, 570,
            502, 571, 503, 571, 504, 570, 504, 571, 503, 571, 504, 570, 506, 1644, 507, 1642,
            500, 1648, 501, 1649, 507, 1641, 508,
        )
    }
}
