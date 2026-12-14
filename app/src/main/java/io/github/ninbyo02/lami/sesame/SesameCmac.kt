package io.github.ninbyo02.lami.sesame

import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * SESAME OS3 REST uses AES-CMAC over bytes 1..3 of little-endian Unix seconds.
 * The REST signature is all 16 MAC bytes, unlike the shortened signature in some SDKs.
 */
internal object SesameCmac {
    private const val BLOCK_SIZE = 16

    fun sign(secretKey: String, unixSeconds: Long): String {
        require(secretKey.matches(Regex("[0-9a-fA-F]{32}"))) { "Invalid SESAME signing key" }
        val key = ByteArray(BLOCK_SIZE) { index ->
            secretKey.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
        return try {
            compute(key, timestampMessage(unixSeconds)).joinToString("") {
                (it.toInt() and 0xff).toString(16).padStart(2, '0')
            }
        } finally {
            key.fill(0)
        }
    }

    fun timestampMessage(unixSeconds: Long): ByteArray {
        require(unixSeconds in 0L..0xffff_ffffL) { "Invalid SESAME signing time" }
        return byteArrayOf(
            (unixSeconds ushr 8).toByte(),
            (unixSeconds ushr 16).toByte(),
            (unixSeconds ushr 24).toByte(),
        )
    }

    /** AES-128-CMAC as specified in RFC 4493, including an empty message. */
    fun compute(key: ByteArray, message: ByteArray): ByteArray {
        require(key.size == BLOCK_SIZE) { "AES-CMAC requires a 128-bit key" }
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        val subkey1 = doubled(cipher.doFinal(ByteArray(BLOCK_SIZE)))
        val subkey2 = doubled(subkey1)
        val completeLastBlock = message.isNotEmpty() && message.size % BLOCK_SIZE == 0
        val blockCount = maxOf(1, (message.size + BLOCK_SIZE - 1) / BLOCK_SIZE)
        val lastBlock = ByteArray(BLOCK_SIZE)
        val lastOffset = (blockCount - 1) * BLOCK_SIZE
        val lastLength = message.size - lastOffset
        if (lastLength > 0) message.copyInto(lastBlock, 0, lastOffset, message.size)
        if (!completeLastBlock) lastBlock[lastLength] = 0x80.toByte()
        val subkey = if (completeLastBlock) subkey1 else subkey2
        for (index in lastBlock.indices) lastBlock[index] = xor(lastBlock[index], subkey[index])

        var state = ByteArray(BLOCK_SIZE)
        for (block in 0 until blockCount - 1) {
            val input = ByteArray(BLOCK_SIZE) { index ->
                xor(state[index], message[block * BLOCK_SIZE + index])
            }
            state = cipher.doFinal(input)
        }
        for (index in lastBlock.indices) lastBlock[index] = xor(lastBlock[index], state[index])
        return cipher.doFinal(lastBlock)
    }

    private fun doubled(block: ByteArray): ByteArray {
        val output = ByteArray(BLOCK_SIZE)
        var carry = 0
        for (index in block.lastIndex downTo 0) {
            val value = block[index].toInt() and 0xff
            output[index] = ((value shl 1) or carry).toByte()
            carry = value ushr 7
        }
        if (carry != 0) output[output.lastIndex] = xor(output.last(), 0x87.toByte())
        return output
    }

    private fun xor(left: Byte, right: Byte): Byte = (left.toInt() xor right.toInt()).toByte()
}
