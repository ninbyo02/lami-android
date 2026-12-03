package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal
import org.junit.Assert.*
import org.junit.Test

class SonyTvHoldTest {
    private val capabilities = PhoneIrCapabilities(true, listOf(40_000..40_000))
    private val eligible = setOf(SonyTvOperation.VOLUME_UP, SonyTvOperation.VOLUME_DOWN,
        SonyTvOperation.CHANNEL_UP, SonyTvOperation.CHANNEL_DOWN,
        SonyTvOperation.UP, SonyTvOperation.DOWN, SonyTvOperation.LEFT, SonyTvOperation.RIGHT)

    @Test
    fun onlyTheEightExplicitGeneratedKeysSupportHoldingRegardlessOfTheirNames() {
        SONY_TV_OPERATIONS.forEach { operation ->
            val action = generated(operation)
            assertEquals(operation in eligible, supportsSonyTvContinuousAction(action))
            assertEquals(operation in eligible,
                supportsSonyTvContinuousAction(action.copy(name = "名前変更済み")))
            assertFalse(supportsSonyTvContinuousAction(action.copy(signalSource = IrSignalSource.LEARNED)))
            assertFalse(supportsSonyTvContinuousAction(action.copy(
                signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)))
        }
    }

    @Test
    fun eachHeldKeyStartsWithThreePeriodsThenRepeatsOneIdenticalFortyFiveMillisecondPeriod() {
        eligible.forEach { operation ->
            val action = generated(operation)
            val storedJson = action.signal.toJson()
            val plan = sonyTvHoldPlan(action, capabilities)!!
            assertEquals(phonePlaybackSignal(action, capabilities), plan.initialSignal)
            assertEquals(135_000, plan.initialSignal.data.sum())
            assertEquals(45_000, plan.repeatSignal.data.sum())
            assertEquals(0L, plan.repeatPauseMillis)
            assertEquals(40, plan.repeatSignal.frequencyKhz)
            assertTrue(plan.repeatSignal.data.all { it > 0 })
            assertEquals(1, frameCount(plan.repeatSignal))
            assertEquals(3, frameCount(plan.initialSignal))
            assertEquals(plan.initialSignal.data.take(plan.repeatSignal.data.size), plan.repeatSignal.data)
            assertEquals(operation.code, decodePeriod(plan.repeatSignal, operation.bitCount))
            assertEquals(storedJson, action.signal.toJson())
            assertEquals(IrPlaybackMode.ORIGINAL, action.playbackMode)
        }
    }

    @Test
    fun learnedSignalsAndIncorrectCarriersOrNonExactGeneratedPatternsRemainSingleSend() {
        val action = generated(SonyTvOperation.VOLUME_UP)
        val cases = listOf(
            action.copy(signalSource = IrSignalSource.LEARNED),
            action.copy(signalSource = IrSignalSource.LEARNED, playbackMode = IrPlaybackMode.SHORT_PRESS),
            action.copy(transmitFrequencyKhz = 38),
            action.copy(signal = action.signal.copy(freq = 39)),
            action.copy(signal = action.signal.copy(data = action.signal.data.toMutableList().apply { this[0] = 2399 })),
            action.copy(signal = action.signal.copy(data = action.signal.data.take(26))),
            generated(SonyTvOperation.POWER).copy(name = action.name),
        )
        cases.forEach {
            assertFalse(supportsSonyTvContinuousAction(it))
            assertNull(sonyTvHoldPlan(it, capabilities))
        }
        val raw = javaClass.getResourceAsStream("/remo/sony-volume-up-capture.json")!!
            .bufferedReader().use { RemoSignal.parse(it.readText()) }
        val learned = IrRemoteAction("learned", "音量アップ", raw, IrPlaybackMode.SHORT_PRESS)
        assertEquals(SonyTvOperation.VOLUME_UP, identifySonyTvAction(learned))
        assertFalse(supportsSonyTvContinuousAction(learned))
        assertNull(sonyTvHoldPlan(learned, capabilities))
    }

    @Test
    fun eligibleKeysRespectPhoneCapabilitiesAndExplicitFortyKilohertzSettings() {
        val action = generated(SonyTvOperation.DOWN).copy(transmitFrequencyKhz = 40,
            playbackMode = IrPlaybackMode.SHORT_PRESS)
        assertTrue(supportsSonyTvContinuousAction(action))
        assertEquals(40, sonyTvHoldPlan(action, capabilities)!!.repeatSignal.freq)
        listOf(
            PhoneIrCapabilities(false, emptyList()),
            PhoneIrCapabilities(true, listOf(38_000..38_000)),
            PhoneIrCapabilities(true, emptyList()),
            PhoneIrCapabilities(true, listOf(40_000..40_000), "service unavailable"),
        ).forEach { unavailable ->
            assertThrows(PhoneIrException::class.java) { sonyTvHoldPlan(action, unavailable) }
        }
        assertNull(sonyTvHoldPlan(generated(SonyTvOperation.POWER), PhoneIrCapabilities(false, emptyList())))
    }

    private fun generated(operation: SonyTvOperation) = IrRemoteAction(
        operation.name, operation.displayName, sonyTvSignal(operation), IrPlaybackMode.ORIGINAL,
        signalSource = IrSignalSource.SONY_TV_COMPATIBLE,
    )

    private fun frameCount(signal: RemoSignal) = signal.data.indices.count {
        it % 2 == 0 && signal.data[it] == 2400
    }

    private fun decodePeriod(signal: RemoSignal, bitCount: Int): Int {
        assertEquals(bitCount * 2 + 2, signal.data.size)
        assertEquals(2400, signal.data.first())
        assertTrue(signal.data.last() >= 5_000)
        assertEquals(List(bitCount) { 600 }, (0 until bitCount).map { signal.data[1 + it * 2] })
        return (0 until bitCount).fold(0) { code, bit ->
            when (signal.data[2 + bit * 2]) {
                600 -> code
                1200 -> code or (1 shl bit)
                else -> error("Unexpected pulse width")
            }
        }
    }
}
