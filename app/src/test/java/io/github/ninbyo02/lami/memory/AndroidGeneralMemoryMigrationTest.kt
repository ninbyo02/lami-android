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
@Config(manifest=Config.NONE,sdk=[34])
class AndroidGeneralMemoryMigrationTest {
    private class TrialCipher : MemoryRecordCipher {
        private val key=KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        override fun encrypt(plain: ByteArray): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE,key); iv+doFinal(plain)
        }
        override fun decrypt(encrypted: ByteArray): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,encrypted.copyOfRange(0,12)))
            doFinal(encrypted,12,encrypted.size-12)
        }
    }
    @Test fun isolatedEncryptedGenerationsReopenAndMissingCatalogFailsClosed() {
        val ctx=RuntimeEnvironment.getApplication()
        val catalog="memory-generation-test.db"; val prefix="memory-generation-test"
        val profile=INTENT_MEMORY_LOCAL_PROFILE
        val keys=mutableMapOf<Long,TrialCipher>()
        fun factory()=AndroidGeneralMemoryGenerationFactory(ctx,prefix){keys.getOrPut(it){TrialCipher()}}
        for (name in listOf(catalog,"$prefix-0.db","$prefix-1.db")) ctx.deleteDatabase(name)
        val record=newGeneralMemory(generalMemoryDraft("合成","内容")!!,profile,1000)!!.copy(revision=3)
        try {
            AndroidGeneralMemoryGenerationRegistry(ctx,catalog,true).use { registry ->
                factory().use { generations ->
                    generations.create(0).stage(profile,listOf(record))
                    val router=GeneralMemoryGenerationRouter(registry,generations)
                    assertEquals(GeneralMemoryMigrationResult.SWITCHED,router.migrate(profile,router.preview(profile)) { true })
                    assertFalse(ctx.getDatabasePath("$prefix-0.db").exists())
                }
            }
            AndroidGeneralMemoryGenerationRegistry(ctx,catalog).use { registry ->
                factory().use { generations ->
                    val router=GeneralMemoryGenerationRouter(registry,generations)
                    assertEquals(listOf(record),router.read(profile))
                    router.forgetAll(profile)
                    assertTrue(router.read(profile).isEmpty())
                }
            }
            ctx.deleteDatabase(catalog)
            AndroidGeneralMemoryGenerationRegistry(ctx,catalog).use {
                assertTrue(runCatching { it.read() }.isFailure)
            }
        } finally { for (name in listOf(catalog,"$prefix-0.db","$prefix-1.db")) ctx.deleteDatabase(name) }
    }
}
