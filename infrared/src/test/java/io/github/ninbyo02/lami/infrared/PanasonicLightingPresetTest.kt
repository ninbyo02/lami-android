package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal
import org.junit.Assert.*
import org.junit.Test

class PanasonicLightingPresetTest {
    @Test
    fun eachChannelAndTrialCarrierProduceTheMeasuredFullBrightnessCommand() {
        val expectedCommands = listOf(
            listOf(0x2c, 0x52, 0x09, 0x2c, 0x25),
            listOf(0x2c, 0x52, 0x09, 0x34, 0x3d),
            listOf(0x2c, 0x52, 0x09, 0x3c, 0x35),
        )
        for (channel in 1..3) {
            for (carrier in listOf(36, 38)) {
                val signal = panasonicLightingFullOnSignal(channel, carrier)
                assertEquals("us", signal.format)
                assertEquals(carrier, signal.freq)
                val bytes = decodeSingleFrame(signal)
                assertEquals(expectedCommands[channel - 1], bytes)
                assertEquals(bytes[2] xor bytes[3], bytes[4])
            }
        }
    }

    @Test
    fun firstByteIsSentLeastSignificantBitFirst() {
        // 0x2c is 00101100 when read from the most significant side; transmission must be 00110100.
        val signal = panasonicLightingFullOnSignal(1, 38)
        val firstByteSpaces = (0 until 8).map { signal.data[3 + 2 * it] }
        assertEquals(listOf(450, 450, 1_300, 1_300, 450, 1_300, 450, 450), firstByteSpaces)
    }

    @Test
    fun eachSignalIsOnePositiveFrameWithTheDocumentedHeaderAndStopMark() {
        for (channel in 1..3) {
            val signal = panasonicLightingFullOnSignal(channel, 38)
            assertEquals(83, signal.data.size)
            assertEquals(listOf(3_450, 1_700), signal.data.take(2))
            assertEquals(450, signal.data.last())
            assertTrue(signal.data.all { it > 0 })
            assertEquals(1, signal.data.count { it == 3_450 })
            assertTrue(signal.data.sumOf { it.toLong() } < 2_000_000L)
        }
    }

    @Test
    fun generatedCommandsAreRecognizedAsSingleUnmixedFullBrightnessFrames() {
        val commands = listOf(0x2c, 0x34, 0x3c)
        for (channel in 1..3) {
            for (carrier in listOf(36, 38)) {
                val inspected = requireNotNull(inspectPanasonicLightingCapture(
                    panasonicLightingFullOnSignal(channel, carrier),
                ))
                assertEquals(listOf(commands[channel - 1]), inspected.commands)
                assertFalse(inspected.hasMixedCommands)
            }
        }
    }

    @Test
    fun rejectsChannelsOutsideTheThreeExplicitTrialChoices() {
        for (channel in listOf(Int.MIN_VALUE, -1, 0, 4, Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) {
                panasonicLightingFullOnSignal(channel, 38)
            }
        }
    }

    @Test
    fun rejectsCarriersOutsideTheTwoExplicitTrialChoices() {
        for (carrier in listOf(Int.MIN_VALUE, -1, 0, 30, 33, 34, 35, 37, 40, 56, Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) {
                panasonicLightingFullOnSignal(1, carrier)
            }
        }
    }

    @Test
    fun everyOperationMatchesThePublishedBytesOnEachChannelAndBothCarriers() {
        for ((operation, channelHex) in goldenCommands) {
            for (channel in 1..3) {
                for (carrier in listOf(36, 38)) {
                    val signal = panasonicLightingSignal(operation, channel, carrier)
                    val expected = channelHex[channel - 1].chunked(2).map { it.toInt(16) }
                    assertEquals("$operation CH$channel $carrier kHz", expected, decodeSingleFrame(signal))
                    assertEquals(carrier, signal.frequencyKhz)
                    assertEquals(PanasonicLightingPreset(operation, channel), identifyPanasonicLightingPreset(signal))
                    assertTrue(signal.data.all { it > 0 })
                    assertTrue(signal.data.sumOf { it.toLong() } < 2_000_000L)
                }
            }
        }
    }

    @Test
    fun dailySetIncludesSevenControlsAndExcludesReceiverConfigurationAndColorAdjustment() {
        assertEquals(listOf("全灯", "点灯・普段", "消灯", "常夜灯", "明るい", "暗い", "おやすみ30分（設定／解除）"),
            PANASONIC_LIGHTING_DAILY_OPERATIONS.map { it.label })
        assertTrue(PANASONIC_LIGHTING_DAILY_OPERATIONS.none { it.isConfiguration })
        assertTrue(PanasonicLightingOperation.CHANNEL_CONFIRM.isConfiguration)
        assertEquals(setOf(PanasonicLightingOperation.BRIGHTER, PanasonicLightingOperation.DIMMER),
            PanasonicLightingOperation.values().filter { it.isRepeatable }.toSet())
    }

    @Test
    fun timerAndChannelConfirmationUseTheirOwnAddressAndChannelTables() {
        assertEquals(listOf(0xa1, 0xaa, 0xb3), (1..3).map {
            decodeSingleFrame(panasonicLightingSignal(PanasonicLightingOperation.SLEEP_30, it, 38))[3]
        })
        assertEquals(listOf(0xda, 0xdb, 0xdc), (1..3).map {
            decodeSingleFrame(panasonicLightingSignal(PanasonicLightingOperation.CHANNEL_CONFIRM, it, 38))[3]
        })
        for (operation in listOf(PanasonicLightingOperation.SLEEP_30, PanasonicLightingOperation.CHANNEL_CONFIRM)) {
            for (channel in 1..3) assertEquals(0x39,
                decodeSingleFrame(panasonicLightingSignal(operation, channel, 38))[2])
        }
    }

    @Test
    fun strictIdentificationRejectsCapturedArtifactsExtraBitsAndUnsupportedCarrier() {
        for (button in listOf("usual", "full")) {
            val capture = javaClass.getResourceAsStream("/remo/panasonic-hk9488-$button-capture.json")!!
                .bufferedReader().use { RemoSignal.parse(it.readText()) }
            assertNull(identifyPanasonicLightingPreset(capture))
        }
        val signal = panasonicLightingFullOnSignal(1, 38)
        assertNull(identifyPanasonicLightingPreset(signal.copy(freq = 35)))
        assertNull(identifyPanasonicLightingPreset(signal.copy(freq = 40)))
        assertNull(identifyPanasonicLightingPreset(signal.copy(data = signal.data + List(16) { 450 })))
        assertNull(identifyPanasonicLightingPreset(signal.copy(data = signal.data.toMutableList().apply { this[2] = 65_535 })))
        assertNull(identifyPanasonicLightingPreset(signal.copy(data = signal.data.toMutableList().apply { this[1] = 1_699 })))
        assertNull(identifyPanasonicLightingPreset(signal.copy(data = signal.data.toMutableList().apply { this[2] = 0 })))
        val mutable = signal.data.toMutableList()
        val externallyChanged = signal.copy(data = mutable)
        mutable[2] = -450
        assertNull(identifyPanasonicLightingPreset(externallyChanged))
    }

    @Test
    fun strictIdentificationRejectsBadChecksumWrongManufacturerAndUnknownCommands() {
        val signal = panasonicLightingFullOnSignal(1, 38)
        fun flip(vararg bits: Int) = signal.copy(data = signal.data.toMutableList().apply {
            bits.forEach { bit ->
                val index = 3 + bit * 2
                this[index] = if (this[index] == 450) 1_300 else 450
            }
        })
        assertNull(identifyPanasonicLightingPreset(flip(32))) // Parity changed only.
        assertNull(identifyPanasonicLightingPreset(flip(0))) // Wrong manufacturer, valid parity.
        // 2C -> 29 and 25 -> 20: valid parity, but command 29 is not in the supported table.
        assertNull(identifyPanasonicLightingPreset(flip(24, 26, 32, 34)))
    }

    @Test
    fun identificationDoesNotChangeTheInputSignal() {
        val signal = panasonicLightingSignal(PanasonicLightingOperation.SLEEP_30, 3, 38)
        val saved = signal.toJson()
        assertEquals(PanasonicLightingPreset(PanasonicLightingOperation.SLEEP_30, 3),
            identifyPanasonicLightingPreset(signal))
        assertEquals(saved, signal.toJson())
    }

    @Test
    fun genericEncoderRejectsInvalidChannelAndCarrierForEveryOperation() {
        for (operation in PanasonicLightingOperation.values()) {
            for (channel in listOf(0, 4)) assertThrows(IllegalArgumentException::class.java) {
                panasonicLightingSignal(operation, channel, 38)
            }
            for (carrier in listOf(35, 37, 40)) assertThrows(IllegalArgumentException::class.java) {
                panasonicLightingSignal(operation, 1, carrier)
            }
        }
    }

    // Independent published bytes: no command offset/checksum generation is used in this oracle.
    private val goldenCommands = linkedMapOf(
        PanasonicLightingOperation.FULL_ON to listOf("2C52092C25", "2C5209343D", "2C52093C35"),
        PanasonicLightingOperation.PREFERRED_ON to listOf("2C52092D24", "2C5209353C", "2C52093D34"),
        PanasonicLightingOperation.OFF to listOf("2C52092F26", "2C5209373E", "2C52093F36"),
        PanasonicLightingOperation.NIGHT_LIGHT to listOf("2C52092E27", "2C5209363F", "2C52093E37"),
        PanasonicLightingOperation.BRIGHTER to listOf("2C52092A23", "2C5209323B", "2C52093A33"),
        PanasonicLightingOperation.DIMMER to listOf("2C52092B22", "2C5209333A", "2C52093B32"),
        PanasonicLightingOperation.SLEEP_30 to listOf("2C5239A198", "2C5239AA93", "2C5239B38A"),
        PanasonicLightingOperation.CHANNEL_CONFIRM to listOf("2C5239DAE3", "2C5239DBE2", "2C5239DCE5"),
    )

    /** Decode the time-domain frame directly; expected bytes are independent golden measurements. */
    private fun decodeSingleFrame(signal: RemoSignal): List<Int> {
        assertEquals(83, signal.data.size)
        assertEquals(listOf(3_450, 1_700), signal.data.take(2))
        assertEquals(450, signal.data.last())
        return (0 until 5).map { byteIndex ->
            (0 until 8).fold(0) { value, bitIndex ->
                val markIndex = 2 + 2 * (byteIndex * 8 + bitIndex)
                assertEquals(450, signal.data[markIndex])
                val bit = when (signal.data[markIndex + 1]) {
                    450 -> 0
                    1_300 -> 1
                    else -> error("Unexpected space in the generated frame")
                }
                value or (bit shl bitIndex)
            }
        }
    }
}
