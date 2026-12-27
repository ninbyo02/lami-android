package io.github.ninbyo02.lami.laya

import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

class LayaRuntimeCacheTest {
    private var now = 100L
    private var opens = 0
    private val resources = mutableListOf<Resource>()
    private val cache = LayaRuntimeCache<String, Resource>({ now }, 30_000)
    private class Resource : AutoCloseable {
        var closes = 0
        override fun close() { closes++ }
    }
    private fun open() = Resource().also { opens++; resources += it }
    private fun infer(key: String = "model1", retain: Boolean = true, request: String = "input") =
        cache.use(key, retain, { true }, ::open) { _, hit -> request to hit }

    @Test fun reusesResourcesWhileEveryRequestAndPromptStillRuns() {
        val evaluated = mutableListOf<String>()
        val outputs = listOf("lighting:on", "appliance:off", "lighting:on").map { input ->
            cache.use("same-assets", true, { true }, ::open) { resource, hit ->
                assertEquals(0, resource.closes)
                evaluated += input
                "$input:${evaluated.size}:$hit"
            }
        }
        assertEquals(1, opens)
        assertEquals(listOf("lighting:on", "appliance:off", "lighting:on"), evaluated)
        assertEquals(listOf("lighting:on:1:false", "appliance:off:2:true", "lighting:on:3:true"), outputs)
        cache.invalidate()
        repeat(3) { infer(retain = false) }
        assertEquals(4, opens)
        assertTrue(resources.all { it.closes == 1 })
    }

    @Test fun changedModelOrTokenizerClosesOldResourceBeforeOpening() {
        infer()
        cache.use("model2", true, { true }, {
            assertEquals(1, resources.single().closes)
            open()
        }) { _, hit -> assertFalse(hit) }
        assertEquals(2, opens)
        assertEquals(0, resources.last().closes)
    }

    @Test fun aRequestExtendsIdleExpiryAndTheExactDeadlineClosesIt() {
        infer()
        now += 20_000
        assertEquals(10_000L, cache.expire())
        assertTrue(infer().second)
        now += 29_999
        assertEquals(1L, cache.expire())
        now++
        assertNull(cache.expire())
        assertEquals(1, resources.single().closes)
        assertFalse(infer().second)
        assertEquals(2, opens)
    }

    @Test fun expiredEntryIsNotReusedEvenWhenTheExpiryTaskWasDelayed() {
        infer()
        now += 30_000
        assertFalse(infer().second)
        assertEquals(1, resources.first().closes)
    }

    @Test fun aForegroundWakeReplyOwnerKeepsTheWarmRuntimeUntilReleased() {
        cache.use("model1", true, { true }, ::open, hold = true) { _, hit -> assertFalse(hit) }
        now += 60_000
        assertNull(cache.expire())
        cache.use("model1", true, { true }, ::open, hold = true) { _, hit -> assertTrue(hit) }
        assertEquals(1, opens)
        cache.invalidate()
        assertEquals(1, resources.single().closes)
    }

    @Test fun cancelledWorkDoesNotOpenAndCancellationDuringOpenClosesTheResult() {
        assertThrows(CancellationException::class.java) {
            cache.use("model", true, { false }, ::open) { _, _ -> fail("Cancelled work ran") }
        }
        assertEquals(0, opens)
        var current = true
        assertThrows(CancellationException::class.java) {
            cache.use("model", true, { current }, { open().also { current = false } }) { _, _ ->
                fail("Expired work inferred")
            }
        }
        assertEquals(1, resources.single().closes)
        assertNull(cache.expire())
    }

    @Test fun inferenceFailureAndCancellationDuringInferenceNeverRetainHandles() {
        infer()
        assertThrows(IllegalStateException::class.java) {
            cache.use("model1", true, { true }, ::open) { _, _ -> error("Graph failed") }
        }
        assertEquals(1, resources.single().closes)
        var current = true
        assertThrows(CancellationException::class.java) {
            cache.use("model1", true, { current }, ::open) { _, _ -> current = false; "late-result" }
        }
        assertTrue(resources.all { it.closes == 1 })
        assertFalse(infer().second)
        assertEquals(3, opens)
    }

    @Test fun foregroundEndAndMemoryPressureReleaseIdempotently() {
        infer()
        cache.invalidate()
        cache.invalidate()
        assertEquals(1, resources.single().closes)
        assertNull(cache.expire())
        assertFalse(infer().second)
        cache.invalidate()
        assertTrue(resources.all { it.closes == 1 })
    }
}
