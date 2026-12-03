package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class RemoteImportTest {
    private val originalAction = IrRemoteAction("power", "いつもの電源", sonyTvSignal(SonyTvOperation.POWER))
    private val device = IrRemoteDevice("tv", "リビング", "テレビ", listOf(originalAction))
    private val addedAction = IrRemoteAction("volume", "音量", sonyTvSignal(SonyTvOperation.VOLUME_UP))

    @Test
    fun importCanFillAnUnsetModelAndAppendOnlyNewActionsWithoutChangingOtherDevices() {
        val other = IrRemoteDevice("light", "照明", "照明", remoteModelId = "panasonic-hk9488")
        val existing = listOf(device, other)
        val incoming = device.copy(remoteModelId = "sony-rmf-tx400j", actions = listOf(originalAction, addedAction))
        val imported = listOf(incoming, IrRemoteDevice("new", "扇風機", "扇風機"))
        val beforeExisting = InfraredRemoteJson.encode(existing)
        val beforeImported = InfraredRemoteJson.encode(imported)
        val merged = mergeImportedRemoteDevices(existing, imported)
        assertEquals(listOf("tv", "light", "new"), merged.map { it.id })
        assertEquals("sony-rmf-tx400j", merged[0].remoteModelId)
        assertEquals(listOf(originalAction, addedAction), merged[0].actions)
        assertSame(originalAction, merged[0].actions[0])
        assertSame(other, merged[1])
        assertEquals(beforeExisting, InfraredRemoteJson.encode(existing))
        assertEquals(beforeImported, InfraredRemoteJson.encode(imported))
        assertEquals(merged, mergeImportedRemoteDevices(merged, imported))
    }

    @Test
    fun oldJsonWithoutAModelCannotEraseAKnownOrUnknownRegisteredModel() {
        // Encoding without metadata and then decoding models a real version-one legacy export.
        val legacy = InfraredRemoteJson.decode(InfraredRemoteJson.encode(listOf(
            device.copy(actions = listOf(originalAction, addedAction)),
        )))
        assertNull(legacy.single().remoteModelId)
        listOf("sony-rmf-tx400j", "future-vendor-remote").forEach { model ->
            val current = device.copy(remoteModelId = model)
            val result = mergeImportedRemoteDevices(listOf(current), legacy).single()
            assertEquals(model, result.remoteModelId)
            assertEquals(listOf(originalAction, addedAction), result.actions)
            assertEquals(listOf(result), mergeImportedRemoteDevices(listOf(result), listOf(result)))
        }
        val futureImport = device.copy(remoteModelId = "future-vendor-remote")
        assertEquals("future-vendor-remote", mergeImportedRemoteDevices(listOf(device), listOf(futureImport)).single().remoteModelId)
    }

    @Test
    fun conflictingModelsDeviceMetadataOrActionContentsRejectWithoutMutatingInputs() {
        val current = device.copy(remoteModelId = "sony-rmf-tx400j")
        val before = InfraredRemoteJson.encode(listOf(current))
        val conflicts = listOf(
            current.copy(remoteModelId = "panasonic-hk9488"),
            current.copy(remoteModelId = "future-vendor-remote"),
            current.copy(name = "別の名前"),
            current.copy(category = "オーディオ"),
            current.copy(actions = listOf(originalAction.copy(signal = RemoSignal("us", 38, listOf(500, 600, 500))))),
        )
        conflicts.forEach { incoming ->
            val importedBefore = InfraredRemoteJson.encode(listOf(incoming))
            assertThrows(IllegalArgumentException::class.java) {
                mergeImportedRemoteDevices(listOf(current), listOf(incoming))
            }
            assertEquals(before, InfraredRemoteJson.encode(listOf(current)))
            assertEquals(importedBefore, InfraredRemoteJson.encode(listOf(incoming)))
        }
    }

    @Test
    fun bothDocumentsAndTheGlobalMergedActionIdsAreValidatedBeforeReturning() {
        assertThrows(IOException::class.java) {
            mergeImportedRemoteDevices(listOf(device), listOf(device, device))
        }
        assertThrows(IOException::class.java) {
            mergeImportedRemoteDevices(listOf(device, device), emptyList())
        }
        val anotherDeviceReusingActionId = device.copy(id = "another", name = "別のTV")
        assertThrows(IOException::class.java) {
            mergeImportedRemoteDevices(listOf(device), listOf(anotherDeviceReusingActionId))
        }
        assertEquals(listOf(originalAction), device.actions)
        assertNull(device.remoteModelId)
    }

    @Test
    fun explicitSwingBindingCanBeImportedWithANewActionWithoutAlteringItsRawCapture() {
        val captured = IrRemoteAction("swing", "学習したスイング",
            RemoSignal("us", 31, listOf(65_535, 500, 65_535)), IrPlaybackMode.ORIGINAL)
        val current = IrRemoteDevice("ac", "エアコン", "エアコン", listOf(originalAction),
            RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id)
        val incoming = current.copy(actions = listOf(originalAction, captured), acSwingActionId = captured.id)
        val beforeCurrent = InfraredRemoteJson.encode(listOf(current))
        val beforeIncoming = InfraredRemoteJson.encode(listOf(incoming))
        val merged = mergeImportedRemoteDevices(listOf(current), listOf(incoming)).single()
        assertEquals(captured.id, merged.acSwingActionId)
        assertEquals(listOf(originalAction, captured), merged.actions)
        assertSame(captured, merged.actions.last())
        assertEquals(31, merged.actions.last().signal.frequencyKhz)
        assertEquals(listOf(65_535, 500, 65_535), merged.actions.last().signal.data)
        assertNull(merged.actions.last().transmitFrequencyKhz)
        assertEquals(beforeCurrent, InfraredRemoteJson.encode(listOf(current)))
        assertEquals(beforeIncoming, InfraredRemoteJson.encode(listOf(incoming)))
        assertEquals(listOf(merged), mergeImportedRemoteDevices(listOf(merged), listOf(incoming)))
    }

    @Test
    fun oldImportsCannotEraseAnExistingBindingAndUnknownModelBindingsRemainTransferable() {
        val captured = addedAction.copy(id = "explicit-swing", name = "明示した学習")
        listOf(RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id, "future-ac-handset").forEach { model ->
            val current = IrRemoteDevice("ac", "エアコン", "エアコン", listOf(originalAction, captured), model, captured.id)
            val legacy = current.copy(remoteModelId = null, acSwingActionId = null)
            val merged = mergeImportedRemoteDevices(listOf(current), listOf(legacy)).single()
            assertEquals(current, merged)
            assertEquals(current, mergeImportedRemoteDevices(listOf(legacy), listOf(current)).single())
            assertEquals(listOf(current), mergeImportedRemoteDevices(listOf(current), listOf(current)))
        }
    }

    @Test
    fun conflictingNonNullBindingsRejectWithoutMutatingEitherDocument() {
        val first = originalAction.copy(id = "swing-one")
        val second = addedAction.copy(id = "swing-two")
        val current = IrRemoteDevice("ac", "エアコン", "エアコン", listOf(first, second),
            RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id, first.id)
        val incoming = current.copy(acSwingActionId = second.id)
        val beforeCurrent = InfraredRemoteJson.encode(listOf(current))
        val beforeIncoming = InfraredRemoteJson.encode(listOf(incoming))
        assertThrows(IllegalArgumentException::class.java) {
            mergeImportedRemoteDevices(listOf(current), listOf(incoming))
        }
        assertEquals(beforeCurrent, InfraredRemoteJson.encode(listOf(current)))
        assertEquals(beforeIncoming, InfraredRemoteJson.encode(listOf(incoming)))
    }

    @Test
    fun anInvalidImportedBindingIsRejectedEvenIfTheExistingDocumentContainsItsAction() {
        val current = IrRemoteDevice("ac", "エアコン", "エアコン", listOf(originalAction),
            RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id)
        val dangling = current.copy(actions = emptyList(), acSwingActionId = originalAction.id)
        val beforeCurrent = InfraredRemoteJson.encode(listOf(current))
        assertThrows(IOException::class.java) {
            mergeImportedRemoteDevices(listOf(current), listOf(dangling))
        }
        assertEquals(beforeCurrent, InfraredRemoteJson.encode(listOf(current)))
        assertNull(current.acSwingActionId)
    }
}
