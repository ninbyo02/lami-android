package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoPlaybackProtocol
import io.github.ninbyo02.remotest.RemoSignal
import io.github.ninbyo02.remotest.RemoSignalPlayback
import org.junit.Assert.*
import org.junit.Test

class SonyTvPresetTest {
    @Test
    fun completeJapaneseLayoutMatchesIndependentMeasuredCodes() {
        // Expected values transcribed from the primary PIC measurement and matched to Sony's
        // Japanese manual inventory, independently of the generator and enum declarations.
        val expected = mapOf(
            "入力切換" to (12 to 0x00a5), "電源" to (12 to 0x0095),
            "Hulu" to (20 to 0x040f80), "U-NEXT" to (20 to 0x040f82),
            "YouTube" to (15 to 0x6247), "NETFLIX" to (15 to 0x0d7c),
            "AbemaTV" to (20 to 0x040f81), "アプリ" to (15 to 0x622a),
            "地デジ" to (15 to 0x4bb2), "BS・CS" to (15 to 0x4b90), "10キー" to (15 to 0x4b8c),
            "1" to (12 to 0x0080), "2" to (12 to 0x0081), "3" to (12 to 0x0082),
            "4" to (12 to 0x0083), "5" to (12 to 0x0084), "6" to (12 to 0x0085),
            "7" to (12 to 0x0086), "8" to (12 to 0x0087), "9" to (12 to 0x0088),
            "10" to (12 to 0x0089), "11" to (12 to 0x008a), "12" to (12 to 0x008b),
            "青" to (15 to 0x4ba4), "赤" to (15 to 0x4ba5), "緑" to (15 to 0x4ba6),
            "黄" to (15 to 0x4ba7), "レコーダーホーム" to (15 to 0x6248),
            "d（連動データ）" to (15 to 0x4b95), "番組表" to (15 to 0x525b),
            "視聴中メニュー" to (15 to 0x624b), "上" to (12 to 0x00f4),
            "下" to (12 to 0x00f5), "左" to (12 to 0x00b4), "右" to (12 to 0x00b3),
            "決定" to (12 to 0x00e5), "戻る" to (15 to 0x4ba3), "ホーム" to (12 to 0x00e0),
            "テレビ" to (12 to 0x00a4), "音量アップ" to (12 to 0x0092),
            "音量ダウン" to (12 to 0x0093), "チャンネルアップ" to (12 to 0x0090),
            "チャンネルダウン" to (12 to 0x0091), "消音" to (12 to 0x0094),
            "音声切換" to (12 to 0x0097), "字幕" to (15 to 0x4ba8), "画面表示" to (12 to 0x00ba),
            "早戻し" to (15 to 0x4b9b), "再生" to (15 to 0x4b9a), "早送り" to (15 to 0x4b9c),
            "前" to (15 to 0x4bbc), "一時停止" to (15 to 0x4b99), "次" to (15 to 0x4bbd),
            "停止" to (15 to 0x4b98), "ヘルプ" to (15 to 0x624d), "録画リスト" to (15 to 0x0d65),
        )
        assertEquals(56, expected.size)
        assertEquals(56, SONY_TV_OPERATIONS.size)
        val generated = SONY_TV_OPERATIONS.associate { operation ->
            val signal = sonyTvSignal(operation)
            operation.displayName to decodeFirstFrame(signal)
        }
        assertEquals(expected, generated)
        assertEquals(56, generated.values.distinct().size)
        assertFalse(generated.keys.any { "音声検索" in it })
        assertFalse(generated.containsKey("録画"))
    }

    @Test
    fun powerHasExplicitLsbPulsePatternAndThreeFortyFiveMillisecondPeriods() {
        val period = listOf(2400, 600, 1200, 600, 600, 600, 1200, 600, 600, 600,
            1200, 600, 600, 600, 600, 600, 1200, 600, 600, 600, 600, 600, 600, 600, 600, 25800)
        val signal = sonyTvSignal(SonyTvOperation.POWER)
        assertEquals("us", signal.format)
        assertEquals(40, signal.freq)
        assertEquals(period + period + period, signal.data)
        assertEquals(135_000, signal.data.sum())
    }

    @Test
    fun everyGeneratedCommandHasAValidatedThreeFrameTrainAndDirectPhonePlayback() {
        val capabilities = PhoneIrCapabilities(true, listOf(40_000..40_000))
        SONY_TV_OPERATIONS.forEach { operation ->
            val signal = sonyTvSignal(operation)
            val count = operation.bitCount * 2 + 2
            signal.data.chunked(count).forEach { period ->
                assertEquals(45_000, period.sum())
                assertTrue(period.all { it > 0 })
            }
            val analysis = RemoSignalPlayback.analyze(signal)
            assertEquals(RemoPlaybackProtocol.SONY_SIRC, analysis.protocol)
            assertEquals(operation.bitCount, analysis.bitCount)
            assertEquals(operation.code, analysis.commandBits)
            assertEquals(3, analysis.capturedFrameCount)
            assertEquals(3, analysis.validFrameCount)
            assertFalse(analysis.shortened)
            assertEquals(operation, identifySonyTvPreset(signal))
            val action = IrRemoteAction("key", operation.displayName, signal,
                IrPlaybackMode.ORIGINAL, signalSource = IrSignalSource.SONY_TV_COMPATIBLE)
            assertEquals(signal, phonePlaybackSignal(action, capabilities))
        }
    }

    @Test
    fun strictIdentificationRejectsApproximationsMixedFramesOrMissingRepetitions() {
        val original = sonyTvSignal(SonyTvOperation.POWER)
        assertNull(identifySonyTvPreset(original.copy(freq = 39)))
        assertNull(identifySonyTvPreset(original.copy(data = original.data.take(26))))
        assertNull(identifySonyTvPreset(original.copy(data = original.data.take(52))))
        assertNull(identifySonyTvPreset(original.copy(data = original.data.toMutableList().apply { this[0] = 2399 })))
        assertNull(identifySonyTvPreset(original.copy(data = original.data.toMutableList().apply { this[25] += 1 })))
        assertNull(identifySonyTvPreset(original.copy(data = original.data.take(52) +
            sonyTvSignal(SonyTvOperation.MUTE).data.take(26))))
    }

    @Test
    fun publicSignatureIsAbsentForUnknownMixedOrInsufficientCaptures() {
        val power = sonyTvSignal(SonyTvOperation.POWER)
        val mixed = power.copy(data = power.data.take(52) + sonyTvSignal(SonyTvOperation.MUTE).data.take(26))
        listOf(mixed, power.copy(data = power.data.take(52)), power.copy(freq = 35),
            RemoSignal("us", 40, listOf(9000, 4500, 560))).forEach {
            assertNull(RemoSignalPlayback.analyze(it).commandBits)
        }
    }

    /** Decode the emitted pulses, not the enum's stored code. */
    private fun decodeFirstFrame(signal: RemoSignal): Pair<Int, Int> {
        val end = signal.data.indices.first { it % 2 == 1 && signal.data[it] > 5_000 }
        val bitCount = (end - 1) / 2
        assertEquals(2400, signal.data[0])
        var bits = 0
        repeat(bitCount) { bit ->
            assertEquals(600, signal.data[bit * 2 + 1])
            when (signal.data[bit * 2 + 2]) {
                600 -> Unit
                1200 -> bits = bits or (1 shl bit)
                else -> fail("Invalid SIRC mark")
            }
        }
        return bitCount to bits
    }
}
