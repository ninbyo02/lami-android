package io.github.ninbyo02.lami.memory

import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class AndroidIntentMemoryStoreTest {
    @Test fun encryptedSqliteRecordsReopenAndForgetWithoutChatMigration() {
        val context = RuntimeEnvironment.getApplication()
        val name = "memory-test.db"
        context.deleteDatabase(name)
        val cipher = TestCipher()
        val candidate = intentCandidate(IntentMemoryKind.PC_ALIAS, "メイン機", IntentMemoryTarget.PC_WAKE, "rev")!!
        val record = newApprovedIntentMemory(candidate, INTENT_MEMORY_LOCAL_PROFILE, 1000)!!
        try {
            AndroidIntentMemoryStore(context, cipher, name).use { db ->
                db.replace(listOf(record))
                assertEquals(listOf(record), db.read())
                assertThrows(IllegalArgumentException::class.java) {
                    db.replace(listOf(record, record.copy(id = "duplicate-expression")))
                }
                assertEquals(listOf(record), db.read())
                db.readableDatabase.rawQuery("SELECT payload FROM personal_intent_memory", null).use {
                    assertTrue(it.moveToFirst())
                    assertFalse(it.getBlob(0).toString(Charsets.UTF_8).contains(candidate.expression))
                }
            }
            AndroidIntentMemoryStore(context, TestCipher(), name).use { db ->
                assertTrue(runCatching { db.read() }.isFailure)
                // Explicit whole-store forget does not need access to the old key.
                db.replace(emptyList())
            }
            AndroidIntentMemoryStore(context, cipher, name).use { db ->
                assertTrue(db.read().isEmpty())
            }
            AndroidIntentMemoryStore(context, cipher, name).use { assertTrue(it.read().isEmpty()) }
        } finally { context.deleteDatabase(name) }
    }
    private class TestCipher : MemoryRecordCipher {
        private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        override fun encrypt(plain: ByteArray): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, key); iv + doFinal(plain)
        }
        override fun decrypt(encrypted: ByteArray): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, encrypted.copyOfRange(0, 12)))
            doFinal(encrypted, 12, encrypted.size - 12)
        }
    }
}
