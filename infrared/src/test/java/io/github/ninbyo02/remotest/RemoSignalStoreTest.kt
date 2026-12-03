package io.github.ninbyo02.remotest

import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class RemoSignalStoreTest {
    private val signal = RemoSignal("us", 38, listOf(9000, 4500, 560, 560))

    @Test
    fun roundTripPreservesNamesAndPulseData() {
        val items = listOf(SavedRemoSignal("first", "照明「入」\n予備", signal))

        assertEquals(items, RemoSignalStorageJson.decode(RemoSignalStorageJson.encode(items)))
    }

    @Test
    fun multipleSignalsWithTheSameNameRemainDistinctAndOrdered() {
        val items = listOf(
            SavedRemoSignal("first", "電源", signal),
            SavedRemoSignal("second", "電源", RemoSignal("us", 40, listOf(100, 200))),
        )

        assertEquals(items, RemoSignalStorageJson.decode(RemoSignalStorageJson.encode(items)))
    }

    @Test
    fun emptyListRoundTrips() {
        assertEquals(emptyList<SavedRemoSignal>(), RemoSignalStorageJson.decode(RemoSignalStorageJson.encode(emptyList())))
    }

    @Test
    fun unsupportedVersionIsRejected() {
        val document = document().put("version", 2).toString()

        assertThrows(IOException::class.java) { RemoSignalStorageJson.decode(document) }
    }

    @Test
    fun malformedDocumentIsRejectedRatherThanTreatedAsEmpty() {
        listOf("", "{", "[]", "{}", "{\"version\":1}").forEach { invalid ->
            assertThrows(IOException::class.java) { RemoSignalStorageJson.decode(invalid) }
        }
    }

    @Test
    fun oneCorruptEntryRejectsTheWholeDocument() {
        val document = document()
        document.getJSONArray("signals").put(
            JSONObject().put("id", "broken").put("name", "壊れた信号")
                .put("signal", JSONObject().put("format", "us").put("freq", 38).put("data", JSONArray())),
        )

        assertThrows(IOException::class.java) { RemoSignalStorageJson.decode(document.toString()) }
    }

    @Test
    fun numericNameIsRejectedRatherThanCoercedToString() {
        val document = document()
        document.getJSONArray("signals").getJSONObject(0).put("name", 123)

        assertThrows(IOException::class.java) { RemoSignalStorageJson.decode(document.toString()) }
    }

    @Test
    fun duplicateIdsAreRejectedOnReadAndWrite() {
        val repeated = listOf(
            SavedRemoSignal("same-id", "入", signal),
            SavedRemoSignal("same-id", "切", signal),
        )
        assertThrows(IOException::class.java) { RemoSignalStorageJson.encode(repeated) }

        val document = document()
        val signals = document.getJSONArray("signals")
        signals.put(JSONObject(signals.getJSONObject(0).toString()))
        assertThrows(IOException::class.java) { RemoSignalStorageJson.decode(document.toString()) }
    }

    private fun document(): JSONObject = JSONObject(
        RemoSignalStorageJson.encode(listOf(SavedRemoSignal("first", "電源", signal))),
    )
}
