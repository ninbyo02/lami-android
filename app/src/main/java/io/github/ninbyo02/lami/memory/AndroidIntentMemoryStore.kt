package io.github.ninbyo02.lami.memory

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

internal interface MemoryRecordCipher {
    fun encrypt(plain: ByteArray): ByteArray
    fun decrypt(encrypted: ByteArray): ByteArray
}

/** Android Primary Store, separate from Chat/Task/credentials, owned only by Memory Manager.
 * Bounded exact lookup, encrypted payloads. No FTS/embedding/export/replication of this subtype.
 */
internal class AndroidIntentMemoryStore(
    context: Context,
    private val cipher: MemoryRecordCipher = AndroidPersonalMemoryCipher(),
    name: String = "lami-memory-v1.db",
) : SQLiteOpenHelper(context.applicationContext, name, null, 1), IntentMemoryStore {
    override fun onConfigure(db: SQLiteDatabase) {
        // SQLite PRAGMA assignment returns a row; use a query and verify it instead of execSQL.
        db.rawQuery("PRAGMA secure_delete = ON", null).use {
            check(it.moveToFirst() && it.getInt(0) == 1)
        }
    }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE personal_intent_memory (id TEXT NOT NULL PRIMARY KEY, payload BLOB NOT NULL)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Unsupported memory migration")

    override fun read(): List<IntentMemoryRecord> = readableDatabase.query(
        "personal_intent_memory", arrayOf("id", "payload"), null, null, null, null, "id",
        (INTENT_MEMORY_MAX + 1).toString(),
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                check(size < INTENT_MEMORY_MAX)
                val record = decodeIntentMemory(cipher.decrypt(cursor.getBlob(1)))
                check(record.id == cursor.getString(0))
                add(record)
            }
        }
    }.also(::requireValidIntentMemorySnapshot)

    override fun replace(records: List<IntentMemoryRecord>) {
        requireValidIntentMemorySnapshot(records)
        // Encrypt all rows before changing the database; failed encryption leaves old records.
        val encoded = records.map { it.id to cipher.encrypt(encodeIntentMemory(it)) }
        writableDatabase.run {
            beginTransaction()
            try {
                delete("personal_intent_memory", null, null)
                encoded.forEach { (id, bytes) ->
                    execSQL("INSERT INTO personal_intent_memory(id,payload) VALUES (?,?)", arrayOf(id, bytes))
                }
                setTransactionSuccessful()
            } finally { endTransaction() }
        }
    }
}

private fun encodeIntentMemory(record: IntentMemoryRecord): ByteArray = JSONObject().apply {
    put("id", record.id)
    put("profile", record.profileId)
    put("kind", record.candidate.kind.name)
    put("expression", record.candidate.expression)
    put("target", record.candidate.target.name)
    put("revision", record.candidate.targetRevision)
    put("created", record.createdAt)
    put("expires", record.expiresAt)
    put("version", record.version)
    put("domain", record.domain)
    put("layer", record.layer)
    put("source", record.source)
    put("evidence", record.evidence)
    put("approval", record.approvalState)
    put("lifecycle", record.lifecycleState)
    put("quality", record.qualityState)
    put("sensitivity", record.sensitivity)
}.toString().toByteArray(Charsets.UTF_8)

private fun decodeIntentMemory(bytes: ByteArray): IntentMemoryRecord {
    require(bytes.size <= 4096)
    val obj = JSONObject(bytes.toString(Charsets.UTF_8))
    val candidate = IntentMemoryCandidate(IntentMemoryKind.valueOf(obj.getString("kind")),
        obj.getString("expression"), IntentMemoryTarget.valueOf(obj.getString("target")), obj.getString("revision"))
    val record = IntentMemoryRecord(obj.getString("id"), obj.getString("profile"), candidate,
        obj.getLong("created"), obj.getLong("expires"), obj.getInt("version"))
    require(isValidIntentMemoryRecord(record) &&
        obj.getString("domain") == record.domain && obj.getString("layer") == record.layer &&
        obj.getString("source") == record.source && obj.getString("evidence") == record.evidence &&
        obj.getString("approval") == record.approvalState && obj.getString("lifecycle") == record.lifecycleState &&
        obj.getString("quality") == record.qualityState && obj.getString("sensitivity") == record.sensitivity)
    return record
}

internal class AndroidPersonalMemoryCipher(
    private val keyAlias: String = "lami.memory.personal-intent.v1",
    aad: String = "LAMI Memory Manager Personal Intent v1",
) : MemoryRecordCipher {
    private val associatedData = aad.toByteArray(Charsets.UTF_8)
    override fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        check(cipher.iv.size == 12)
        cipher.updateAAD(associatedData)
        return byteArrayOf(1) + cipher.iv + cipher.doFinal(plain)
    }

    override fun decrypt(encrypted: ByteArray): ByteArray {
        require(encrypted.size in 29..8192 && encrypted[0] == 1.toByte())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, encrypted.copyOfRange(1, 13)))
        cipher.updateAAD(associatedData)
        return cipher.doFinal(encrypted, 13, encrypted.size - 13)
    }

    private fun key(create: Boolean): SecretKey = synchronized(KEY_LOCK) {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(keyAlias, null) as? SecretKey)?.let { return@synchronized it }
        check(create)
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build())
        }.generateKey()
    }

    private companion object {
        val KEY_LOCK = Any()
    }
}

/** Android composition root: one manager/owner for the existing private SQLite v1 store. */
internal object AndroidMemoryManager {
    @Volatile private var instance: MemoryManagerLite? = null

    fun get(context: Context): MemoryManagerLite = instance ?: synchronized(this) {
        instance ?: MemoryManagerLite(AndroidIntentMemoryStore(context.applicationContext),
            AndroidGeneralMemoryStore(context.applicationContext), ExactGeneralMemoryIndex).also { instance = it }
    }
}
