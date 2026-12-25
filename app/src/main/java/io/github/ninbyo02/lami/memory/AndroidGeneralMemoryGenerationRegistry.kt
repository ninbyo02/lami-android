package io.github.ninbyo02.lami.memory

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** The catalog contains only non-content generation numbers. Explicit provisioning is separate;
 * reopen must fail closed if the catalog was lost. Not installed in the production composition root.
 */
internal class AndroidGeneralMemoryGenerationRegistry(
    context: Context,
    name: String,
    provisionNew: Boolean = false,
) : SQLiteOpenHelper(context.applicationContext, name, null, 1), GeneralMemoryGenerationRegistry {
    private var allowCreation = provisionNew
    override fun onCreate(db: SQLiteDatabase) {
        check(allowCreation) { "Missing generation catalog" }
        allowCreation = false
        db.execSQL("CREATE TABLE generation (id INTEGER PRIMARY KEY CHECK(id=1), active INTEGER NOT NULL, next INTEGER NOT NULL, pending INTEGER, retired INTEGER)")
        db.execSQL("INSERT INTO generation(id, active, next) VALUES (1,0,1)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) =
        error("Unsupported generation catalog migration")

    private fun read(db: SQLiteDatabase): GeneralMemoryGenerationState = db.rawQuery(
        "SELECT active,next,pending,retired FROM generation WHERE id=1", null,
    ).use { c ->
        check(c.moveToFirst())
        GeneralMemoryGenerationState(c.getLong(0), c.getLong(1),
            if (c.isNull(2)) null else c.getLong(2), if (c.isNull(3)) null else c.getLong(3))
            .also { check(!c.moveToNext()) }
    }
    override fun read() = read(readableDatabase)
    override fun compareAndSet(expected: GeneralMemoryGenerationState, next: GeneralMemoryGenerationState): Boolean {
        // Only legal transition: reserve new monotonic generation, cancel stage, publish, or retire cleanup.
        val allowed = when {
            expected.pending != null -> next == expected.copy(pending=null) ||
                next == expected.copy(active=expected.pending,pending=null,retired=expected.active)
            expected.retired != null -> next == expected.copy(retired=null)
            expected.next < Long.MAX_VALUE -> next == expected.copy(next=expected.next + 1,pending=expected.next)
            else -> false
        }
        require(allowed)
        return writableDatabase.run {
            beginTransaction()
            try {
                if (read(this) != expected) false
                else {
                    execSQL("UPDATE generation SET active=?,next=?,pending=?,retired=? WHERE id=1",
                        arrayOf<Any?>(next.active,next.next,next.pending,next.retired))
                    setTransactionSuccessful()
                    true
                }
            } finally { endTransaction() }
        }
    }
}

/** Trial generation factory. Separate DB and AEAD namespace per target; generation 0 can refer to
 * the existing encrypted store only in a separately approved deployment. No production wiring.
 */
internal class AndroidGeneralMemoryGenerationFactory(
    private val context: Context,
    private val prefix: String,
    private val retireKey: (Long) -> Unit = {},
    private val cipherForGeneration: (Long) -> MemoryRecordCipher,
) : GeneralMemoryGenerationFactory, AutoCloseable {
    init { require(prefix.matches(Regex("[a-zA-Z0-9_-]{1,80}"))) }
    private val opened = mutableMapOf<Long, AndroidGeneralMemoryStore>()
    private fun name(generation: Long) = "$prefix-$generation.db"
    override fun open(generation: Long): AndroidGeneralMemoryStore {
        require(generation >= 0)
        check(context.getDatabasePath(name(generation)).exists()) { "Missing active generation" }
        return opened.getOrPut(generation) {
            AndroidGeneralMemoryStore(context.applicationContext,cipherForGeneration(generation),name(generation))
        }
    }
    override fun create(generation: Long): AndroidGeneralMemoryStore {
        require(generation >= 0)
        check(generation !in opened && !context.getDatabasePath(name(generation)).exists())
        val store = AndroidGeneralMemoryStore(context.applicationContext,cipherForGeneration(generation),name(generation))
        try { store.writableDatabase; opened[generation] = store; return store }
        catch (e: Exception) { store.close(); throw e }
    }
    override fun destroy(generation: Long, profile: String) {
        require(profile == INTENT_MEMORY_LOCAL_PROFILE && generation >= 0)
        val path = context.getDatabasePath(name(generation))
        val existing = opened.remove(generation)
        if (existing != null) existing.use { it.forgetAll(profile) }
        else if (path.exists()) AndroidGeneralMemoryStore(context.applicationContext,cipherForGeneration(generation),
            name(generation)).use { it.forgetAll(profile) }
        if (path.exists()) check(context.deleteDatabase(name(generation)))
        retireKey(generation)
    }
    companion object {
        /** Real device adapter candidate; Keystore operations must pass physical-device acceptance
         * before it can be selected as a Primary Store. Do not use the existing intent key.
         */
        fun withKeystore(context: Context, prefix: String): AndroidGeneralMemoryGenerationFactory {
            fun alias(gen: Long) = "lami.memory.general-generation.$prefix.$gen"
            return AndroidGeneralMemoryGenerationFactory(context,prefix,retireKey = { gen ->
                val store = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                if (store.containsAlias(alias(gen))) store.deleteEntry(alias(gen))
                check(!store.containsAlias(alias(gen)))
            }) { gen -> AndroidPersonalMemoryCipher(alias(gen),"LAMI General Memory Generation $prefix/$gen") }
        }
    }
    override fun close() { opened.values.forEach { it.close() }; opened.clear() }
}
