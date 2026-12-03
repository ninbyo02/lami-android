package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal
import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ToshibaAcLearnedBindingsTest {
    private val learned = IrRemoteAction("captured-swing", "学習した操作", RemoSignal("us", 31, listOf(4500, 4500, 592)),
        IrPlaybackMode.ORIGINAL)
    private val other = IrRemoteAction("other", "停止", RemoSignal("us", 38, listOf(9000, 4500, 560)))
    private val device = IrRemoteDevice("air-conditioner", "エアコン", "エアコン", listOf(learned, other),
        RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id)

    @Test
    fun explicitAssignmentChangesOnlyTheReferenceAndPreservesUnsupportedMeasuredFrequency() {
        val before = learned.signal.toJson()
        val bound = bindToshibaAcSwing(device, learned.id)
        assertNull(device.acSwingActionId)
        assertEquals(learned.id, bound.acSwingActionId)
        assertEquals(device, bound.copy(acSwingActionId = null))
        assertSame(device.actions, bound.actions)
        assertSame(learned, boundToshibaAcSwingAction(bound))
        assertEquals(31, boundToshibaAcSwingAction(bound)!!.signal.frequencyKhz)
        assertNull(boundToshibaAcSwingAction(bound)!!.transmitFrequencyKhz)
        assertEquals(before, learned.signal.toJson())
        assertEquals(device, bindToshibaAcSwing(bound, null))
    }

    @Test
    fun oldDocumentsWithMissingOrNullReferenceNeverInferSwingFromNames() {
        val named = device.copy(actions = listOf(learned.copy(name = "スイング"), other))
        val root = JSONObject(InfraredRemoteJson.encode(listOf(named)))
        val stored = root.getJSONArray("devices").getJSONObject(0)
        assertFalse(stored.has("acSwingActionId"))
        assertNull(InfraredRemoteJson.decode(root.toString()).single().acSwingActionId)
        assertNull(boundToshibaAcSwingAction(named))
        stored.put("acSwingActionId", JSONObject.NULL)
        assertEquals(listOf(named), InfraredRemoteJson.decode(root.toString()))
    }

    @Test
    fun bindingRoundTripsWithTheCompleteDocumentAndSurvivesRenaming() {
        val bound = bindToshibaAcSwing(device, learned.id)
        val unrelated = IrRemoteDevice("television", "テレビ", "テレビ", listOf(other.copy(id = "tv-power")),
            RemoteModel.SONY_RMF_TX400J.id)
        val decoded = InfraredRemoteJson.decode(InfraredRemoteJson.encode(listOf(unrelated, bound)))
        assertEquals(listOf(unrelated, bound), decoded)
        assertEquals(1, JSONObject(InfraredRemoteJson.encode(decoded)).getInt("version"))
        val renamed = decoded.last().copy(name = "居間", actions = decoded.last().actions.map {
            if (it.id == learned.id) it.copy(name = "名前を変更したボタン") else it
        })
        assertEquals(learned.id, boundToshibaAcSwingAction(renamed)!!.id)
        assertEquals("名前を変更したボタン", boundToshibaAcSwingAction(renamed)!!.name)
        assertEquals(learned.signal, boundToshibaAcSwingAction(renamed)!!.signal)
    }

    @Test
    fun unknownModelsAndOtherCategoriesPreserveValidReferencesWithoutActivatingThem() {
        val bound = bindToshibaAcSwing(device, learned.id)
        listOf(bound.copy(remoteModelId = "future-ac-handset"), bound.copy(category = "その他"),
            bound.copy(remoteModelId = null)).forEach { stored ->
            assertEquals(listOf(stored), InfraredRemoteJson.decode(InfraredRemoteJson.encode(listOf(stored))))
            assertNull(boundToshibaAcSwingAction(stored))
            assertThrows(IllegalArgumentException::class.java) { bindToshibaAcSwing(stored, learned.id) }
        }
    }

    @Test
    fun blankNonStringDanglingAndCrossDeviceReferencesRejectTheWholeDocument() {
        listOf<Any>("", " \n", 1, 1.5, true, JSONObject(), "not-present").forEach { invalid ->
            val root = JSONObject(InfraredRemoteJson.encode(listOf(device)))
            root.getJSONArray("devices").getJSONObject(0).put("acSwingActionId", invalid)
            assertThrows(IOException::class.java) { InfraredRemoteJson.decode(root.toString()) }
        }
        assertThrows(IOException::class.java) { InfraredRemoteJson.encode(listOf(device.copy(acSwingActionId = "not-present"))) }
        val otherDevice = IrRemoteDevice("other-device", "別のエアコン", "エアコン", listOf(other.copy(id = "elsewhere")))
        assertThrows(IOException::class.java) {
            InfraredRemoteJson.encode(listOf(device.copy(acSwingActionId = "elsewhere"), otherDevice))
        }
        assertNull(device.acSwingActionId)
        assertEquals(listOf(learned, other), device.actions)
    }

    @Test
    fun setterAndResolverRejectGeneratedOrAmbiguousActionsWithoutChangingStoredData() {
        val generated = other.copy(id = "generated", signalSource = IrSignalSource.TOSHIBA_AC_COMPATIBLE)
        val withGenerated = device.copy(actions = device.actions + generated)
        assertThrows(IllegalArgumentException::class.java) { bindToshibaAcSwing(withGenerated, generated.id) }
        assertNull(boundToshibaAcSwingAction(withGenerated.copy(acSwingActionId = generated.id)))
        assertThrows(IllegalArgumentException::class.java) { bindToshibaAcSwing(device, "") }
        assertThrows(IllegalArgumentException::class.java) { bindToshibaAcSwing(device, "missing") }
        val duplicate = device.copy(actions = device.actions + learned.copy(name = "同じID"))
        assertThrows(IllegalArgumentException::class.java) { bindToshibaAcSwing(duplicate, learned.id) }
        assertNull(boundToshibaAcSwingAction(duplicate.copy(acSwingActionId = learned.id)))
        assertNull(device.acSwingActionId)
        assertSame(learned, device.actions.first())
    }
}
