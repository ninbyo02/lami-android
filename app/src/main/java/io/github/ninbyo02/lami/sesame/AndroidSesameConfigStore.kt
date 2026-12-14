package io.github.ninbyo02.lami.sesame

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/** Secret-bearing settings never enter DataStore, chat history, saved UI state, or backups. */
internal class AndroidSesameConfigStore(
    private val directory: File,
    private val cipher: SesameSecretCipher,
) : SesameConfigStore {
    constructor(context: Context) : this(
        File(context.applicationContext.noBackupFilesDir, "sesame"),
        AndroidSesameSecretCipher(),
    )

    private val file = AtomicFile(File(directory, "registration.bin"))

    override fun load(): SesameConfig? = synchronized(storageLock) {
        val base = file.baseFile
        if (!base.exists() && !File(base.path + ".bak").exists()) return@synchronized null
        try {
            val encrypted = file.openRead().use { input ->
                val bytes = input.readNBytes(MAX_FILE_BYTES + 1)
                check(bytes.size <= MAX_FILE_BYTES)
                bytes
            }
            val plain = cipher.decrypt(encrypted)
            try {
                val json = JSONObject(plain.toString(Charsets.UTF_8))
                check(json.getInt("version") == 1)
                SesameConfig(
                    name = json.getString("name"),
                    deviceId = json.getString("deviceId"),
                    apiKey = json.getString("apiKey"),
                    secretKey = json.getString("secretKey"),
                    revision = json.getString("revision"),
                ).also {
                    check(validateSesameConfig(it) == null)
                    check(it.revision.isNotBlank() && it.revision.length <= 128)
                }
            } finally {
                plain.fill(0)
            }
        } catch (_: Exception) {
            throw SesameStorageException()
        }
    }

    override fun save(config: SesameConfig): Unit = synchronized(storageLock) {
        require(validateSesameConfig(config) == null) { "SESAMEの設定内容を確認してください。" }
        try {
            check(directory.isDirectory || directory.mkdirs())
            val plain = JSONObject()
                .put("version", 1)
                .put("name", config.name)
                .put("deviceId", config.deviceId)
                .put("apiKey", config.apiKey)
                .put("secretKey", config.secretKey)
                .put("revision", config.revision)
                .toString().toByteArray(Charsets.UTF_8)
            val encrypted = try { cipher.encrypt(plain) } finally { plain.fill(0) }
            val stream = file.startWrite()
            try {
                stream.write(encrypted)
                file.finishWrite(stream)
            } catch (error: Exception) {
                file.failWrite(stream)
                throw error
            }
        } catch (_: Exception) {
            throw SesameStorageException()
        }
    }

    override fun clear(): Unit = synchronized(storageLock) {
        try {
            file.delete()
            check(!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists())
        } catch (_: Exception) {
            throw SesameStorageException()
        }
    }

    private companion object {
        const val MAX_FILE_BYTES = 65_536
        val storageLock = Any()
    }
}

internal class SesameStorageException : Exception(
    "SESAMEの保存設定を読み書きできません。登録を解除して、接続情報を設定し直してください。"
)

/** Injectable for storage tests; production always uses AndroidKeyStore AES-GCM. */
internal interface SesameSecretCipher {
    fun encrypt(plain: ByteArray): ByteArray
    fun decrypt(encrypted: ByteArray): ByteArray
}

internal class AndroidSesameSecretCipher : SesameSecretCipher {
    override fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
        check(cipher.iv.size == IV_SIZE)
        cipher.updateAAD(AAD)
        return byteArrayOf(FORMAT_VERSION) + cipher.iv + cipher.doFinal(plain)
    }

    override fun decrypt(encrypted: ByteArray): ByteArray {
        check(encrypted.size >= 1 + IV_SIZE + TAG_BYTES && encrypted[0] == FORMAT_VERSION)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(create = false),
            GCMParameterSpec(128, encrypted.copyOfRange(1, 1 + IV_SIZE)))
        cipher.updateAAD(AAD)
        return cipher.doFinal(encrypted, 1 + IV_SIZE, encrypted.size - 1 - IV_SIZE)
    }

    private fun key(create: Boolean): SecretKey = synchronized(keyLock) {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return@synchronized it }
        check(create) // Restoring a file without its Keystore key must not silently replace the key.
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build())
        }.generateKey()
    }

    private companion object {
        const val KEY_ALIAS = "lami.sesame.credentials.v1"
        const val FORMAT_VERSION: Byte = 1
        const val IV_SIZE = 12
        const val TAG_BYTES = 16
        val AAD = "LAMI SESAME registration v1".toByteArray(Charsets.UTF_8)
        val keyLock = Any()
    }
}
