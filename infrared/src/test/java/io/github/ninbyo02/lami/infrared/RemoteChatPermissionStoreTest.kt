package io.github.ninbyo02.lami.infrared

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteChatPermissionStoreTest {
    @Test fun dailyUsesOneRecordPerRemoteAndRequiresMatchingRegistrationRevision() {
        val files = Files()
        val store = files.open()
        assertNull(store.mode("bedroom", "before"))
        assertTrue(store.set("bedroom", "before", RemoteChatPermissionMode.DAILY))
        assertEquals(RemoteChatPermissionMode.DAILY, files.open().mode("bedroom", "before"))
        assertNull(store.mode("bedroom", "after"))
        assertNull(store.mode("living", "before"))
        assertTrue(store.setIfCurrent("bedroom", "after", null, RemoteChatPermissionMode.DAILY))
        assertEquals(RemoteChatPermissionMode.DAILY, store.mode("bedroom", "after"))
        assertNull(store.mode("bedroom", "before"))
        assertEquals(1, files.records.size)
    }

    @Test fun changingTheRegistrationDoesNotBypassConfirmOrOffOrAllowAnOlderDialogToOverwrite() {
        val store = Files().open()
        for (restrictiveMode in listOf(RemoteChatPermissionMode.CONFIRM, RemoteChatPermissionMode.OFF)) {
            assertTrue(store.set("light", "before", restrictiveMode))
            assertEquals(restrictiveMode, store.mode("light", "after"))
            assertFalse(store.setIfCurrent("light", "before", null, RemoteChatPermissionMode.DAILY))
            assertFalse(store.setIfCurrent("light", "after", RemoteChatPermissionMode.DAILY, RemoteChatPermissionMode.DAILY))
            assertEquals(restrictiveMode, store.mode("light", "before"))
        }
    }

    @Test fun failedAndCorruptStorageDoesNotProduceABroaderPermission() {
        val files = Files()
        val store = files.open()
        assertTrue(store.set("light", "before", RemoteChatPermissionMode.OFF))
        files.failWrite = true
        assertFalse(store.set("light", "before", RemoteChatPermissionMode.DAILY))
        assertEquals(RemoteChatPermissionMode.OFF, store.mode("light", "before"))

        val key = files.records.keys.single()
        files.failWrite = false
        for (invalid in listOf("2\nDAILY\nbefore", "1\nUNKNOWN\nbefore", "1\nDAILY\nbefore\nextra")) {
            files.records[key] = invalid
            assertThrows(IllegalStateException::class.java) { store.mode("light", "before") }
            assertFalse(store.set("light", "before", RemoteChatPermissionMode.DAILY))
            assertEquals(invalid, files.records[key])
        }
    }

    @Test fun dailyEligibilityDependsOnVerifiedCatalogMeaningAndProvenance() {
        val light = IrRemoteDevice("light", "照明", "照明", listOf(
            IrRemoteAction("off", "custom", panasonicLightingSignal(PanasonicLightingOperation.OFF, 1, 38),
                signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE),
            IrRemoteAction("timer", "custom", panasonicLightingSignal(PanasonicLightingOperation.SLEEP_30, 1, 38),
                signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE),
            IrRemoteAction("channel", "custom", panasonicLightingSignal(PanasonicLightingOperation.CHANNEL_CONFIRM, 1, 38),
                signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE),
            IrRemoteAction("light-learned", "全灯", panasonicLightingSignal(PanasonicLightingOperation.FULL_ON, 1, 38)),
        ), RemoteModel.PANASONIC_HK9488.id)
        val acSignal = toshibaAcSignal(ToshibaAcState(power = true))
        val ac = IrRemoteDevice("ac", "寝室", "エアコン", listOf(
            IrRemoteAction("preset", "冷房", acSignal, signalSource = IrSignalSource.TOSHIBA_AC_COMPATIBLE),
            IrRemoteAction("ac-learned", "学習", acSignal),
        ), RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id)
        val tv = IrRemoteDevice("tv", "テレビ", "テレビ", listOf(
            IrRemoteAction("volume-up", "音量を上げる", sonyTvSignal(SonyTvOperation.VOLUME_UP), signalSource = IrSignalSource.SONY_TV_COMPATIBLE),
            IrRemoteAction("power", "電源", sonyTvSignal(SonyTvOperation.POWER), signalSource = IrSignalSource.SONY_TV_COMPATIBLE),
        ), RemoteModel.SONY_RMF_TX400J.id)
        val catalog = RemoteControlApi(RemoteControlPorts(
            loadDevices = { listOf(light, ac, tv) },
            capabilities = { PhoneIrCapabilities(true, listOf(30_000..45_000)) },
            transmit = { error("Catalog does not emit signals") },
            loadAcState = { ToshibaAcSavedState(ToshibaAcState()) },
            saveAcState = { _, _ -> error("Catalog does not save state") },
            loadAcAuxState = { ToshibaAcAuxSavedState() },
            saveAcAuxState = { _, _ -> error("Catalog does not save state") },
        )).catalog()
        assertTrue(catalog.message, catalog.ok)
        val eligible = catalog.devices.associate { device ->
            device.id to device.actions.filter { isDailyRemoteChatAction(device, it) }.map { it.id }
        }
        assertEquals(mapOf("light" to listOf("off"), "ac" to listOf("preset"), "tv" to listOf("volume-up")), eligible)
    }

    private class Files {
        val records = mutableMapOf<String, String>()
        var failWrite = false

        fun open() = RemoteChatPermissionStore(records::get) { key, value ->
            if (failWrite) throw IOException("Disk write failed")
            records[key] = value
        }
    }
}
