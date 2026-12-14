package io.github.ninbyo02.lami.sesame

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SesameCmacTest {
    private val rfcKey = hex("2b7e151628aed2a6abf7158809cf4f3c")
    private val message = "6bc1bee22e409f96e93d7e117393172a" +
        "ae2d8a571e03ac9c9eb76fac45af8e51" +
        "30c81c46a35ce411e5fbc1191a0a52ef" +
        "f69f2445df4f9b17ad2b417be66c3710"

    @Test
    fun `AES CMAC matches all four RFC 4493 examples`() {
        val vectors = listOf(
            0 to "bb1d6929e95937287fa37d129b756746",
            16 to "070a16b46b4d4144f79bdd9dd04a287c",
            40 to "dfa66747de9ae63030ca32611497c827",
            64 to "51f0bebf7e3b9d92fc49741779363cfe",
        )
        vectors.forEach { (byteCount, expected) ->
            assertArrayEquals(hex(expected), SesameCmac.compute(rfcKey, hex(message.take(byteCount * 2))))
        }
    }

    @Test
    fun `SESAME time packing drops the least significant little endian byte`() {
        assertArrayEquals(hex("88ab60"), SesameCmac.timestampMessage(1_621_854_456L))
        assertArrayEquals(hex("000000"), SesameCmac.timestampMessage(255))
        assertArrayEquals(hex("010000"), SesameCmac.timestampMessage(256))
        assertArrayEquals(hex("ffffff"), SesameCmac.timestampMessage(0xffff_ffffL))
    }

    @Test
    fun `REST signature contains all sixteen bytes and accepts uppercase hex`() {
        val lower = SesameCmac.sign("2b7e151628aed2a6abf7158809cf4f3c", 1_621_854_456L)
        val upper = SesameCmac.sign("2B7E151628AED2A6ABF7158809CF4F3C", 1_621_854_456L)
        assertEquals(lower, upper)
        assertTrue(lower.matches(Regex("[0-9a-f]{32}")))
    }

    @Test
    fun `invalid key errors never include the supplied value`() {
        val value = "sensitive-invalid-value"
        val failure = try {
            SesameCmac.sign(value, 1_621_854_456L)
            error("Expected validation failure")
        } catch (expected: IllegalArgumentException) {
            expected
        }
        assertFalse(failure.toString().contains(value))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `negative signing time is rejected`() {
        SesameCmac.timestampMessage(-1)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `signing time outside unsigned 32 bit range is rejected`() {
        SesameCmac.timestampMessage(0x1_0000_0000L)
    }

    private fun hex(value: String): ByteArray =
        ByteArray(value.length / 2) { index -> value.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
}
