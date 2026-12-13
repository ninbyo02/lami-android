package io.github.ninbyo02.lami.infrared

import android.content.SharedPreferences
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Proxy

class InfraredTransmitSettingsTest {
    @Test fun aSourceChangeCannotOverwriteAnUpdatedRemoDestination() {
        val store = InfraredTransmitSettingsStore(Preferences().value)
        val original = InfraredTransmitSettings(InfraredTransmitSource.NATURE_REMO, "http://192.168.1.30")
        store.save(original)
        val showing = store.load()
        val updated = original.copy(remoHost = "http://192.168.1.31")
        store.save(updated)
        assertThrows(IOException::class.java) {
            store.save(showing.copy(source = InfraredTransmitSource.PHONE), expected = showing)
        }
        assertEquals(updated, store.load())
        store.save(updated.copy(source = InfraredTransmitSource.PHONE), expected = updated)
        assertEquals(updated.remoHost, store.load().remoHost)
        assertEquals(InfraredTransmitSource.PHONE, store.load().source)
    }

    @Test fun absentSettingsAndLegacyHostReadsNeverWriteOrModifyOtherRecords() {
        val fake = Preferences()
        val store = InfraredTransmitSettingsStore(fake.value)
        assertEquals(InfraredTransmitSettings(), store.load())
        assertEquals(0, fake.commits)
        fake.entries["unrelated"] = "keep"
        val raw = """{"version":1,"source":"NATURE_REMO","remoHost":"192.168.1.30:80"}"""
        fake.entries[InfraredTransmitSettingsStore.STORAGE_KEY] = raw
        assertEquals(InfraredTransmitSettings(InfraredTransmitSource.NATURE_REMO, "http://192.168.1.30:80"), store.load())
        assertEquals(raw, fake.entries[InfraredTransmitSettingsStore.STORAGE_KEY])
        assertEquals(0, fake.commits)
        store.save(store.load())
        assertEquals("keep", fake.entries["unrelated"])
        assertEquals("http://192.168.1.30:80", JSONObject(fake.entries[InfraredTransmitSettingsStore.STORAGE_KEY] as String).getString("remoHost"))
        val writes = fake.commits
        store.save(store.load())
        assertEquals(writes, fake.commits)
    }

    @Test fun savedOutputAndHostRoundTripWhileAnUnconfiguredRemoRemainsExplicit() {
        val fake = Preferences()
        val store = InfraredTransmitSettingsStore(fake.value)
        store.save(InfraredTransmitSettings(InfraredTransmitSource.NATURE_REMO, " １９２．１６８．１．３：８０ "))
        val saved = store.load()
        assertEquals("http://192.168.1.3:80/messages", infraredTransmitSnapshot(saved).remoEndpoint)
        store.save(saved.copy(source = InfraredTransmitSource.PHONE))
        assertEquals(saved.remoHost, store.load().remoHost)
        assertEquals(InfraredTransmitSnapshot(), infraredTransmitSnapshot(store.load()))
        store.save(InfraredTransmitSettings(InfraredTransmitSource.NATURE_REMO))
        val empty = infraredTransmitSnapshot(store.load())
        assertEquals(InfraredTransmitSource.NATURE_REMO, empty.source)
        assertNull(empty.remoEndpoint)
        assertFalse(infraredTransmitCapabilities(empty, PhoneIrCapabilities(true, listOf(30_000..80_000))).hasEmitter)
    }

    @Test fun corruptTypesSchemasDuplicatesAndInvalidEndpointsAreFailClosedAndNotReplaced() {
        val fake = Preferences()
        val store = InfraredTransmitSettingsStore(fake.value)
        val base = """{"version":1,"source":"PHONE","remoHost":""}"""
        val invalid = listOf<Any>(
            3, "broken", base + "{}", base.replace("1", "1.0"),
            base.replace("PHONE", "UNKNOWN"), base.replace("\"remoHost\":\"\"", "\"remoHost\":null"),
            base.replace("\"source\":", "\"source\":\"PHONE\",\"sour\\u0063e\":"),
            base.replace("\"version\"", "version"), base.replace('"', '\''),
            JSONObject(base).put("extra", 1).toString(),
            JSONObject(base).put("remoHost", "https://example.test").toString(),
            JSONObject(base).put("remoHost", "http://user:password@example.test").toString(),
            JSONObject(base).put("remoHost", "x".repeat(4096)).toString(),
        )
        invalid.forEach { raw ->
            fake.entries[InfraredTransmitSettingsStore.STORAGE_KEY] = raw
            assertThrows("$raw", IOException::class.java) { store.load() }
            assertThrows(IOException::class.java) { store.save(InfraredTransmitSettings()) }
            assertEquals(raw, fake.entries[InfraredTransmitSettingsStore.STORAGE_KEY])
        }
        assertEquals(0, fake.commits)
    }

    @Test fun failedSaveRestoresBothExistingAndAbsentValuesAndFreshnessConflictsDoNotOverwrite() {
        val fake = Preferences()
        val store = InfraredTransmitSettingsStore(fake.value)
        fake.failCommit = true
        assertThrows(IOException::class.java) { store.save(InfraredTransmitSettings()) }
        assertFalse(fake.entries.containsKey(InfraredTransmitSettingsStore.STORAGE_KEY))
        store.save(InfraredTransmitSettings())
        val original = fake.entries.toMap()
        fake.failCommit = true
        assertThrows(IOException::class.java) { store.save(InfraredTransmitSettings(InfraredTransmitSource.NATURE_REMO, "192.168.1.4")) }
        assertEquals(original, fake.entries)
        val concurrent = """{"version":1,"source":"NATURE_REMO","remoHost":"http://192.168.1.5"}"""
        fake.replaceOnRead = fake.reads + 2 to concurrent
        val writes = fake.commits
        assertThrows(IOException::class.java) { store.save(InfraredTransmitSettings(InfraredTransmitSource.NATURE_REMO, "192.168.1.6")) }
        assertEquals(concurrent, fake.entries[InfraredTransmitSettingsStore.STORAGE_KEY])
        assertEquals(writes, fake.commits)
    }

    private class Preferences {
        val entries = mutableMapOf<String, Any>()
        var commits = 0
        var reads = 0
        var failCommit = false
        var replaceOnRead: Pair<Int, String>? = null
        val value = Proxy.newProxyInstance(SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getString" -> {
                    reads++
                    replaceOnRead?.takeIf { it.first == reads }?.let {
                        entries[InfraredTransmitSettingsStore.STORAGE_KEY] = it.second; replaceOnRead = null
                    }
                    val stored = entries[args!![0] as String]
                    if (stored != null && stored !is String) throw ClassCastException()
                    stored ?: args[1]
                }
                "edit" -> editor()
                else -> throw UnsupportedOperationException(method.name)
            }
        } as SharedPreferences
        private fun editor(): SharedPreferences.Editor {
            val changes = mutableMapOf<String, String?>()
            lateinit var proxy: SharedPreferences.Editor
            proxy = Proxy.newProxyInstance(SharedPreferences.Editor::class.java.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { _, method, args ->
                when (method.name) {
                    "putString" -> { changes[args!![0] as String] = args[1] as String?; proxy }
                    "remove" -> { changes[args!![0] as String] = null; proxy }
                    "commit" -> {
                        commits++
                        changes.forEach { (key, value) -> if (value == null) entries.remove(key) else entries[key] = value }
                        val success = !failCommit; failCommit = false; success
                    }
                    else -> throw UnsupportedOperationException(method.name)
                }
            } as SharedPreferences.Editor
            return proxy
        }
    }
}
