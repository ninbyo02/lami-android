package io.github.ninbyo02.lami.memory

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject

/** Separate namespace and AEAD key from intent records. No persistent plaintext index. */
internal class AndroidGeneralMemoryStore(
    context: Context,
    private val cipher: MemoryRecordCipher = AndroidPersonalMemoryCipher(
        "lami.memory.personal-general.v1", "LAMI Memory Manager Personal General v1"),
    name: String = "lami-general-memory-v1.db",
) : SQLiteOpenHelper(context.applicationContext, name, null, 1), GeneralMemoryMigrationTarget {
    override fun onConfigure(db: SQLiteDatabase) {
        db.rawQuery("PRAGMA secure_delete = ON", null).use { check(it.moveToFirst() && it.getInt(0) == 1) }
    }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE personal_general_memory (id TEXT NOT NULL PRIMARY KEY, payload BLOB NOT NULL)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Unsupported general memory migration")

    private fun decode(id: String, payload: ByteArray): GeneralMemoryRecord =
        decodeGeneralMemory(cipher.decrypt(payload)).also { require(it.id == id && validGeneralMemory(it)) }

    override fun read(profile: String): List<GeneralMemoryRecord> {
        require(profile == INTENT_MEMORY_LOCAL_PROFILE)
        return readableDatabase.query("personal_general_memory", arrayOf("id", "payload"), null, null,
            null, null, "id", (GENERAL_MEMORY_MAX + 1).toString()).use { c ->
            buildList { while (c.moveToNext()) add(decode(c.getString(0), c.getBlob(1))) }
        }.also { requireGeneralMemoryRecords(profile, it) }
    }

    private fun <T> transaction(block: (SQLiteDatabase) -> T): T = writableDatabase.run {
        beginTransaction()
        try { block(this).also { setTransactionSuccessful() } } finally { endTransaction() }
    }

    override fun insert(record: GeneralMemoryRecord): Boolean {
        require(validGeneralMemory(record) && record.revision == 1L && record.lifecycle == GeneralMemoryLifecycle.ACTIVE)
        val encrypted = cipher.encrypt(encodeGeneralMemory(record))
        return transaction { db ->
            if (read(record.profileId).let { it.size >= GENERAL_MEMORY_MAX || it.any { old -> old.id == record.id } }) false
            else {
                db.execSQL("INSERT INTO personal_general_memory(id,payload) VALUES (?,?)", arrayOf(record.id, encrypted))
                true
            }
        }
    }

    override fun compareAndSet(expected: GeneralMemoryRecord, replacement: GeneralMemoryRecord?): Boolean {
        require(validGeneralMemory(expected))
        require(replacement == null || (validGeneralMemory(replacement) && replacement.id == expected.id &&
            replacement.profileId == expected.profileId && replacement.createdAt == expected.createdAt &&
            expected.revision < Long.MAX_VALUE && replacement.revision == expected.revision + 1 &&
            replacement.confirmedAt >= expected.confirmedAt))
        val encrypted = replacement?.let { cipher.encrypt(encodeGeneralMemory(it)) }
        return transaction { db ->
            val current = db.query("personal_general_memory", arrayOf("id", "payload"), "id = ?",
                arrayOf(expected.id), null, null, null).use { c ->
                if (c.moveToFirst()) decode(c.getString(0), c.getBlob(1)) else null
            }
            if (current != expected) false else {
                if (encrypted == null) db.delete("personal_general_memory", "id = ?", arrayOf(expected.id))
                else db.execSQL("UPDATE personal_general_memory SET payload = ? WHERE id = ?", arrayOf(encrypted, expected.id))
                true
            }
        }
    }

    /** Only an isolated migration destination may call this. Retains exact revision and lifecycle. */
    override fun stage(profile: String, records: List<GeneralMemoryRecord>) {
        requireGeneralMemoryRecords(profile, records)
        val encoded = records.map { it.id to cipher.encrypt(encodeGeneralMemory(it)) }
        transaction { db ->
            check(read(profile).isEmpty())
            encoded.forEach { (id, payload) ->
                db.execSQL("INSERT INTO personal_general_memory(id,payload) VALUES (?,?)", arrayOf(id, payload))
            }
        }
    }

    override fun forgetAll(profile: String) {
        require(profile == INTENT_MEMORY_LOCAL_PROFILE)
        transaction { it.delete("personal_general_memory", null, null) }
    }
}

private fun encodeGeneralMemory(r: GeneralMemoryRecord): ByteArray = JSONObject().apply {
    put("id", r.id); put("profile", r.profileId); put("revision", r.revision)
    put("title", r.title); put("content", r.content); put("created", r.createdAt)
    put("confirmed", r.confirmedAt); put("expires", r.expiresAt); put("lifecycle", r.lifecycle.name)
    put("domain", r.domain); put("layer", r.layer); put("approval", r.approval); put("quality", r.quality)
    put("source", r.source); put("evidence", r.evidence); put("sensitivity", r.sensitivity); put("schema", r.schemaVersion)
}.toString().toByteArray(Charsets.UTF_8)

private fun decodeGeneralMemory(bytes: ByteArray): GeneralMemoryRecord {
    require(bytes.size <= 8192)
    val o = JSONObject(bytes.toString(Charsets.UTF_8))
    val r = GeneralMemoryRecord(o.getString("id"), o.getString("profile"), o.getLong("revision"),
        o.getString("title"), o.getString("content"), o.getLong("created"), o.getLong("confirmed"),
        o.getLong("expires"), GeneralMemoryLifecycle.valueOf(o.getString("lifecycle")))
    require(o.getString("domain") == r.domain && o.getString("layer") == r.layer &&
        o.getString("approval") == r.approval && o.getString("quality") == r.quality &&
        o.getString("source") == r.source && o.getString("evidence") == r.evidence &&
        o.getString("sensitivity") == r.sensitivity && o.getInt("schema") == r.schemaVersion)
    return r
}

/** DB-05b experimental transient FTS5 trigram. No persistent cleartext files; exact fallback
 * for short queries, missing tokenizer or Android SQLite builds without FTS5. Per-query rebuild
 * intentionally favors deletion/consistency over speed; benchmark before caching or adoption.
 */
internal object AndroidGeneralMemoryFts : GeneralMemorySearchIndex {
    override fun search(records: List<GeneralMemoryRecord>, normalizedQuery: String): List<GeneralMemoryRef> {
        if (normalizedQuery.codePointCount(0, normalizedQuery.length) < 3)
            return ExactGeneralMemoryIndex.search(records, normalizedQuery)
        val exact = ExactGeneralMemoryIndex.search(records, normalizedQuery)
        val candidateRefs = rawFtsSearch(records, normalizedQuery)
        // The bounded trial must preserve literal completeness across SQLite builds.
        return if (candidateRefs != null && candidateRefs.toSet() == exact.toSet()) candidateRefs else exact
    }

    /** Null is an unavailable experimental backend, not a measured empty result. */
    internal fun rawFtsSearch(records: List<GeneralMemoryRecord>, normalizedQuery: String): List<GeneralMemoryRef>? =
        try {
            SQLiteDatabase.create(null).use { db ->
                db.execSQL("CREATE VIRTUAL TABLE notes USING fts5(id UNINDEXED, revision UNINDEXED, title, content, tokenize='trigram')")
                records.forEach {
                    db.execSQL("INSERT INTO notes(id,revision,title,content) VALUES (?,?,?,?)",
                        arrayOf<Any>(it.id, it.revision, normalizeMemoryText(it.title), normalizeMemoryText(it.content)))
                }
                val quoted = "\"" + normalizedQuery.replace("\"", "\"\"") + "\""
                db.rawQuery("SELECT id, revision FROM notes WHERE notes MATCH ?", arrayOf(quoted)).use { c ->
                    buildList { while (c.moveToNext()) add(GeneralMemoryRef(c.getString(0), c.getLong(1))) }
                }
            }
        } catch (_: Exception) { null }
}
