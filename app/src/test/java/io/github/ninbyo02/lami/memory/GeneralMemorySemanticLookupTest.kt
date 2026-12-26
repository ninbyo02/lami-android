package io.github.ninbyo02.lami.memory

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class GeneralMemorySemanticLookupTest {
    private class Intent : IntentMemoryStore {
        override fun read() = emptyList<IntentMemoryRecord>()
        override fun replace(records: List<IntentMemoryRecord>) = Unit
    }
    private class Store : GeneralMemoryStore {
        val records = mutableListOf<GeneralMemoryRecord>()
        override fun read(profile: String) = records.toList()
        override fun insert(record: GeneralMemoryRecord) = records.add(record)
        override fun compareAndSet(expected: GeneralMemoryRecord, replacement: GeneralMemoryRecord?): Boolean {
            if (!records.remove(expected)) return false
            if (replacement != null) records.add(replacement)
            return true
        }
        override fun forgetAll(profile: String) = records.clear()
    }
    private class Runtime : VerifiedDeviceEmbeddingRuntime {
        override var modelSha256 = "a".repeat(64)
        override val pipelineRevision = "synthetic-test"
        val inputs = mutableListOf<String>()
        var change: (() -> Unit)? = null
        override suspend fun encode(prefixedText: String): FloatArray {
            inputs.add(prefixedText)
            change?.invoke()
            return FloatArray(768) { if (it == 0) 1f else 0f }
        }
    }
    @Test fun explicitRolesPinnedSpaceAndUnavailableProductionPath() = runBlocking {
        val runtime = Runtime()
        val provider = GemmaRetrievalEmbeddingProvider(runtime, runtime.modelSha256)
        val store = Store()
        val profile = INTENT_MEMORY_LOCAL_PROFILE
        val record = newGeneralMemory(generalMemoryDraft("合成メモ","内容")!!,profile,1000)!!
        store.records.add(record)
        val manager = MemoryManagerLite(Intent(),store,semanticLookup=GeneralMemorySemanticLookup(provider)) { 1001L }
        assertEquals(GeneralMemoryState.Unavailable, MemoryManagerLite(Intent(),store).searchGeneralSemantic(profile,"検索",3) { true })
        assertEquals(GeneralMemoryState.Unavailable, manager.searchGeneralSemantic(profile,"検索",3) { false })
        assertTrue(runtime.inputs.isEmpty())
        val found = manager.searchGeneralSemantic(profile,"検索",3) { true } as GeneralMemoryState.Ready
        assertEquals(listOf(record),found.records)
        assertEquals(listOf("title: 合成メモ | text: 内容","task: search result | query: 検索"),runtime.inputs)
        runtime.modelSha256 = "b".repeat(64)
        assertEquals(GeneralMemoryState.Unavailable,manager.searchGeneralSemantic(profile,"検索",3) { true })
    }
    @Test fun forgettingOrEditingDuringInferenceInvalidatesLookup() = runBlocking {
        val runtime = Runtime()
        val provider = GemmaRetrievalEmbeddingProvider(runtime,runtime.modelSha256)
        val store = Store()
        val profile = INTENT_MEMORY_LOCAL_PROFILE
        store.records.add(newGeneralMemory(generalMemoryDraft("合成","内容")!!,profile,1000)!!)
        val manager = MemoryManagerLite(Intent(),store,semanticLookup=GeneralMemorySemanticLookup(provider)) { 1001L }
        runtime.change = { store.records.clear() }
        assertEquals(GeneralMemoryState.Unavailable,manager.searchGeneralSemantic(profile,"検索",2) { true })
        assertTrue(store.records.isEmpty())
    }
}
