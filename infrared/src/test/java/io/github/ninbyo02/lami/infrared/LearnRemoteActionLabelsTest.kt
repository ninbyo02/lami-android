package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal
import java.nio.ByteBuffer
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class LearnRemoteActionLabelsTest {
    @Test
    fun confirmedUserCaptureGetsAFixedStateLabelWithoutChangingAnySavedData() {
        val raw = actualCoolingCapture().data.toMutableList()
        val action = action(RemoSignal("us", 38, raw)).copy(playbackMode = IrPlaybackMode.SHORT_PRESS)
        val device = device(action)
        val before = InfraredRemoteJson.encode(listOf(device))
        val originalRaw = raw.toList()
        assertEquals("bfa93cafa734ca872066ceaaa889179eb858c9284013df0d8e46575c72a1bfd6", fingerprint(action.signal))
        // The old exact generator identifier deliberately does not accept measured timings.
        assertNull(identifyToshibaAcState(action.signal))
        assertEquals("冷房26.0℃（学習）", learnedToshibaAcDisplayLabel(device, action))
        assertEquals(before, InfraredRemoteJson.encode(listOf(device)))
        assertEquals(originalRaw, raw)
        assertSame(raw, action.signal.data)
        assertEquals("温度UP", action.name)
        assertEquals(IrPlaybackMode.SHORT_PRESS, action.playbackMode)
    }

    @Test
    fun onlyTheFourExactGenericTemperatureNamesReceiveTheClarification() {
        listOf("温度UP", "温度アップ", "温度DOWN", "温度ダウン").forEach { name ->
            val action = action(actualCoolingCapture(), name)
            assertEquals(name, "冷房26.0℃（学習）", learnedToshibaAcDisplayLabel(device(action), action))
        }
        listOf("温度up", "温度UP ", "温度上げる", "温度▲", "冷房26.0℃", "スイング").forEach { name ->
            val action = action(actualCoolingCapture(), name)
            assertNull(name, learnedToshibaAcDisplayLabel(device(action), action))
        }
    }

    @Test
    fun modelCategoryAndLearnedProvenanceMustAllMatchExplicitly() {
        val action = action(actualCoolingCapture())
        val matching = device(action)
        listOf(null, "unknown-model", RemoteModel.SONY_RMF_TX400J.id).forEach { model ->
            assertNull(learnedToshibaAcDisplayLabel(matching.copy(remoteModelId = model), action))
        }
        assertNull(learnedToshibaAcDisplayLabel(matching.copy(category = "テレビ"), action))
        IrSignalSource.values().filter { it != IrSignalSource.LEARNED }.forEach { source ->
            val other = action.copy(signalSource = source)
            assertNull(learnedToshibaAcDisplayLabel(device(other), other))
        }
    }

    @Test
    fun unsupportedReceivedOrOverriddenCarriersAreNotRelabeled() {
        val signal = actualCoolingCapture()
        listOf(30, 36, 37, 39, 40, 80).forEach { carrier ->
            val action = action(signal.copy(freq = carrier))
            assertNull(learnedToshibaAcDisplayLabel(device(action), action))
        }
        val overridden = action(signal).copy(transmitFrequencyKhz = 40)
        assertNull(learnedToshibaAcDisplayLabel(device(overridden), overridden))
        val sameCarrier = action(signal).copy(transmitFrequencyKhz = 38)
        assertEquals("冷房26.0℃（学習）", learnedToshibaAcDisplayLabel(device(sameCarrier), sameCarrier))
    }

    @Test
    fun existingNormalProfileDeterminesTheStateRatherThanTheDirectionInTheName() {
        listOf(
            ToshibaAcState(true, ToshibaAcMode.COOL, 26.0) to "冷房26.0℃（学習）",
            ToshibaAcState(true, ToshibaAcMode.HEAT, 22.5, ToshibaAcFan.QUIET) to "暖房22.5℃（学習）",
            ToshibaAcState(true, ToshibaAcMode.DRY, 24.0) to "除湿24.0℃（学習）",
            ToshibaAcState(true, ToshibaAcMode.AUTO, 25.5) to "自動25.5℃（学習）",
            ToshibaAcState(true, ToshibaAcMode.FAN) to "送風（学習）",
        ).forEach { (state, expected) ->
            val action = action(toshibaAcSignal(state), "温度ダウン")
            assertEquals(expected, learnedToshibaAcDisplayLabel(device(action), action))
        }
        val stopped = action(toshibaAcSignal(ToshibaAcState()))
        assertNull(learnedToshibaAcDisplayLabel(device(stopped), stopped))
    }

    @Test
    fun priorTimerContaminationIsRejectedEvenWithValidRepeatedFramesAndExtensionChecksum() {
        // Earlier user capture: heating/quiet plus an ON-timer field BC. It is not a normal
        // temperature packet and must never be presented as a harmless fixed-temperature name.
        assertRejected(waveform(hex("C2 3D FF 00 9F BC C2 3D FF 00 9F BC D5 01 00 00 00 D6")))
        assertRejected(waveform(hex("C2 3D BF 40 D3 FF C2 3D BF 40 D3 FF D5 66 00 00 00 3B")))
    }

    @Test
    fun repeatedPayloadsComplementsAndAllExtensionFieldsMustAgreeWithTheProfile() {
        val normal = hex("C2 3D BF 40 D0 2F C2 3D BF 40 D0 2F D5 66 00 00 00 3B")
        // Second frame is itself a normal but different (27.0 C) payload.
        assertRejected(waveform(normal.toMutableList().also { it[10] = 0x90; it[11] = 0x6F }))
        assertRejected(waveform(normal.toMutableList().also { it[3] = 0x41; it[9] = 0x41 }))
        assertRejected(waveform(normal.toMutableList().also { it[17] = 0x3A }))
        listOf(12 to 0xD4, 13 to 1, 14 to 1, 15 to 2, 16 to 1).forEach { (index, value) ->
            val changed = normal.toMutableList().also {
                it[index] = value
                it[17] = it.subList(12, 17).sum() and 0xFF
            }
            assertRejected(waveform(changed))
        }
        // A valid complement with an unknown mode nibble must not acquire a guessed label.
        assertRejected(waveform(normal.toMutableList().also {
            it[4] = 0xD1; it[5] = 0x2E; it[10] = 0xD1; it[11] = 0x2E
        }))
    }

    @Test
    fun everyHeaderMarkBitGapAndFinalStopMustRemainWithinTheAcceptedFraming() {
        val normal = actualCoolingCapture()
        listOf(0 to 3499, 1 to 5501, 2 to 0, 3 to 1100, 98 to 901,
            99 to 7001, 100 to 65535, 101 to 3499, 102 to 901,
            199 to 3999, 200 to 5501, 201 to 5501, 202 to 20000, 298 to 901).forEach { (index, value) ->
            assertRejected(normal.copy(data = normal.data.toMutableList().also { it[index] = value }))
        }
        listOf(normal.data.dropLast(1), normal.data + listOf(592, 5485), normal.data + normal.data).forEach {
            assertRejected(normal.copy(data = it))
        }
    }

    @Test
    fun finalQuietIntervalIsOptionalButAnArbitraryLastGapIsNotAccepted() {
        val captured = actualCoolingCapture()
        val withNominalQuiet = captured.copy(data = captured.data + 109455)
        val action = action(withNominalQuiet)
        assertEquals("冷房26.0℃（学習）", learnedToshibaAcDisplayLabel(device(action), action))
        listOf(0, 5485, 109454, 109456, 2_000_000).forEach { gap ->
            assertRejected(captured.copy(data = captured.data + gap))
        }
    }

    private fun assertRejected(signal: RemoSignal) {
        val action = action(signal)
        assertNull(learnedToshibaAcDisplayLabel(device(action), action))
    }

    private fun action(signal: RemoSignal, name: String = "温度UP") =
        IrRemoteAction("fixture-action", name, signal)

    private fun device(action: IrRemoteAction) = IrRemoteDevice("fixture-device", "エアコン", "エアコン",
        actions = listOf(action), remoteModelId = RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id)

    private fun waveform(bytes: List<Int>): RemoSignal = RemoSignal("us", 38, buildList {
        bytes.chunked(6).forEachIndexed { index, segment ->
            add(4598); add(4631)
            segment.forEach { byte ->
                for (bit in 7 downTo 0) { add(592); add(if (byte and (1 shl bit) == 0) 592 else 1708) }
            }
            add(592); add(if (index == 2) 109455 else 5485)
        }
    })

    private fun hex(value: String) = value.split(' ').map { it.toInt(16) }

    private fun fingerprint(signal: RemoSignal): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("${signal.format}|${signal.freq}|${signal.data.size}|".toByteArray(Charsets.UTF_8))
        signal.data.forEach { digest.update(ByteBuffer.allocate(4).putInt(it).array()) }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    /**
     * Exact, unmodified received waveform from confirmed capture
     * ced194be-20d6-4ff1-b237-a57dc31e441a in
     * artifacts/ac-temperature-up-update-20261108/io.github.ninbyo02.lami-ac_learning_sessions.json.
     * Independent decoding: C2 3D BF 40 D0 2F x2 + D5 66 00 00 00 3B.
     */
    private fun actualCoolingCapture(): RemoSignal = RemoSignal("us", 38, """
        4352 4422 498 1651 505 1644 506 566 507 567 503 571 503 574 501 1646 505 572 502 569
        497 578 496 1652 506 1644 504 1643 506 1645 504 569 505 1643 506 1643 508 570 503 1639
        501 1652 504 1642 507 1642 505 1643 499 1651 505 569 505 1644 508 569 493 579 502 572
        502 573 501 573 495 583 491 1651 508 1643 504 569 497 1655 496 578 504 569 495 582
        499 573 502 573 501 569 507 1643 505 571 502 1651 501 1643 503 1646 502 1643 505 5237
        4353 4423 503 1644 498 1654 503 570 504 570 505 569 506 570 501 1646 506 571 504 571
        493 579 503 1645 506 1644 502 1644 504 1644 499 576 504 1645 503 1647 505 569 504 1644
        504 1648 503 1640 506 1643 505 1644 498 1652 505 569 504 1645 504 571 503 573 495 578
        503 572 502 573 502 571 497 1652 504 1641 507 567 507 1644 504 572 503 570 503 574
        493 578 497 578 506 570 521 1625 505 572 502 1642 506 1647 505 1643 503 1645 502 5234
        4357 4424 502 1645 496 1650 506 570 505 1643 506 570 505 1644 503 570 504 1646 503 571
        509 1637 498 1653 504 569 505 570 496 1654 496 1652 503 573 494 581 494 578 504 571
        504 571 502 572 504 573 499 572 502 571 503 570 496 582 495 575 506 570 505 571
        504 571 502 572 501 570 510 566 503 574 501 572 496 579 502 571 504 570 506 571
        492 577 506 569 499 576 497 1652 512 1635 506 1644 505 571 504 1643 505 1646 503
    """.trim().split(Regex("\\s+")).map(String::toInt))
}
