package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.laya.*
import io.github.ninbyo02.lami.sesame.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class PcWakeDeviceTest {
    @Test fun onlyExplicitPcWakeCommandsAreRouted() {
        for (raw in listOf("PCを起動して", "ラミィ、パソコンを起こして", "パソコンの電源を入れてください", "ＰＣを立ち上げて")) {
            assertTrue(raw, layaLocalDeviceCommand(raw) is LayaLocalDeviceCommand.WakePc)
        }
        for (raw in listOf("PCを停止して", "PCを起動しないで", "PCを起動して？", "PCを起動してから照明を消して",
            "照明を起動して", "別のPCを起動して", "「PCを起動して」", "明日PCを起動して", "PCを起動して\n照明を消して")) {
            assertNull(raw, layaLocalDeviceCommand(raw))
        }
        assertTrue(layaLocalDeviceCommand("スマホのライトをつけて") is LayaLocalDeviceCommand.Phone)
    }

    @Test fun magicPacketIsExactlyOneRegisteredUnicastMacAndNoOtherDestination() {
        assertEquals("02:12:34:56:78:9A", normalizePcMac("02-12-34-56-78-9a"))
        for (mac in listOf("00:00:00:00:00:00", "FF:FF:FF:FF:FF:FF", "01:12:34:56:78:90", "host.example", "02:12:34")) assertNull(mac, pcWakePacket(mac))
        val packet = requireNotNull(pcWakePacket("02:12:34:56:78:9A"))
        assertEquals(102, packet.size)
        assertArrayEquals(ByteArray(6) { 0xff.toByte() }, packet.copyOfRange(0, 6))
        repeat(16) { assertArrayEquals(byteArrayOf(2, 0x12, 0x34, 0x56, 0x78, 0x9a.toByte()), packet.copyOfRange(6 + it * 6, 12 + it * 6)) }
    }

    @Test fun registrationRevocationChangedMacAndLostOwnerNeverDispatch() {
        val store = PcWakeStore(RuntimeEnvironment.getApplication())
        assertTrue(store.clear())
        assertNull(store.read())
        assertFalse(store.register("PC", "FF:FF:FF:FF:FF:FF"))
        assertTrue(store.register("PC", "02:12:34:56:78:9A"))
        val registered = requireNotNull(store.read())
        var count = 0
        val send: (ByteArray, () -> Boolean) -> PcWakeOutcome = { packet, valid ->
            assertTrue(valid())
            assertEquals(102, packet.size)
            count++
            PcWakeOutcome.SENT
        }
        val raw = "PCを起動して"
        assertEquals(PcWakeOutcome.SENT, store.dispatch(raw, registered, { true }, send))
        assertEquals(PcWakeOutcome.STALE, store.dispatch(raw, registered, { false }, send))
        assertEquals(PcWakeOutcome.STALE, store.dispatch("PCを停止して", registered, { true }, send))
        assertEquals(PcWakeOutcome.STALE, store.dispatch(raw, registered.copy(mac = "02:12:34:56:78:9B"), { true }, send))
        assertTrue(store.register("PC", "02:12:34:56:78:9B"))
        assertEquals(PcWakeOutcome.STALE, store.dispatch(raw, registered, { true }, send))
        val updated = requireNotNull(store.read())
        assertTrue(store.clear())
        assertEquals(PcWakeOutcome.STALE, store.dispatch(raw, updated, { true }, send))
        assertEquals(1, count)
        assertTrue(pcWakeReply(PcWakeOutcome.SENT, "PC").contains("未確認"))
    }

    @Test fun securityCapabilitiesOnlyHandoffThroughExistingSesameAdapter() {
        val registered = SesameRegistration("玄関", "test-id", "rev-1", true)
        val raw = "玄関の鍵を開けて"
        val expected = requireNotNull(sesameDeviceProposal(raw, SesameChatRequest.UNLOCK, "玄関", registered))
        assertEquals(LayaDeviceRisk.PHYSICAL_SECURITY, expected.capability.risk)
        assertTrue(LayaDeviceGate.matches(expected, expected) { true })
        assertFalse(LayaDeviceGate.allowsDirect(expected, expected) { true })
        assertFalse(LayaDeviceGate.matches(expected, sesameDeviceProposal(raw, SesameChatRequest.LOCK, "玄関", registered)) { true })
        assertFalse(LayaDeviceGate.matches(expected, sesameDeviceProposal(raw, SesameChatRequest.UNLOCK, "玄関", registered.copy(revision = "rev-2"))) { true })
        assertNull(sesameDeviceProposal(raw, SesameChatRequest.UNLOCK, "裏口", registered))
        assertNull(sesameDeviceProposal(raw, SesameChatRequest.UNLOCK, "玄関", null))
        assertFalse(LayaDeviceGate.matches(expected, expected) { false })
    }
}
