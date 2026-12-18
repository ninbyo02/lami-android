package io.github.ninbyo02.lami.models

import org.junit.Assert.*
import org.junit.Test

class ModelCenterRecommendationTest {
    private val gib = 1_073_741_824L
    private val catalog = ModelCenterCatalog.packages
    private fun device(
        ram: Long = 16 * gib,
        disk: Long = 20 * gib,
        available: Long = 12 * gib,
        lowRam: Boolean = false,
        cpu: Boolean = true,
    ) = ModelCenterDevice("SM8750", ram, available, lowRam, disk, cpu, false, false)

    @Test fun smallerPinnedTextCandidatePreferred() {
        val choice = ModelCenterRecommendation.choose(device(), ModelSetupMode.LOCAL_TEXT, catalog)!!
        assertEquals(catalog.first(), choice.model)
        assertFalse(choice.withProjector)
        assertEquals(choice.model.body.bytes, choice.additionalBytes)
    }

    @Test fun mediaRequiresMatchingProjectorAndExtraRam() {
        val choice = ModelCenterRecommendation.choose(device(), ModelSetupMode.LOCAL_MEDIA, catalog)!!
        assertTrue(choice.withProjector)
        assertEquals(choice.model.body.bytes + choice.model.projector!!.bytes, choice.additionalBytes)
        assertNull(ModelCenterRecommendation.choose(device(ram = 11 * gib), ModelSetupMode.LOCAL_MEDIA, catalog))
    }

    @Test fun midrangeOrMissingRuntimeIsNotRecommended() {
        assertNull(ModelCenterRecommendation.choose(device(ram = 8 * gib), ModelSetupMode.LOCAL_TEXT, catalog))
        assertNull(ModelCenterRecommendation.choose(device(cpu = false), ModelSetupMode.LOCAL_TEXT, catalog))
        assertNull(ModelCenterRecommendation.choose(device(lowRam = true), ModelSetupMode.LOCAL_TEXT, catalog))
    }

    @Test fun diskBudgetIncludesStagingAndReserve() {
        val model = catalog.first()
        assertEquals(ModelCandidateStatus.LOW_STORAGE,
            ModelCenterRecommendation.assess(device(disk = model.body.bytes), model, false).status)
        val partial = model.body.bytes / 2
        val choice = ModelCenterRecommendation.assess(device(disk = model.body.bytes), model, false,
            mapOf(model.body.sha256 to partial))
        assertEquals(ModelCandidateStatus.CANDIDATE, choice.status)
        assertEquals(model.body.bytes - partial, choice.additionalBytes)
    }

    @Test fun existingBytesAreClampedAndNeverReduceRamEstimate() {
        val model = catalog.first()
        val choice = ModelCenterRecommendation.assess(device(ram = 8 * gib), model, false,
            mapOf(model.body.sha256 to Long.MAX_VALUE))
        assertEquals(0L, choice.additionalBytes)
        assertEquals(ModelCandidateStatus.LOW_RAM, choice.status)
    }

    @Test fun lowCurrentlyAvailableRamIsWarningNotProof() {
        val choice = ModelCenterRecommendation.choose(device(available = gib), ModelSetupMode.LOCAL_TEXT, catalog)!!
        assertTrue(choice.lowAvailableRam)
        assertEquals(ModelCandidateStatus.CANDIDATE, choice.status)
    }

    @Test fun serverAndManualNeverChooseAnArtifact() {
        assertNull(ModelCenterRecommendation.choose(device(), ModelSetupMode.SERVER, catalog))
        assertNull(ModelCenterRecommendation.choose(device(), ModelSetupMode.MANUAL, catalog))
    }
}
