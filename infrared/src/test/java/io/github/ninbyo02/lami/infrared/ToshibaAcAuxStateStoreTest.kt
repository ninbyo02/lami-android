package io.github.ninbyo02.lami.infrared

import android.content.SharedPreferences
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Proxy

class ToshibaAcAuxStateStoreTest {
    private val saved = ToshibaAcAuxSavedState(ToshibaAcTimerSelection(30, 660), ToshibaAcDirection.MIDDLE,
        "入0.5時間・切11.0時間を送信")

    @Test fun readsAreReadOnlyAndSelectionsHistoryAndOtherDevicesSurviveReopening() {
        val preferences = FakePreferences()
        val store = ToshibaAcAuxStateStore(preferences.value)
        assertEquals(ToshibaAcAuxSavedState(), store.get("first"))
        assertEquals(0, preferences.commits)
        store.save("first", saved)
        val other = saved.copy(timerSelection = ToshibaAcTimerSelection(1440, null), direction = ToshibaAcDirection.BOTTOM)
        store.save("second", other)
        val raw = preferences.entries.toMap()
        val commits = preferences.commits
        val reopened = ToshibaAcAuxStateStore(preferences.value)
        assertEquals(saved, reopened.get("first"))
        assertEquals(other, reopened.get("second"))
        assertEquals(raw, preferences.entries)
        assertEquals(commits, preferences.commits)
        reopened.save("first", saved)
        assertEquals("同じ値の再表示で保存しました。", commits, preferences.commits)
        val json = JSONObject(preferences.entries["first"] as String)
        assertEquals(1, json.getInt("version"))
        assertEquals(30, json.getJSONObject("timerSelection").get("onMinutes"))
        assertEquals(660, json.getJSONObject("timerSelection").get("offMinutes"))
    }

    @Test fun defaultsRoundTripWithExplicitNullAndClearingSelectionsDoesNotEraseHistory() {
        val preferences = FakePreferences()
        val store = ToshibaAcAuxStateStore(preferences.value)
        store.save("first", saved)
        val cleared = saved.copy(timerSelection = ToshibaAcTimerSelection(), direction = null)
        store.save("first", cleared)
        val json = JSONObject(preferences.entries["first"] as String)
        assertTrue(json.getJSONObject("timerSelection").isNull("onMinutes"))
        assertTrue(json.getJSONObject("timerSelection").isNull("offMinutes"))
        assertTrue(json.isNull("direction"))
        assertEquals(cleared, store.get("first"))
        assertEquals(saved.lastSentLabel, store.get("first").lastSentLabel)
    }

    @Test fun invalidStoredTypesVersionsTimesAndDirectionsCannotBeOverwritten() {
        val preferences = FakePreferences()
        val store = ToshibaAcAuxStateStore(preferences.value)
        store.save("first", saved)
        val raw = preferences.entries["first"] as String
        val invalid = mutableListOf("broken", raw + " trailing", "[1]", raw.replace("\"version\":1", "\"version\":1.0"))
        listOf("version" to 2, "version" to "1", "direction" to "UNKNOWN", "lastSentLabel" to "",
            "lastSentLabel" to true, "extra" to 1).forEach { (field, value) ->
            invalid += JSONObject(raw).put(field, value).toString()
        }
        listOf("onMinutes", "offMinutes").forEach { key ->
            listOf<Any>(0, 15, 630, 1470, "30", 30.5, true).forEach { value ->
                invalid += JSONObject(raw).apply { getJSONObject("timerSelection").put(key, value) }.toString()
            }
            invalid += JSONObject(raw).apply { getJSONObject("timerSelection").remove(key) }.toString()
        }
        invalid.forEach { malformed ->
            preferences.entries["first"] = malformed
            val commits = preferences.commits
            assertThrows(IOException::class.java) { store.get("first") }
            assertThrows(IOException::class.java) { store.save("first", ToshibaAcAuxSavedState()) }
            assertEquals(malformed, preferences.entries["first"])
            assertEquals(commits, preferences.commits)
        }
        preferences.entries["first"] = 23
        assertThrows(IOException::class.java) { store.get("first") }
        assertThrows(IOException::class.java) { store.save("first", saved) }
        assertEquals(23, preferences.entries["first"])
    }

    @Test fun nonStandardJsonAndDuplicateEscapedKeysAreRejectedOnBothRuntimes() {
        val preferences = FakePreferences()
        val store = ToshibaAcAuxStateStore(preferences.value)
        val documents = listOf(
            "{version:1,timerSelection:{onMinutes:null,offMinutes:null},direction:null,lastSentLabel:null}",
            "{'version':1,'timerSelection':{'onMinutes':null,'offMinutes':null},'direction':null,'lastSentLabel':null}",
            "{\"version\":1,\"version\":1,\"timerSelection\":{\"onMinutes\":null,\"offMinutes\":null},\"direction\":null,\"lastSentLabel\":null}",
            "{\"version\":1,\"timerSelection\":{\"onMinutes\":null,\"on\\u004dinutes\":30,\"offMinutes\":null},\"direction\":null,\"lastSentLabel\":null}",
            "{\"version\":1,\"timerSelection\":{\"onMinutes\":030,\"offMinutes\":null},\"direction\":null,\"lastSentLabel\":null}",
        )
        documents.forEach { raw ->
            preferences.entries["first"] = raw
            assertThrows(IOException::class.java) { store.get("first") }
            assertThrows(IOException::class.java) { store.save("first", saved) }
            assertEquals(raw, preferences.entries["first"])
        }
        assertEquals(0, preferences.commits)
    }

    @Test fun invalidLabelsAndDeviceIdsNeverChangeStoredValues() {
        val preferences = FakePreferences()
        val store = ToshibaAcAuxStateStore(preferences.value)
        store.save("first", saved)
        val before = preferences.entries.toMap()
        listOf("", " ", "line\nline", "x".repeat(301)).forEach { label ->
            assertThrows(IllegalArgumentException::class.java) { store.save("first", saved.copy(lastSentLabel = label)) }
        }
        assertThrows(IllegalArgumentException::class.java) { store.save(" ", saved) }
        assertThrows(IllegalArgumentException::class.java) { store.get("") }
        assertThrows(IllegalArgumentException::class.java) { store.remove("") }
        assertEquals(before, preferences.entries)
    }

    @Test fun failedCommitsRestoreExistingAndMissingRecordsEvenAfterMemoryChanged() {
        val preferences = FakePreferences()
        val store = ToshibaAcAuxStateStore(preferences.value)
        store.save("first", saved)
        val before = preferences.entries.toMap()
        preferences.nextCommitSucceeds = false
        assertThrows(IOException::class.java) { store.save("first", saved.copy(direction = ToshibaAcDirection.TOP)) }
        assertEquals(before, preferences.entries)
        preferences.nextCommitSucceeds = false
        assertThrows(IOException::class.java) { store.save("new-device", saved) }
        assertEquals(before, preferences.entries)
        preferences.nextCommitSucceeds = false
        assertThrows(IOException::class.java) { store.remove("first") }
        assertEquals(before, preferences.entries)
    }

    @Test fun freshnessCheckPreservesConcurrentRecordAndExplicitRemovalIsDeviceScoped() {
        val preferences = FakePreferences()
        val store = ToshibaAcAuxStateStore(preferences.value)
        store.save("first", saved)
        store.save("second", saved)
        val updated = JSONObject(preferences.entries["first"] as String).put("direction", "BOTTOM").toString()
        preferences.replaceOnRead = preferences.reads + 2 to ("first" to updated)
        val commits = preferences.commits
        assertThrows(IOException::class.java) { store.save("first", saved.copy(direction = ToshibaAcDirection.TOP)) }
        assertEquals(updated, preferences.entries["first"])
        assertEquals(commits, preferences.commits)
        val second = preferences.entries["second"]
        store.remove("first")
        assertFalse(preferences.entries.containsKey("first"))
        assertEquals(second, preferences.entries["second"])
        assertEquals(saved, store.get("second"))
    }

    private class FakePreferences {
        val entries = mutableMapOf<String, Any>()
        var commits = 0
        var reads = 0
        var nextCommitSucceeds = true
        var replaceOnRead: Pair<Int, Pair<String, String>>? = null
        val value: SharedPreferences = Proxy.newProxyInstance(SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getString" -> {
                    reads++
                    replaceOnRead?.takeIf { it.first == reads }?.let { replacement ->
                        entries[replacement.second.first] = replacement.second.second; replaceOnRead = null
                    }
                    val stored = entries[args!![0] as String]
                    if (stored != null && stored !is String) throw ClassCastException("not a string")
                    stored ?: args[1]
                }
                "edit" -> editor()
                "toString" -> "AuxTestPreferences"
                else -> throw UnsupportedOperationException(method.name)
            }
        } as SharedPreferences

        private fun editor(): SharedPreferences.Editor {
            val changes = mutableMapOf<String, String?>()
            lateinit var editor: SharedPreferences.Editor
            editor = Proxy.newProxyInstance(SharedPreferences.Editor::class.java.classLoader,
                arrayOf(SharedPreferences.Editor::class.java)) { _, method, args ->
                when (method.name) {
                    "putString" -> { changes[args!![0] as String] = args[1] as String?; editor }
                    "remove" -> { changes[args!![0] as String] = null; editor }
                    "commit" -> {
                        commits++
                        changes.forEach { (key, value) -> if (value == null) entries.remove(key) else entries[key] = value }
                        val success = nextCommitSucceeds; nextCommitSucceeds = true; success
                    }
                    else -> throw UnsupportedOperationException(method.name)
                }
            } as SharedPreferences.Editor
            return editor
        }
    }
}
