package io.github.ninbyo02.lami.infrared.atv

import android.content.SharedPreferences
import java.io.IOException
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

class AtvConnectionStoreTest {
    private val pin = "a".repeat(64)

    @Test
    fun normalizesOnlyBareAddressesAndRejectsUrlsPortsAndMalformedIp() {
        assertEquals("tv.example", normalizeAtvHost(" TV.EXAMPLE. "))
        assertEquals("192.168.52.39", normalizeAtvHost("192.168.52.39"))
        assertEquals("2001:db8::1", normalizeAtvHost("[2001:DB8::1]"))
        assertEquals("::1", normalizeAtvHost("::1"))
        for (invalid in listOf("", "http://tv", "https://tv", "tv:6466", "tv/path", "a@tv", "tv?key=1",
                "tv#part", "tv\\other", "tv\nother", "192.168.1.256", "192.168.1", "[bad::ip]", "::1%eth0")) {
            assertThrows(IllegalArgumentException::class.java) { normalizeAtvHost(invalid) }
        }
        for (invalidPin in listOf("", "a".repeat(63), "A".repeat(64), "g".repeat(64))) {
            assertThrows(IllegalArgumentException::class.java) { AtvConnection("tv.example", invalidPin) }
        }
    }

    @Test
    fun savesCanonicalDeviceSpecificMetadataAndRemovesOnlyTheRequestedTv() {
        val memory = MemoryPreferences()
        val store = AtvConnectionStore(memory.preferences)
        assertNull(store.get("one"))
        store.save("one", AtvConnection("TV.EXAMPLE.", pin))
        store.save("two", AtvConnection("192.168.52.39", "b".repeat(64)))
        assertEquals(AtvConnection("tv.example", pin), AtvConnectionStore(memory.preferences).get("one"))
        assertEquals(2, memory.values.size)
        val other = store.get("two")
        store.remove("one")
        assertNull(store.get("one"))
        assertEquals(other, store.get("two"))
        assertEquals(1, memory.values.size)
        assertTrue(memory.values.keys.single().startsWith("atv_"))
        assertTrue(memory.values.values.none { it.toString().contains("privateKey") || it.toString().contains("preSharedKey") })
    }

    @Test
    fun corruptedMetadataIsRejectedWithoutDiscardingOrRegeneratingIt() {
        for (invalid in listOf<Any>(4, "[]", "{bad", "{\"version\":2,\"host\":\"tv\",\"serverCertificateSha256\":\"$pin\"}",
                "{\"version\":1,\"host\":\"http://tv\",\"serverCertificateSha256\":\"$pin\"}")) {
            val memory = MemoryPreferences()
            val store = AtvConnectionStore(memory.preferences)
            store.save("tv", AtvConnection("tv", pin))
            val key = memory.values.keys.single()
            memory.values[key] = invalid
            val before = memory.values.toMap()
            assertThrows(IOException::class.java) { store.get("tv") }
            assertEquals(before, memory.values)
        }
    }

    @Test
    fun storageFailuresAndBlankDeviceIdsCannotBeReportedAsSuccessfulPairing() {
        val memory = MemoryPreferences()
        val store = AtvConnectionStore(memory.preferences)
        memory.allowCommit = false
        assertThrows(IOException::class.java) { store.save("tv", AtvConnection("tv", pin)) }
        assertThrows(IOException::class.java) { store.remove("tv") }
        assertThrows(IllegalArgumentException::class.java) { store.save(" ", AtvConnection("tv", pin)) }
        assertThrows(IllegalArgumentException::class.java) { store.remove("") }
    }

    private class MemoryPreferences {
        val values = mutableMapOf<String, Any>()
        var allowCommit = true
        val preferences = Proxy.newProxyInstance(SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getString" -> if (values.containsKey(args!![0])) values[args[0]] as String else args[1]
                "edit" -> editor()
                else -> error("Unexpected call " + method.name)
            }
        } as SharedPreferences

        private fun editor(): SharedPreferences.Editor {
            val puts = mutableMapOf<String, String>()
            val removals = mutableSetOf<String>()
            lateinit var editor: SharedPreferences.Editor
            editor = Proxy.newProxyInstance(SharedPreferences.Editor::class.java.classLoader,
                arrayOf(SharedPreferences.Editor::class.java)) { _, method, args ->
                when (method.name) {
                    "putString" -> { puts[args!![0] as String] = args[1] as String; editor }
                    "remove" -> { removals += args!![0] as String; editor }
                    "commit" -> {
                        if (allowCommit) { removals.forEach(values::remove); values.putAll(puts) }
                        allowCommit
                    }
                    else -> error("Unexpected editor call " + method.name)
                }
            } as SharedPreferences.Editor
            return editor
        }
    }
}
