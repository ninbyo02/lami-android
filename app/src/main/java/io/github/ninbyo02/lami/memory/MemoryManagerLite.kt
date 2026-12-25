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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal interface IntentMemoryStore {
    fun read(): List<IntentMemoryRecord>
    fun replace(records: List<IntentMemoryRecord>)
}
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
    }

    override fun replace(records: List<IntentMemoryRecord>) {
        check(records.size <= INTENT_MEMORY_MAX)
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
    require(record.id.isNotBlank() && record.profileId == INTENT_MEMORY_LOCAL_PROFILE &&
        record.version == 1 && validateIntentCandidate(candidate) &&
        record.createdAt > 0 && record.expiresAt > record.createdAt &&
        record.expiresAt - record.createdAt <= INTENT_MEMORY_TTL_MS &&
        obj.getString("domain") == record.domain && obj.getString("layer") == record.layer &&
        obj.getString("source") == record.source && obj.getString("evidence") == record.evidence &&
        obj.getString("approval") == record.approvalState && obj.getString("lifecycle") == record.lifecycleState &&
        obj.getString("quality") == record.qualityState && obj.getString("sensitivity") == record.sensitivity)
    return record
}

internal class AndroidPersonalMemoryCipher : MemoryRecordCipher {
    override fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        check(cipher.iv.size == 12)
        cipher.updateAAD(AAD)
        return byteArrayOf(1) + cipher.iv + cipher.doFinal(plain)
    }

    override fun decrypt(encrypted: ByteArray): ByteArray {
        require(encrypted.size in 29..8192 && encrypted[0] == 1.toByte())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, encrypted.copyOfRange(1, 13)))
        cipher.updateAAD(AAD)
        return cipher.doFinal(encrypted, 13, encrypted.size - 13)
    }

    private fun key(create: Boolean): SecretKey = synchronized(KEY_LOCK) {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return@synchronized it }
        check(create)
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build())
        }.generateKey()
    }

    private companion object {
        const val KEY_ALIAS = "lami.memory.personal-intent.v1"
        val AAD = "LAMI Memory Manager Personal Intent v1".toByteArray(Charsets.UTF_8)
        val KEY_LOCK = Any()
    }
}

internal sealed interface IntentMemoryState {
    data object Loading : IntentMemoryState
    data object Unavailable : IntentMemoryState
    data class Ready(val records: List<IntentMemoryRecord>) : IntentMemoryState
}
internal enum class MemoryChange { SAVED, CONFLICT, STALE, UNAVAILABLE, INVALID }

/** Memory Manager Lite's first durable subtype. No capture, write or promotion from a model/ASR. */
internal class MemoryManagerLite(
    private val store: IntentMemoryStore,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val mutableState = MutableStateFlow<IntentMemoryState>(IntentMemoryState.Loading)
    val state = mutableState.asStateFlow()

    suspend fun load() = withContext(Dispatchers.IO) {
        synchronized(lock) {
            if (mutableState.value == IntentMemoryState.Loading) readLocked()
        }
    }
    private fun readLocked(): List<IntentMemoryRecord>? = try {
        store.read().also { mutableState.value = IntentMemoryState.Ready(it.toList()) }
    } catch (_: Exception) {
        mutableState.value = IntentMemoryState.Unavailable
        null
    }

    /** Re-read and commit under the same lock, compare exact expected record for edit/forget. */
    suspend fun approve(candidate: IntentMemoryCandidate, profile: String,
        expected: IntentMemoryRecord? = null, stillCurrent: () -> Boolean = { true }): MemoryChange = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val record = newApprovedIntentMemory(candidate, profile, clock()) ?: return@synchronized MemoryChange.INVALID
            val records = readLocked() ?: return@synchronized MemoryChange.UNAVAILABLE
            if (expected != null && (expected.profileId != profile || expected !in records)) return@synchronized MemoryChange.STALE
            if (records.any { it != expected && it.profileId == profile &&
                    it.candidate.kind == candidate.kind && it.candidate.expression == candidate.expression }) return@synchronized MemoryChange.CONFLICT
            val next = records.filterNot { it == expected } + record
            if (next.size > INTENT_MEMORY_MAX) return@synchronized MemoryChange.INVALID
            if (!stillCurrent()) return@synchronized MemoryChange.STALE
            persistLocked(next)
        }
    }

    suspend fun forget(expected: IntentMemoryRecord, profile: String): MemoryChange = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val records = readLocked() ?: return@synchronized MemoryChange.UNAVAILABLE
            if (expected.profileId != profile || expected !in records) return@synchronized MemoryChange.STALE
            persistLocked(records.filterNot { it == expected })
        }
    }

    /** Explicit whole-subtype forget works even when the encryption key cannot decrypt records.
     * This store contains only the single local profile; never wipe a future multi-profile store.
     */
    suspend fun forgetAll(profile: String): MemoryChange = withContext(Dispatchers.IO) {
        synchronized(lock) {
            if (profile != INTENT_MEMORY_LOCAL_PROFILE) return@synchronized MemoryChange.INVALID
            persistLocked(emptyList())
        }
    }

    private fun persistLocked(records: List<IntentMemoryRecord>): MemoryChange = try {
        store.replace(records)
        mutableState.value = IntentMemoryState.Ready(records.toList())
        MemoryChange.SAVED
    } catch (_: Exception) {
        mutableState.value = IntentMemoryState.Unavailable
        MemoryChange.UNAVAILABLE
    }

    fun review(raw: String, voice: Boolean, profile: String,
        currentRevision: (IntentMemoryTarget) -> String?): IntentMemoryReview? {
        val records = (state.value as? IntentMemoryState.Ready)?.records ?: return null
        return reviewIntentMemory(records, raw, voice, profile, clock(), currentRevision)
    }

    companion object {
        @Volatile private var instance: MemoryManagerLite? = null
        fun get(context: Context): MemoryManagerLite = instance ?: synchronized(this) {
            instance ?: MemoryManagerLite(AndroidIntentMemoryStore(context)).also { instance = it }
        }
    }
}
