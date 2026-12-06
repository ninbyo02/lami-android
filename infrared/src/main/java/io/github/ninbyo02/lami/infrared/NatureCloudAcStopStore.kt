package io.github.ninbyo02.lami.infrared

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.json.JSONObject
import org.json.JSONTokener

/** A local device binding. Its default object representation never prints credentials. */
class NatureCloudAcStopBinding(val token: String, val applianceId: String, val revision: String)

/** Encrypted bindings live in their own private preferences, outside remote-control exports. */
class NatureCloudAcStopStore internal constructor(
    private val preferences: SharedPreferences,
    private val cipher: SonyTvCredentialCipher,
) {
    constructor(context: Context) : this(
        (context.applicationContext ?: context).getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
        AesGcmSonyTvCredentialCipher(::natureCloudAcStopKey),
    )

    fun load(deviceId: String): NatureCloudAcStopBinding? = synchronized(lock) {
        val key = preferenceKey(deviceId)
        try {
            val encrypted = preferences.getString(key, null) ?: return@synchronized null
            val plain = cipher.decrypt(encrypted, deviceId)
            require(plain.toByteArray(Charsets.UTF_8).size <= MAX_STORED_BYTES)
            val tokenizer = JSONTokener(plain)
            val root = tokenizer.nextValue()
            require(root is JSONObject && tokenizer.nextClean() == '\u0000' && root.opt("version") == 1)
            val applianceId = (root.get("applianceId") as String).also(::validateNatureCloudApplianceId)
            val token = (root.get("token") as String).also(::validateNatureCloudToken)
            val revision = root.get("revision") as String
            require(UUID.fromString(revision).toString() == revision)
            NatureCloudAcStopBinding(token, applianceId, revision)
        } catch (_: Exception) {
            throw NatureCloudAcStopException("Nature Cloudの連携設定を読み取れませんでした。設定を確認してください。")
        }
    }

    fun save(deviceId: String, applianceId: String, token: String) = synchronized(lock) {
        val key = preferenceKey(deviceId)
        validateNatureCloudApplianceId(applianceId)
        validateNatureCloudToken(token)
        val encrypted = try {
            val plain = JSONObject()
                .put("version", 1).put("applianceId", applianceId).put("token", token)
                .put("revision", UUID.randomUUID().toString()).toString()
            cipher.encrypt(plain, deviceId)
        } catch (_: Exception) {
            throw NatureCloudAcStopException("Nature Cloudの連携設定を暗号化できませんでした。")
        }
        update(key, encrypted)
    }

    fun remove(deviceId: String) = synchronized(lock) { update(preferenceKey(deviceId), null) }

    /** Explicit operation choice; the encrypted Nature Home binding is retained unchanged. */
    fun prefersCompatibleIr(deviceId: String): Boolean = synchronized(lock) {
        when (preferences.getString(preferenceKey(deviceId) + "_control_route", null)) {
            null -> false
            "compatible_ir" -> true
            else -> throw NatureCloudAcStopException("エアコンの操作方式を読み取れません。設定を確認してください。")
        }
    }

    fun preferCompatibleIr(deviceId: String, enabled: Boolean) = synchronized(lock) {
        update(preferenceKey(deviceId) + "_control_route", if (enabled) "compatible_ir" else null)
    }

    private fun update(key: String, value: String?) {
        val before = preferences.getString(key, null)
        if (runCatching { commit(key, value) }.getOrDefault(false)) return
        // SharedPreferences can apply the change in memory even when the disk write fails.
        runCatching { commit(key, before) }
        throw NatureCloudAcStopException("Nature Cloudの連携設定を保存できませんでした。")
    }

    private fun commit(key: String, value: String?): Boolean = preferences.edit().let { editor ->
        if (value == null) editor.remove(key) else editor.putString(key, value)
        editor.commit()
    }

    private fun preferenceKey(deviceId: String): String {
        require(deviceId.isNotBlank()) { "機器IDが空です。" }
        val digest = MessageDigest.getInstance("SHA-256").digest(deviceId.toByteArray(Charsets.UTF_8))
        return "ac_" + digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    companion object {
        const val PREFERENCES_NAME = "lami_nature_cloud_ac_stop"
        private const val MAX_STORED_BYTES = 4 * 1024
        private val lock = Any()
    }
}

private val natureCloudAcStopKeyLock = Any()

private fun natureCloudAcStopKey(): SecretKey = synchronized(natureCloudAcStopKeyLock) {
    val alias = "lami_nature_cloud_ac_stop_v1"
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (store.getKey(alias, null) as? SecretKey) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
        init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(false)
            .build())
    }.generateKey()
}
