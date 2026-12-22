package io.github.ninbyo02.lami.asr.platform.sva

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The vendor trainer accepts exactly five utterances per UDK model. */
internal object SvaTrainingRecordings {
    const val RECORDING_COUNT = 5
    const val ADDITIONAL_COUNT = 2
    private const val MIN_SAMPLES = 3200
    private const val MAX_SAMPLES = 64_000
    private const val VERSION: Byte = 1
    private const val IV_SIZE = 12
    private const val TAG_BYTES = 16
    private const val KEY_ALIAS = "lami.sva.training-recordings.v1"
    const val MAX_ENCRYPTED_BYTES = 4 + RECORDING_COUNT * (4 + MAX_SAMPLES * 2) + 1 + IV_SIZE + TAG_BYTES
    private val keyLock = Any()

    /** Keep three distributed samples from the previous set and incorporate the new utterances. */
    fun additional(previous: List<ShortArray>, fresh: List<ShortArray>): List<ShortArray> {
        require(previous.size == RECORDING_COUNT && fresh.size == ADDITIONAL_COUNT)
        val combined = listOf(previous[0], previous[2], previous[4]) + fresh
        require(combined.all { it.size in MIN_SAMPLES..MAX_SAMPLES })
        return combined
    }

    fun encrypt(recordings: List<ShortArray>, modelId: String): ByteArray {
        val plain = encode(recordings)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
            check(cipher.iv.size == IV_SIZE)
            cipher.updateAAD(modelId.toByteArray(Charsets.US_ASCII))
            return byteArrayOf(VERSION) + cipher.iv + cipher.doFinal(plain)
        } finally { plain.fill(0) }
    }

    fun decrypt(encrypted: ByteArray, modelId: String): List<ShortArray> {
        require(encrypted.size in (1 + IV_SIZE + TAG_BYTES)..MAX_ENCRYPTED_BYTES && encrypted[0] == VERSION)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(create = false), GCMParameterSpec(128, encrypted, 1, IV_SIZE))
        cipher.updateAAD(modelId.toByteArray(Charsets.US_ASCII))
        val plain = cipher.doFinal(encrypted, 1 + IV_SIZE, encrypted.size - 1 - IV_SIZE)
        return try { decode(plain) } finally { plain.fill(0) }
    }

    fun hasKey(): Boolean = runCatching {
        synchronized(keyLock) { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.containsAlias(KEY_ALIAS) }
    }.getOrDefault(false)

    fun deleteKey() = synchronized(keyLock) {
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(KEY_ALIAS)
    }

    internal fun encode(recordings: List<ShortArray>): ByteArray {
        require(recordings.size == RECORDING_COUNT && recordings.all { it.size in MIN_SAMPLES..MAX_SAMPLES })
        val buffer = ByteBuffer.allocate(4 + recordings.sumOf { 4 + it.size * 2 }).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(recordings.size)
        for (recording in recordings) {
            buffer.putInt(recording.size)
            for (sample in recording) buffer.putShort(sample)
        }
        return buffer.array()
    }

    internal fun decode(plain: ByteArray): List<ShortArray> {
        val buffer = ByteBuffer.wrap(plain).order(ByteOrder.LITTLE_ENDIAN)
        require(buffer.remaining() >= 4 && buffer.int == RECORDING_COUNT)
        val recordings = ArrayList<ShortArray>(RECORDING_COUNT)
        try {
            repeat(RECORDING_COUNT) {
                require(buffer.remaining() >= 4)
                val size = buffer.int
                require(size in MIN_SAMPLES..MAX_SAMPLES && buffer.remaining() >= size * 2)
                val samples = ShortArray(size)
                for (index in samples.indices) samples[index] = buffer.short
                recordings += samples
            }
            require(!buffer.hasRemaining())
            return recordings
        } catch (failure: Throwable) {
            recordings.forEach { it.fill(0) }
            throw failure
        }
    }

    private fun key(create: Boolean): SecretKey = synchronized(keyLock) {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return@synchronized it }
        check(create) { "Training recordings key is unavailable" }
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build())
        }.generateKey()
    }
}
