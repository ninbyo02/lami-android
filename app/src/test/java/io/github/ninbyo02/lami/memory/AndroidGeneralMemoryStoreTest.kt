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
class AndroidGeneralMemoryStoreTest {
    @Test fun encryptedCrudCompareAndSetReopenAndForget() {
        val context = RuntimeEnvironment.getApplication()
        val name = "general-memory-test.db"
        context.deleteDatabase(name)
        val cipher = TestCipher()
        val profile = INTENT_MEMORY_LOCAL_PROFILE
        val first = newGeneralMemory(generalMemoryDraft("一般記憶", "日本語の秘密ではないメモ")!!, profile, 1000)!!
        val updated = newGeneralMemory(generalMemoryDraft("更新", "内容")!!, profile, 1001, first)!!
        try {
            AndroidGeneralMemoryStore(context, cipher, name).use { db ->
                assertTrue(db.insert(first))
                assertFalse(db.insert(first))
                db.readableDatabase.rawQuery("SELECT payload FROM personal_general_memory", null).use {
                    assertTrue(it.moveToFirst())
                    assertFalse(it.getBlob(0).toString(Charsets.UTF_8).contains(first.content))
                }
                assertTrue(db.compareAndSet(first, updated))
                assertFalse(db.compareAndSet(first, null))
            }
            AndroidGeneralMemoryStore(context, cipher, name).use {
                assertEquals(listOf(updated), it.read(profile))
                assertTrue(it.compareAndSet(updated, null))
                assertTrue(it.read(profile).isEmpty())
                assertTrue(it.insert(first))
            }
            AndroidGeneralMemoryStore(context, TestCipher(), name).use {
                assertTrue(runCatching { it.read(profile) }.isFailure)
                it.forgetAll(profile)
            }
            AndroidGeneralMemoryStore(context, cipher, name).use { assertTrue(it.read(profile).isEmpty()) }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun transientFtsAndExactHaveSameJapaneseLiteralMatches() {
        val profile = INTENT_MEMORY_LOCAL_PROFILE
        val records = listOf("日本語検索", "ＡＢＣと引用「文字」", "漢字の\"引用符\"", "ひらがな").map {
            newGeneralMemory(generalMemoryDraft("タイトル", it)!!, profile, 1000)!!
        }
        for (q in listOf("日本", "日本語", "ＡＢＣ", "\"引用符\"", "存在しない", "タイトル", "ひらがな")) {
            val norm = normalizeMemoryText(q)
            assertEquals(ExactGeneralMemoryIndex.search(records, norm).toSet(),
                AndroidGeneralMemoryFts.search(records, norm).toSet())
        }
    }

    @Test fun rawFtsCandidatesMatchWithoutFallbackWhenTokenizerAvailable() {
        val profile = INTENT_MEMORY_LOCAL_PROFILE
        val records = listOf("日本語検索", "別メモ", "引用符のテスト").map {
            newGeneralMemory(generalMemoryDraft("タイトル", it)!!, profile, 1000)!!
        }
        val query = normalizeMemoryText("日本語")
        val raw = AndroidGeneralMemoryFts.rawFtsSearch(records, query)
        org.junit.Assume.assumeTrue("FTS5 trigram unavailable in this host SQLite", raw != null)
        assertEquals(ExactGeneralMemoryIndex.search(records, query).toSet(), raw!!.toSet())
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
