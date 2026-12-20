package io.github.ninbyo02.lami.infrared

import android.content.SharedPreferences
import io.github.ninbyo02.remotest.RemoSignal
import io.github.ninbyo02.remotest.SavedRemoSignal
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class InfraredRemoteStoreTest {
    // A deliberately unrecognized waveform must survive without any protocol conversion.
    private val signal = RemoSignal("us", 39, listOf(123, 0, 65535, 717, 1))
    private val action = IrRemoteAction("action-1", "音量「上」\n予備", signal)
    private val device = IrRemoteDevice("device-1", "居間の機器", "オーディオ", listOf(action))

    @Test
    fun roundTripPreservesDeviceOrderActionOrderModesAndRawWaveforms() {
        val devices = listOf(
            device.copy(actions = listOf(action, action.copy(id = "action-2", playbackMode = IrPlaybackMode.ORIGINAL))),
            IrRemoteDevice("device-2", "扇風機", "その他"),
        )
        assertEquals(devices, InfraredRemoteJson.decode(InfraredRemoteJson.encode(devices)))
        assertEquals(emptyList<IrRemoteDevice>(), InfraredRemoteJson.decode(InfraredRemoteJson.encode(emptyList())))
    }

    @Test
    fun versionOneDocumentsWithoutFrequencyOverrideStillLoadAndExplicitNullIsAccepted() {
        val json = document()
        val encodedAction = json.getJSONArray("devices").getJSONObject(0).getJSONArray("actions").getJSONObject(0)
        assertFalse(encodedAction.has("transmitFrequencyKhz"))
        assertNull(InfraredRemoteJson.decode(json.toString()).single().actions.single().transmitFrequencyKhz)
        encodedAction.put("transmitFrequencyKhz", JSONObject.NULL)
        assertNull(InfraredRemoteJson.decode(json.toString()).single().actions.single().transmitFrequencyKhz)
        assertEquals(listOf(device), InfraredRemoteJson.decode(json.toString()))
    }

    @Test
    fun explicitTransmissionFrequencyRoundTripsWithoutChangingTheOriginalCapture() {
        val originalJson = signal.toJson()
        val adjusted = device.copy(actions = listOf(action.copy(transmitFrequencyKhz = 40)))
        val encoded = InfraredRemoteJson.encode(listOf(adjusted))
        val restored = InfraredRemoteJson.decode(encoded).single().actions.single()
        assertEquals(40, restored.transmitFrequencyKhz)
        assertEquals(39, restored.signal.frequencyKhz)
        assertEquals(signal.data, restored.signal.data)
        assertEquals(originalJson, restored.signal.toJson())
        assertEquals(originalJson, signal.toJson())
        assertEquals(listOf(adjusted), InfraredRemoteJson.decode(encoded))
    }

    @Test
    fun versionOneDocumentsWithoutSignalSourceStillLoadAndExplicitNullIsAccepted() {
        val json = document()
        val encodedAction = json.getJSONArray("devices").getJSONObject(0).getJSONArray("actions").getJSONObject(0)
        assertEquals(1, json.getInt("version"))
        assertFalse(encodedAction.has("signalSource"))
        assertEquals(IrSignalSource.LEARNED, InfraredRemoteJson.decode(json.toString()).single().actions.single().signalSource)
        encodedAction.put("signalSource", JSONObject.NULL)
        assertEquals(listOf(device), InfraredRemoteJson.decode(json.toString()))
        encodedAction.put("signalSource", IrSignalSource.LEARNED.name)
        val restored = InfraredRemoteJson.decode(json.toString())
        assertEquals(listOf(device), restored)
        assertEquals(InfraredRemoteJson.encode(listOf(device)), InfraredRemoteJson.encode(restored))
    }

    @Test
    fun generatedAndLearnedActionsRoundTripTogetherWithoutChangingStoredWaveforms() {
        val generated = listOf(36, 38).map { carrier ->
            IrRemoteAction(
                id = "generated-$carrier",
                name = "全灯 $carrier kHz",
                signal = RemoSignal("us", carrier, listOf(3400, 1750, 450, 450, 450)),
                playbackMode = IrPlaybackMode.ORIGINAL,
                signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE,
            )
        }
        val originalJson = signal.toJson()
        val devices = listOf(device.copy(actions = listOf(action) + generated))
        val encoded = InfraredRemoteJson.encode(devices)
        val json = JSONObject(encoded)
        assertEquals(1, json.getInt("version"))
        val encodedActions = json.getJSONArray("devices").getJSONObject(0).getJSONArray("actions")
        assertFalse(encodedActions.getJSONObject(0).has("signalSource"))
        for (index in 1..2) {
            val encodedAction = encodedActions.getJSONObject(index)
            assertTrue(encodedAction.has("signal"))
            assertEquals(IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE.name, encodedAction.getString("signalSource"))
            assertEquals(generated[index - 1].signal.freq, encodedAction.getJSONObject("signal").getInt("freq"))
            assertEquals(IrPlaybackMode.ORIGINAL.name, encodedAction.getString("playbackMode"))
        }
        assertEquals(devices, InfraredRemoteJson.decode(encoded))
        assertEquals(originalJson, InfraredRemoteJson.decode(encoded).single().actions.first().signal.toJson())
        assertEquals(originalJson, signal.toJson())
        assertEquals(listOf(action), device.actions)
    }

    @Test
    fun sonyCompatibleKeysRoundTripAlongsideUnchangedLearnedAndLightingData() {
        val original = listOf(device, IrRemoteDevice("lighting", "照明", "照明", listOf(
            IrRemoteAction("lighting-full", "全灯", panasonicLightingFullOnSignal(1, 38),
                signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE),
        )))
        val television = IrRemoteDevice("tv", "テレビ", "テレビ", appendSonyTvActions(emptyList()).actions)
        val document = InfraredRemoteJson.encode(original + television)
        val restored = InfraredRemoteJson.decode(document)
        assertEquals(original, restored.take(2))
        assertEquals(television, restored.last())
        assertEquals(56, restored.last().actions.size)
        assertTrue(restored.last().actions.all { it.signalSource == IrSignalSource.SONY_TV_COMPATIBLE })
    }

    @Test
    fun invalidSignalSourceTypesAndUnknownValuesRejectTheWholeDocument() {
        listOf<Any>("", "learned", "UNKNOWN", 1, 36.5, true, JSONObject()).forEach { value ->
            val json = document()
            json.getJSONArray("devices").getJSONObject(0).getJSONArray("actions").getJSONObject(0)
                .put("signalSource", value)
            assertThrows(IOException::class.java) { InfraredRemoteJson.decode(json.toString()) }
        }
    }

    @Test
    fun invalidTransmissionFrequencyTypesAndRangesRejectTheWholeDocument() {
        listOf<Any>("40", 40.5, true, 29, 81, Long.MAX_VALUE).forEach { value ->
            val json = document()
            json.getJSONArray("devices").getJSONObject(0).getJSONArray("actions").getJSONObject(0)
                .put("transmitFrequencyKhz", value)
            assertThrows(IOException::class.java) { InfraredRemoteJson.decode(json.toString()) }
        }
        listOf(29, 81).forEach { frequency ->
            assertThrows(IOException::class.java) {
                InfraredRemoteJson.encode(listOf(device.copy(actions = listOf(action.copy(transmitFrequencyKhz = frequency)))))
            }
        }
    }

    @Test
    fun malformedOrUnsupportedDocumentsNeverBecomeAnEmptyList() {
        listOf("", "{", "[]", "{}", "{\"version\":2,\"devices\":[]}", "{\"version\":1,\"devices\":[]}{}")
            .forEach { json -> assertThrows(IOException::class.java) { InfraredRemoteJson.decode(json) } }
    }

    @Test
    fun oneCorruptActionRejectsEveryDevice() {
        val json = document()
        val actions = json.getJSONArray("devices").getJSONObject(0).getJSONArray("actions")
        actions.put(JSONObject(actions.getJSONObject(0).toString()).put("id", "broken").put("playbackMode", "UNKNOWN"))
        assertThrows(IOException::class.java) { InfraredRemoteJson.decode(json.toString()) }
    }

    @Test
    fun requiredStringsAreNotCoercedAndBlankFieldsAreRejected() {
        listOf("id", "name", "category").forEach { key ->
            val document = document()
            document.getJSONArray("devices").getJSONObject(0).put(key, 123)
            assertThrows(IOException::class.java) { InfraredRemoteJson.decode(document.toString()) }
        }
        listOf(
            device.copy(id = " "), device.copy(name = "\n"), device.copy(category = ""),
            device.copy(actions = listOf(action.copy(id = ""))),
            device.copy(actions = listOf(action.copy(name = "\t"))),
        ).forEach { invalid ->
            assertThrows(IOException::class.java) { InfraredRemoteJson.encode(listOf(invalid)) }
        }
    }

    @Test
    fun duplicateDeviceIdsAndGlobalActionIdsAreRejectedOnReadAndWrite() {
        val duplicateDevices = listOf(device, device.copy(actions = emptyList()))
        val duplicateActions = listOf(device, device.copy(id = "device-2"))
        listOf(duplicateDevices, duplicateActions).forEach { invalid ->
            assertThrows(IOException::class.java) { InfraredRemoteJson.encode(invalid) }
        }
        val json = document()
        val devices = json.getJSONArray("devices")
        devices.put(JSONObject(devices.getJSONObject(0).toString()).put("id", "device-2"))
        assertThrows(IOException::class.java) { InfraredRemoteJson.decode(json.toString()) }
    }

    @Test
    fun importLimitCountsUtf8Bytes() {
        val tooLarge = "{\"version\":1,\"devices\":[],\"comment\":\"" + "あ".repeat(InfraredRemoteJson.MAX_JSON_BYTES / 3) + "\"}"
        assertThrows(IOException::class.java) { InfraredRemoteJson.decode(tooLarge) }
        assertThrows(IOException::class.java) {
            InfraredRemoteJson.encode(listOf(device.copy(name = "x".repeat(InfraredRemoteJson.MAX_JSON_BYTES))))
        }
    }

    @Test
    fun legacyImportIsIdempotentPreservesOriginalIdsAndDoesNotInferTv() {
        val legacy = listOf(SavedRemoSignal("legacy-up", "音量アップ", signal))
        val result = importLegacySignals(listOf(device), legacy)
        assertEquals(device, result.first())
        val imported = result.last()
        assertEquals("未分類", imported.name)
        assertEquals("その他", imported.category)
        assertEquals("legacy-up", imported.actions.single().id)
        assertEquals(signal, imported.actions.single().signal)
        assertEquals(IrPlaybackMode.SHORT_PRESS, imported.actions.single().playbackMode)
        assertSame(result, importLegacySignals(result, legacy))
    }

    @Test
    fun legacyImportSkipsExistingActionsAndAvoidsDeviceIdCollisions() {
        val existing = device.copy(id = "legacy-remo-signals")
        val legacy = listOf(
            SavedRemoSignal(action.id, "上書きしない", RemoSignal("us", 38, listOf(99))),
            SavedRemoSignal("new-action", "電源", signal),
        )
        val result = importLegacySignals(listOf(existing), legacy)
        assertEquals(existing, result.first())
        assertEquals("legacy-remo-signals-2", result.last().id)
        assertEquals(listOf("new-action"), result.last().actions.map { it.id })
        assertSame(result, importLegacySignals(result, legacy))
        assertFalse(result.last().id == existing.id)
    }

    @Test
    fun corruptLegacyInputFailsWithoutPartialImport() {
        val legacy = listOf(SavedRemoSignal("same", "入", signal), SavedRemoSignal("same", "切", signal))
        assertThrows(IOException::class.java) { importLegacySignals(listOf(device), legacy) }
        assertEquals(listOf(action), device.actions)
    }

    @Test
    fun corruptPreferencesAreRetainedWhenLoadOrSaveFails() {
        val prefs = FakePreferences("broken JSON")
        val store = InfraredRemoteStore(prefs.preferences)
        assertThrows(IOException::class.java) { store.load() }
        assertThrows(IOException::class.java) { store.save(emptyList(), expected = emptyList()) }
        assertEquals("broken JSON", prefs.stored)
        assertEquals(0, prefs.commits)
    }

    @Test
    fun validSaveCommitsCompleteDocumentAndReportsCommitFailure() {
        val prefs = FakePreferences(null)
        val store = InfraredRemoteStore(prefs.preferences)
        assertEquals(emptyList<IrRemoteDevice>(), store.load())
        store.save(listOf(device), expected = emptyList())
        assertEquals(listOf(device), store.load())
        prefs.commitSucceeds = false
        assertThrows(IOException::class.java) { store.save(emptyList(), expected = listOf(device)) }
        assertEquals(listOf(device), store.load())
    }

    @Test
    fun concurrentEditsFromDifferentStoreInstancesRejectTheStaleEditAndAllowRetry() {
        val other = IrRemoteDevice("device-2", "別の機器", "その他")
        val initial = listOf(device, other)
        val prefs = FakePreferences(InfraredRemoteJson.encode(initial))
        val firstStore = InfraredRemoteStore(prefs.preferences)
        val secondStore = InfraredRemoteStore(prefs.preferences)
        val firstSnapshot = firstStore.load()
        val secondSnapshot = secondStore.load()
        val firstEdit = device.copy(name = "編集した機器")
        val secondEdit = other.copy(name = "編集した別の機器")
        val firstAtCommit = CountDownLatch(1)
        val releaseCommit = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        prefs.beforeCommit = {
            if (firstAtCommit.count != 0L) {
                firstAtCommit.countDown()
                check(releaseCommit.await(5, TimeUnit.SECONDS))
            }
        }
        val workers = Executors.newFixedThreadPool(2)
        try {
            val first = workers.submit { firstStore.save(listOf(firstEdit, other), expected = firstSnapshot) }
            assertTrue(firstAtCommit.await(5, TimeUnit.SECONDS))
            val second = workers.submit<Throwable?> {
                secondStarted.countDown()
                runCatching { secondStore.save(listOf(device, secondEdit), expected = secondSnapshot) }.exceptionOrNull()
            }
            assertTrue(secondStarted.await(5, TimeUnit.SECONDS))
            assertThrows(TimeoutException::class.java) { second.get(250, TimeUnit.MILLISECONDS) }
            releaseCommit.countDown()
            first.get(5, TimeUnit.SECONDS)
            val conflict = second.get(5, TimeUnit.SECONDS) as? InfraredRemoteStore.ConflictException
            assertEquals(listOf(firstEdit, other), conflict?.currentDevices)
            assertEquals(listOf(firstEdit, other), secondStore.load())
            assertEquals(1, prefs.commits)

            val latest = secondStore.load()
            secondStore.save(latest.map { if (it.id == secondEdit.id) secondEdit else it }, expected = latest)
            assertEquals(listOf(firstEdit, secondEdit), firstStore.load())
        } finally {
            releaseCommit.countDown()
            workers.shutdownNow()
        }
    }

    @Test
    fun legacyImportRequiresAnAbsentKeyEvenIfTheCurrentListIsEmpty() {
        val prefs = FakePreferences(null)
        val store = InfraredRemoteStore(prefs.preferences)
        store.save(emptyList(), expected = emptyList())
        val before = prefs.stored
        assertThrows(InfraredRemoteStore.ConflictException::class.java) {
            store.save(listOf(device), expected = null)
        }
        assertEquals(before, prefs.stored)
        assertEquals(emptyList<IrRemoteDevice>(), store.load())
        assertEquals(1, prefs.commits)

        val missing = FakePreferences(null)
        val newStore = InfraredRemoteStore(missing.preferences)
        newStore.save(listOf(device), expected = null)
        assertEquals(listOf(device), newStore.load())
    }

    @Test
    fun companionPreferenceIsAddedAtomicallyWithoutRewritingAnUnchangedDocument() {
        val initialRaw = document().toString(2)
        val prefs = FakePreferences(initialRaw)
        val store = InfraredRemoteStore(prefs.preferences)
        val hintKey = "tv_text_host_hint_${device.id}"
        val expected = store.load()
        store.save(expected, expected = expected, newPreferenceStrings = mapOf(hintKey to "http://tv.local"))
        assertEquals(initialRaw, prefs.stored)
        assertEquals("http://tv.local", prefs.preferences.getString(hintKey, null))
        assertEquals(1, prefs.commits)

        assertThrows(InfraredRemoteStore.ConflictException::class.java) {
            store.save(listOf(device.copy(name = "変更")), expected = expected,
                newPreferenceStrings = mapOf(hintKey to "http://other.local"))
        }
        assertEquals(initialRaw, prefs.stored)
        assertEquals("http://tv.local", prefs.preferences.getString(hintKey, null))
        assertEquals(1, prefs.commits)
    }

    @Test
    fun commitFailureAfterUpdatingMemoryRestoresTheExactDocumentAndNewCompanionKeys() {
        val original = document().toString(2)
        val prefs = FakePreferences(original)
        val store = InfraredRemoteStore(prefs.preferences)
        val expected = store.load()
        val updated = listOf(device.copy(name = "変更"))
        val hintKey = "tv_text_host_hint_${device.id}"
        val newStrings = mapOf(hintKey to "http://tv.local")
        prefs.failNextCommitAfterMemoryWrite = true
        assertThrows(IOException::class.java) { store.save(updated, expected = expected, newPreferenceStrings = newStrings) }
        assertEquals(original, prefs.stored)
        assertNull(prefs.preferences.getString(hintKey, null))
        assertEquals(expected, store.load())

        store.save(updated, expected = expected, newPreferenceStrings = newStrings)
        assertEquals(updated, store.load())
        assertEquals("http://tv.local", prefs.preferences.getString(hintKey, null))
    }

    private fun document() = JSONObject(InfraredRemoteJson.encode(listOf(device)))

    private class FakePreferences(initial: String?) {
        private val values = mutableMapOf<String, String>().apply {
            if (initial != null) put(InfraredRemoteStore.STORAGE_KEY, initial)
        }
        val stored: String? get() = synchronized(values) { values[InfraredRemoteStore.STORAGE_KEY] }
        var commits = 0
        var commitSucceeds = true
        var failNextCommitAfterMemoryWrite = false
        var beforeCommit: (() -> Unit)? = null
        val preferences: SharedPreferences = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java),
        ) { _, method, arguments ->
            when (method.name) {
                "getString" -> synchronized(values) { values[arguments!![0] as String] ?: arguments[1] }
                "contains" -> synchronized(values) { values.containsKey(arguments!![0] as String) }
                "edit" -> editor()
                else -> error("Unexpected preferences call: ${method.name}")
            }
        } as SharedPreferences

        private fun editor(): SharedPreferences.Editor {
            val pending = mutableMapOf<String, String?>()
            lateinit var editor: SharedPreferences.Editor
            editor = Proxy.newProxyInstance(
                SharedPreferences.Editor::class.java.classLoader, arrayOf(SharedPreferences.Editor::class.java),
            ) { _, method, arguments ->
                when (method.name) {
                    "putString" -> {
                        pending[arguments!![0] as String] = arguments[1] as String?
                        editor
                    }
                    "remove" -> {
                        pending[arguments!![0] as String] = null
                        editor
                    }
                    "commit" -> {
                        beforeCommit?.invoke()
                        synchronized(values) {
                            commits++
                            val failedAfterWrite = failNextCommitAfterMemoryWrite
                            failNextCommitAfterMemoryWrite = false
                            if (commitSucceeds || failedAfterWrite) {
                                pending.forEach { (key, value) ->
                                    if (value == null) values.remove(key) else values[key] = value
                                }
                            }
                            commitSucceeds && !failedAfterWrite
                        }
                    }
                    else -> error("Unexpected preferences editor call: ${method.name}")
                }
            } as SharedPreferences.Editor
            return editor
        }
    }
}
