package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal
import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RemoteLayoutsTest {
    private val action = IrRemoteAction("captured", "元の学習", RemoSignal("us", 39, listOf(2400, 600, 1200)))
    private val device = IrRemoteDevice("television", "リビング", "テレビ", listOf(action))

    @Test
    fun explicitHandsetModelRoundTripsWithoutChangingExistingSignalsOrIds() {
        val assigned = device.copy(remoteModelId = RemoteModel.SONY_RMF_TX400J.id)
        val encoded = InfraredRemoteJson.encode(listOf(assigned))
        assertEquals(1, JSONObject(encoded).getInt("version"))
        assertEquals("sony-rmf-tx400j", JSONObject(encoded).getJSONArray("devices")
            .getJSONObject(0).getString("remoteModelId"))
        val restored = InfraredRemoteJson.decode(encoded).single()
        assertEquals(assigned, restored)
        assertEquals(device.actions, restored.actions)
        assertEquals(device.actions.first().signal.toJson(), restored.actions.first().signal.toJson())
        assertNull(device.remoteModelId)
    }

    @Test
    fun missingOrNullModelMetadataRemainsAValidVersionOneDocumentAndIsNotInferred() {
        val json = JSONObject(InfraredRemoteJson.encode(listOf(device)))
        val stored = json.getJSONArray("devices").getJSONObject(0)
        assertFalse(stored.has("remoteModelId"))
        assertEquals(listOf(device), InfraredRemoteJson.decode(json.toString()))
        stored.put("remoteModelId", JSONObject.NULL)
        assertEquals(listOf(device), InfraredRemoteJson.decode(json.toString()))
        // Neither the category nor a full compatible command set assigns a physical model.
        val unassigned = device.copy(name = "SONY RMF-TX400J", actions = appendSonyTvActions(emptyList()).actions)
        assertNull(InfraredRemoteJson.decode(InfraredRemoteJson.encode(listOf(unassigned))).single().remoteModelId)
        assertNull(remoteLayout(unassigned.remoteModelId))
    }

    @Test
    fun unknownModelIdsArePreservedForTransferAndUseTheGenericFallback() {
        val future = device.copy(remoteModelId = "another-maker-future-handset")
        assertEquals(listOf(future), InfraredRemoteJson.decode(InfraredRemoteJson.encode(listOf(future))))
        assertNull(remoteModel(future.remoteModelId))
        assertNull(remoteLayout(future.remoteModelId))
        assertNull(remoteLayout(null))
        assertNull(remoteLayout("SONY-RMF-TX400J"))
        assertEquals(RemoteModel.PANASONIC_HK9488, remoteModel("panasonic-hk9488"))
        assertEquals(RemoteModel.PANASONIC_HK9488, remoteLayout(RemoteModel.PANASONIC_HK9488.id)?.model)
    }

    @Test
    fun blankOrNonStringModelMetadataRejectsTheWholeDocument() {
        listOf<Any>("", " \n", 123, 1.25, false, JSONObject()).forEach { invalid ->
            val json = JSONObject(InfraredRemoteJson.encode(listOf(device)))
            json.getJSONArray("devices").getJSONObject(0).put("remoteModelId", invalid)
            assertThrows(IOException::class.java) { InfraredRemoteJson.decode(json.toString()) }
        }
        listOf("", "\t").forEach { invalid ->
            assertThrows(IOException::class.java) {
                InfraredRemoteJson.encode(listOf(device.copy(remoteModelId = invalid)))
            }
        }
    }

    @Test
    fun photographedSonyLayoutContainsEveryInfraredButtonExactlyOnceAndOneVoiceAffordance() {
        val layout = remoteLayout("sony-rmf-tx400j")!!
        assertEquals("RMF-TX400J", layout.model.modelName)
        assertEquals(RemoteModel.SONY_RMF_TX400J, layout.model)
        val keys = layout.rows.flatMap { it.keys }.filterNotNull()
        val infrared = keys.filterIsInstance<RemoteLayoutKey.Sony>().map { it.operation }
        assertEquals(56, infrared.size)
        assertEquals(56, infrared.distinct().size)
        assertEquals(SONY_TV_OPERATIONS.toSet(), infrared.toSet())
        assertEquals(1, keys.count { it === RemoteLayoutKey.VoiceInput })
        assertEquals(layout.rows.size, layout.rows.map { it.id }.distinct().size)
        assertTrue(keys.filterIsInstance<RemoteLayoutKey.Sony>().all { it.label.isNotBlank() })
    }

    @Test
    fun topAppsNumbersAndColorButtonsFollowTheActualPhotographedPositions() {
        val rows = remoteLayout("sony-rmf-tx400j")!!.rows
        assertEquals(listOf(SonyTvOperation.INPUT, SonyTvOperation.POWER), operations(rows[0]))
        assertEquals(listOf(SonyTvOperation.HULU, SonyTvOperation.NETFLIX), operations(rows[1]))
        assertEquals(listOf(SonyTvOperation.U_NEXT, SonyTvOperation.ABEMA), operations(rows[2]))
        assertEquals(listOf(SonyTvOperation.YOUTUBE, SonyTvOperation.APPS), operations(rows[3]))
        assertEquals(listOf(SonyTvOperation.TERRESTRIAL_DIGITAL, SonyTvOperation.BS_CS, SonyTvOperation.TEN_KEY), operations(rows[4]))
        assertEquals(listOf(
            SonyTvOperation.NUMBER_1, SonyTvOperation.NUMBER_2, SonyTvOperation.NUMBER_3,
            SonyTvOperation.NUMBER_4, SonyTvOperation.NUMBER_5, SonyTvOperation.NUMBER_6,
            SonyTvOperation.NUMBER_7, SonyTvOperation.NUMBER_8, SonyTvOperation.NUMBER_9,
            SonyTvOperation.NUMBER_10, SonyTvOperation.NUMBER_11, SonyTvOperation.NUMBER_12,
        ), rows.subList(5, 9).flatMap(::operations))
        assertTrue(rows.subList(5, 9).all { it.keys.size == 3 })
        assertEquals(listOf(SonyTvOperation.BLUE, SonyTvOperation.RED, SonyTvOperation.GREEN, SonyTvOperation.YELLOW), operations(rows[9]))
        assertEquals(SonyTvOperation.RECORDER_HOME, (rows[10].keys[0] as RemoteLayoutKey.Sony).operation)
        assertSame(RemoteLayoutKey.VoiceInput, rows[10].keys[1])
        assertEquals(SonyTvOperation.DATA, (rows[10].keys[2] as RemoteLayoutKey.Sony).operation)
    }

    @Test
    fun directionPadRockersAndTransportKeepTheirPhysicalGapsAndOrder() {
        val rows = remoteLayout("sony-rmf-tx400j")!!.rows
        val pad = rows.filter { it.kind == RemoteLayoutRowKind.DIRECTION_PAD }
        assertEquals(3, pad.size)
        assertEquals(listOf(null, SonyTvOperation.UP, null), positionedOperations(pad[0]))
        assertEquals(listOf(SonyTvOperation.LEFT, SonyTvOperation.CONFIRM, SonyTvOperation.RIGHT), positionedOperations(pad[1]))
        assertEquals(listOf(null, SonyTvOperation.DOWN, null), positionedOperations(pad[2]))
        val rockers = rows.filter { it.kind == RemoteLayoutRowKind.VOLUME_CHANNEL }
        assertEquals(3, rockers.size)
        assertEquals(listOf(SonyTvOperation.VOLUME_UP, null, SonyTvOperation.CHANNEL_UP), positionedOperations(rockers[0]))
        assertEquals(listOf(null, SonyTvOperation.MUTE, null), positionedOperations(rockers[1]))
        assertEquals(listOf(SonyTvOperation.VOLUME_DOWN, null, SonyTvOperation.CHANNEL_DOWN), positionedOperations(rockers[2]))
        assertEquals(listOf(SonyTvOperation.AUDIO, SonyTvOperation.SUBTITLES, SonyTvOperation.DISPLAY), operations(rows[20]))
        assertEquals(listOf(SonyTvOperation.REWIND, SonyTvOperation.PLAY, SonyTvOperation.FAST_FORWARD), operations(rows[21]))
        assertEquals(listOf(SonyTvOperation.PREVIOUS, SonyTvOperation.PAUSE, SonyTvOperation.NEXT), operations(rows[22]))
        assertEquals(listOf(SonyTvOperation.HELP, SonyTvOperation.STOP, SonyTvOperation.RECORDINGS), operations(rows[23]))
    }

    private fun operations(row: RemoteLayoutRow): List<SonyTvOperation> =
        row.keys.filterIsInstance<RemoteLayoutKey.Sony>().map { it.operation }

    private fun positionedOperations(row: RemoteLayoutRow): List<SonyTvOperation?> =
        row.keys.map { (it as? RemoteLayoutKey.Sony)?.operation }
}
