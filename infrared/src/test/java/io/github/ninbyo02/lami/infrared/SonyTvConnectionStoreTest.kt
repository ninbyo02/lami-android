package io.github.ninbyo02.lami.infrared

import android.content.SharedPreferences
import java.io.IOException
import java.lang.reflect.Proxy
import javax.crypto.KeyGenerator
import org.junit.Assert.*
import org.junit.Test

class SonyTvConnectionStoreTest {
    @Test
    fun encryptedPerDeviceConnectionsRoundTripAndNeverEnterTheRemoteExport() {
        val prefs = MemoryPreferences()
        val store = SonyTvConnectionStore(prefs.value, cipher())
        val first = SonyTvConnection("tv.local:80", "first-private-key")
        val second = SonyTvConnection("192.168.1.5", "second-private-key")
        store.save("tv-one", first)
        store.save("tv-two", second)
        assertEquals(first.copy(host = "http://tv.local:80"), store.get("tv-one"))
        assertEquals(second.copy(host = "http://192.168.1.5"), store.get("tv-two"))
        assertNull(store.get("not-registered"))
        assertEquals(2, prefs.stored.size)
        prefs.stored.values.forEach { encrypted ->
            assertFalse(encrypted.contains("private-key"))
            assertFalse(encrypted.contains("tv.local"))
        }
        val export = InfraredRemoteJson.encode(listOf(IrRemoteDevice("tv-one", "TV", "テレビ")))
        assertFalse(export.contains("first-private-key"))
        assertFalse(export.contains("preSharedKey"))
        assertFalse(export.contains("tv.local"))
        store.remove("tv-one")
        assertNull(store.get("tv-one"))
        assertEquals(second.copy(host = "http://192.168.1.5"), store.get("tv-two"))
    }

    @Test
    fun eachSaveUsesANewIvAndTheDeviceIdIsAuthenticated() {
        val prefs = MemoryPreferences()
        val crypto = cipher()
        val store = SonyTvConnectionStore(prefs.value, crypto)
        val value = SonyTvConnection("tv.local", "private-key")
        store.save("tv", value)
        val first = prefs.stored.values.single()
        store.save("tv", value)
        val second = prefs.stored.values.single()
        assertNotEquals(first, second)
        assertEquals(crypto.decrypt(first, "tv"), crypto.decrypt(second, "tv"))
        assertThrows(Exception::class.java) { crypto.decrypt(second, "another-tv") }
        val changed = second.substringBeforeLast(':') + ":" +
            second.substringAfterLast(':').replaceRange(0, 1, if (second.substringAfterLast(':')[0] == 'A') "B" else "A")
        assertThrows(Exception::class.java) { crypto.decrypt(changed, "tv") }
    }

    @Test
    fun corruptOrRestoredWithoutItsKeystoreKeyNeverFallsBackToPlainText() {
        val prefs = MemoryPreferences()
        val store = SonyTvConnectionStore(prefs.value, cipher())
        store.save("tv", SonyTvConnection("tv.local", "private-key"))
        val saved = prefs.stored.toMap()
        val restoredWithWrongKey = SonyTvConnectionStore(prefs.value, cipher())
        val error = assertThrows(IOException::class.java) { restoredWithWrongKey.get("tv") }
        assertFalse(error.toString().contains("private-key"))
        assertNull(error.cause)
        assertEquals(saved, prefs.stored)
        val key = prefs.stored.keys.single()
        prefs.stored[key] = """{"host":"tv.local","preSharedKey":"private-key"}"""
        assertThrows(IOException::class.java) { store.get("tv") }
        assertEquals(1, prefs.stored.size)
    }

    @Test
    fun encryptionAndCommitFailuresAreExplicitAndDoNotChangeOtherDevices() {
        val prefs = MemoryPreferences()
        val working = SonyTvConnectionStore(prefs.value, cipher())
        working.save("other", SonyTvConnection("other.local", "existing-secret"))
        val baseline = prefs.stored.toMap()
        val failing = SonyTvConnectionStore(prefs.value, object : SonyTvCredentialCipher {
            override fun encrypt(plain: String, deviceId: String): String = error("must not echo $plain")
            override fun decrypt(encrypted: String, deviceId: String): String = error("unavailable")
        })
        val failure = assertThrows(IOException::class.java) {
            failing.save("new", SonyTvConnection("new.local", "new-secret"))
        }
        assertFalse(failure.toString().contains("new-secret"))
        assertEquals(baseline, prefs.stored)
        prefs.commitSucceeds = false
        assertThrows(IOException::class.java) { working.save("new", SonyTvConnection("new.local", "new-secret")) }
        assertThrows(IOException::class.java) { working.remove("other") }
        assertEquals(baseline, prefs.stored)
    }

    private fun cipher(): SonyTvCredentialCipher {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        return AesGcmSonyTvCredentialCipher { key }
    }

    private class MemoryPreferences {
        val stored = mutableMapOf<String, String>()
        var commitSucceeds = true
        val value: SharedPreferences = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "getString" -> stored[args!![0] as String] ?: args[1]
                "edit" -> editor()
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args!![0]
                "toString" -> "MemoryPreferences"
                else -> error("Unexpected preferences method ${method.name}")
            }
        } as SharedPreferences

        private fun editor(): SharedPreferences.Editor {
            val updated = stored.toMutableMap()
            lateinit var editor: SharedPreferences.Editor
            editor = Proxy.newProxyInstance(
                SharedPreferences.Editor::class.java.classLoader, arrayOf(SharedPreferences.Editor::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "putString" -> { updated[args!![0] as String] = args[1] as String; editor }
                    "remove" -> { updated.remove(args!![0] as String); editor }
                    "commit" -> {
                        if (commitSucceeds) { stored.clear(); stored.putAll(updated) }
                        commitSucceeds
                    }
                    else -> error("Unexpected editor method ${method.name}")
                }
            } as SharedPreferences.Editor
            return editor
        }
    }
}
