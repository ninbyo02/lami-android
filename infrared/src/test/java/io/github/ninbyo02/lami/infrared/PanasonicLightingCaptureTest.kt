package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal
import org.junit.Assert.*
import org.junit.Test

class PanasonicLightingCaptureTest {
    @Test
    fun fullCaptureContainsTwoDifferentCommandsAndIsNeverRewrittenByInspection() {
        val raw = capture("full")
        val original = raw.toJson()
        val inspected = requireNotNull(inspectPanasonicLightingCapture(raw))
        assertEquals(listOf(0x35, 0x2d), inspected.commands)
        assertTrue(inspected.hasMixedCommands)
        assertTrue(inspected.description().contains("CH2 点灯・普段 → CH1 点灯・普段"))
        assertEquals(original, raw.toJson())
    }

    @Test
    fun usualCaptureContainsTwoIdenticalCommandsEvenWithCaptureArtifacts() {
        val inspected = requireNotNull(inspectPanasonicLightingCapture(capture("usual")))
        assertEquals(listOf(0x2d, 0x2d), inspected.commands)
        assertFalse(inspected.hasMixedCommands)
    }

    @Test
    fun changedChecksumOrManufacturerIsNotRecognizedAsLighting() {
        val raw = capture("full")
        // Use only the first clean frame and invert one transmitted bit, preserving valid timing.
        fun flipSpace(index: Int) = raw.copy(data = raw.data.take(83).toMutableList().apply {
            this[index] += if (this[index] < 900) 864 else -864
        })
        assertNull(inspectPanasonicLightingCapture(flipSpace(3)))
        assertNull(inspectPanasonicLightingCapture(flipSpace(81)))
    }

    @Test
    fun compatibilityHintRequiresLightingRecognitionAndASupportedTrialCarrier() {
        val raw = capture("full")
        assertTrue(canOfferPanasonicLightingCompatibility(raw,
            PhoneIrCapabilities(true, listOf(36_000..36_000))))
        assertTrue(canOfferPanasonicLightingCompatibility(raw,
            PhoneIrCapabilities(true, listOf(38_000..38_000))))
        assertFalse(canOfferPanasonicLightingCompatibility(raw,
            PhoneIrCapabilities(true, listOf(40_000..40_000))))
        assertFalse(canOfferPanasonicLightingCompatibility(raw,
            PhoneIrCapabilities(false, emptyList())))
        assertFalse(canOfferPanasonicLightingCompatibility(raw.copy(data = listOf(9000, 4500, 560)),
            PhoneIrCapabilities(true, listOf(36_000..36_000))))
    }

    @Test
    fun timerAndSetupCommandsAreDescribedWithTheirOwnAddress() {
        val timer = requireNotNull(inspectPanasonicLightingCapture(
            panasonicLightingSignal(PanasonicLightingOperation.SLEEP_30, 2, 38)))
        assertEquals(listOf(0x39), timer.addresses)
        assertTrue(timer.description().contains("CH2 おやすみ30分（設定／解除）"))
        val setup = requireNotNull(inspectPanasonicLightingCapture(
            panasonicLightingSignal(PanasonicLightingOperation.CHANNEL_CONFIRM, 3, 38)))
        assertTrue(setup.description().contains("CH3 チャンネル確定（設定用）"))
    }

    private fun capture(name: String) = javaClass.getResourceAsStream("/remo/panasonic-hk9488-$name-capture.json")!!
        .bufferedReader().use { RemoSignal.parse(it.readText()) }
}
