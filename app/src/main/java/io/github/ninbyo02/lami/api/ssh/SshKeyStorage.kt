package io.github.ninbyo02.lami.api.ssh

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONArray
import org.json.JSONObject

internal class SshIdentity(val privateKey: ByteArray, val publicKey: ByteArray)

internal class StoredSshPc(
    val pc: SshPc,
    val identity: SshIdentity,
    val ports: Set<Int> = emptySet(),
    val aliases: Map<Pair<String, Int>, String> = emptyMap(),
) {
    fun withServices(services: SshServices): StoredSshPc = StoredSshPc(
        pc,
        identity,
        (listOf(services.bridge) + services.inference).mapTo(mutableSetOf()) { it.url.port },
        services.inference.mapNotNull { endpoint ->
            endpoint.codexUrl?.let { (endpoint.provider.storageValue to endpoint.url.port) to it }
        }.toMap(),
    )
}

internal class SshKeyStorage(context: Context) {
    private val directory = File(context.noBackupFilesDir, "pc-ssh")
    private val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private val aesAlias = "lami-ssh-identity"
    private val encoder = Base64.getEncoder()
    private val decoder = Base64.getDecoder()

    @Synchronized
    fun read(host: String): StoredSshPc? {
        val file = file(host)
        if (!file.baseFile.exists()) return null
        val encrypted = file.readFully()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, encrypted, 0, 12))
        cipher.updateAAD(host.toByteArray())
        val plain = cipher.doFinal(encrypted, 12, encrypted.size - 12)
        val json = try {
            JSONObject(plain.decodeToString())
        } finally {
            plain.fill(0)
        }
        val pc = SshPc(json.getString("address"), json.getInt("port"), decoder.decode(json.getString("hostKey")))
        check(pc.host == host)
        val ports = json.getJSONArray("ports")
        val aliases = json.getJSONArray("aliases")
        return StoredSshPc(
            pc,
            SshIdentity(decoder.decode(json.getString("privateKey")), decoder.decode(json.getString("publicKey"))),
            (0 until ports.length()).mapTo(mutableSetOf()) { ports.getInt(it) },
            (0 until aliases.length()).associate { index ->
                val entry = aliases.getJSONArray(index)
                (entry.getString(0) to entry.getInt(1)) to entry.getString(2)
            },
        )
    }

    @Synchronized
    fun write(saved: StoredSshPc) {
        val host = saved.pc.host
        val aliases = JSONArray()
        saved.aliases.forEach { (endpoint, url) ->
            aliases.put(JSONArray().put(endpoint.first).put(endpoint.second).put(url))
        }
        val json = JSONObject()
            .put("address", saved.pc.address)
            .put("port", saved.pc.port)
            .put("hostKey", encoder.encodeToString(saved.pc.hostKey))
            .put("privateKey", encoder.encodeToString(saved.identity.privateKey))
            .put("publicKey", encoder.encodeToString(saved.identity.publicKey))
            .put("ports", JSONArray(saved.ports.toList()))
            .put("aliases", aliases)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        check(cipher.iv.size == 12)
        cipher.updateAAD(host.toByteArray())
        val plaintext = json.toString().toByteArray()
        val encrypted = try {
            cipher.iv + cipher.doFinal(plaintext)
        } finally {
            plaintext.fill(0)
        }
        val file = file(host)
        val output = file.startWrite()
        try {
            output.write(encrypted)
            file.finishWrite(output)
        } catch (failure: Exception) {
            file.failWrite(output)
            throw failure
        }
    }

    @Synchronized
    fun remove(host: String) = file(host).delete()

    private fun file(host: String): AtomicFile {
        require(isSshServerHost(host))
        return AtomicFile(File(directory, host))
    }

    private fun key(): SecretKey {
        (keyStore.getKey(aesAlias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(
                    aesAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                ).setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build(),
            )
            generateKey()
        }
    }
}
