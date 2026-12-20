package io.github.ninbyo02.remotest

import android.content.Context
import android.content.res.Configuration
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InfraredRemoteStoreInstrumentedTest {
    @Test
    fun twoContextsCannotOverwriteEachOthersDeviceEdits() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "infrared_concurrency_test_${UUID.randomUUID()}"
        val preferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val otherContext = context.createConfigurationContext(Configuration(context.resources.configuration))
        val otherPreferences = otherContext.getSharedPreferences(name, Context.MODE_PRIVATE)
        assertSame(preferences, otherPreferences)

        val firstStore = InfraredRemoteStore(preferences)
        val secondStore = InfraredRemoteStore(otherPreferences)
        val first = IrRemoteDevice("first", "機器A", "その他")
        val second = IrRemoteDevice("second", "機器B", "照明")
        val updates = listOf(first.copy(name = "機器A更新"), second.copy(name = "機器B更新"))
        val workers = Executors.newFixedThreadPool(2)
        try {
            firstStore.save(listOf(first, second), expected = null)
            val start = CyclicBarrier(2)
            val attempts = listOf(firstStore, secondStore).mapIndexed { index, store ->
                workers.submit<Boolean> {
                    val expected = store.load()
                    val updated = expected.map { if (it.id == updates[index].id) updates[index] else it }
                    start.await(5, TimeUnit.SECONDS)
                    try {
                        store.save(updated, expected = expected)
                        true
                    } catch (_: InfraredRemoteStore.ConflictException) {
                        false
                    }
                }
            }.map { it.get(10, TimeUnit.SECONDS) }

            assertEquals(1, attempts.count { it })
            val winner = attempts.indexOf(true)
            val loser = attempts.indexOf(false)
            val current = firstStore.load()
            assertEquals(listOf(first, second).mapIndexed { index, device ->
                if (index == winner) updates[index] else device
            }, current)

            secondStore.save(current.map { if (it.id == updates[loser].id) updates[loser] else it }, expected = current)
            assertEquals(updates, firstStore.load())
        } finally {
            workers.shutdownNow()
            workers.awaitTermination(5, TimeUnit.SECONDS)
            context.deleteSharedPreferences(name)
        }
    }
}
