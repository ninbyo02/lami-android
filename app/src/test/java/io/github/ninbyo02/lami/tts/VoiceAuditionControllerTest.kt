package io.github.ninbyo02.lami.tts

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceAuditionControllerTest {
    @Test
    fun sharesPreparationWithFirstTapAndReusesReadySession() = runTest {
        val model = TestModel("qwen", warmMs = 60)
        val controller = controller(model)

        controller.setForeground(true)
        controller.selectModel(model.id)
        assertEquals(0, model.opens)
        controller.setVisible(true)
        assertEquals(model.id, controller.state.value.preparingOptionId)
        advanceTimeBy(20)

        controller.play(model.id, "こんにちは。")
        advanceTimeBy(100)
        val first = controller.state.value.results.getValue(model.id)
        assertFalse(first.readyAtTap)
        assertEquals(60L, first.preparationMs)
        assertEquals(13L, first.firstAudioMs)
        assertEquals(53L, first.tapToAudioMs)
        assertEquals(model.id, controller.state.value.readyOptionId)

        controller.play(model.id, "こんにちは。")
        advanceTimeBy(30)
        val warmed = controller.state.value.results.getValue(model.id)
        assertTrue(warmed.readyAtTap)
        assertEquals(first.preparationMs, warmed.preparationMs)
        assertEquals(13L, warmed.firstAudioMs)
        assertEquals(warmed.firstAudioMs, warmed.tapToAudioMs)
        assertEquals(1, model.opens)
        assertEquals(1, model.warms)
        assertEquals(0, model.closes)

        controller.close()
        runCurrent()
        assertEquals(1, model.closes)
    }

    @Test
    fun switchesOnlyAfterOldSessionClosesAndReleasesOnHideAndBackground() = runTest {
        val firstClose = CompletableDeferred<Unit>()
        val first = TestModel("qwen", warmMs = 60, beforeClose = { firstClose.await() })
        val second = TestModel("supertonic")
        val controller = controller(first, second)
        controller.setForeground(true)
        controller.selectModel(first.id)
        controller.setVisible(true)
        advanceTimeBy(20)

        controller.selectModel(second.id)
        runCurrent()
        assertEquals(0, second.opens)
        assertNull(controller.state.value.readyOptionId)

        firstClose.complete(Unit)
        runCurrent()
        assertEquals(1, first.closes)
        assertEquals(1, second.warms)
        assertEquals(second.id, controller.state.value.readyOptionId)

        controller.setVisible(false)
        runCurrent()
        assertEquals(1, second.closes)
        assertNull(controller.state.value.readyOptionId)

        controller.setVisible(true)
        runCurrent()
        assertEquals(2, second.warms)
        controller.setForeground(false)
        runCurrent()
        assertEquals(2, second.closes)
        assertNull(controller.state.value.readyOptionId)

        controller.setForeground(true)
        runCurrent()
        assertEquals(3, second.warms)
        controller.close()
        runCurrent()
        assertEquals(3, second.closes)
    }

    @Test
    fun stoppingAuditionRetiresSessionAndLaterTapOpensAnother() = runTest {
        val model = TestModel("voice")
        val controller = controller(model)
        controller.setForeground(true)
        controller.selectModel(model.id)
        controller.setVisible(true)
        controller.play(model.id, "こんにちは。")
        runCurrent()

        controller.stop()
        runCurrent()
        assertFalse(controller.state.value.busy)
        assertNull(controller.state.value.readyOptionId)
        assertNull(controller.state.value.results[model.id])
        assertEquals(1, model.cancels)
        assertEquals(1, model.closes)

        controller.play(model.id, "こんにちは。")
        advanceTimeBy(30)
        assertEquals(2, model.warms)
        assertFalse(controller.state.value.results.getValue(model.id).readyAtTap)
        controller.close()
        runCurrent()
        assertEquals(2, model.closes)
    }

    private fun TestScope.controller(vararg models: TestModel): VoiceAuditionController {
        val dispatcher = StandardTestDispatcher(testScheduler)
        return VoiceAuditionController(
            scope = this,
            loadModels = { models.map(TestModel::option) },
            playPcm = { chunks, started ->
                for (chunk in chunks) {
                    assertEquals(0.25f, chunk.single(), 0f)
                    delay(3)
                    started.complete(testScheduler.currentTime)
                }
            },
            clock = { testScheduler.currentTime },
            synthesisDispatcher = dispatcher,
            playbackDispatcher = dispatcher,
        )
    }

    private class TestModel(
        val id: String,
        val warmMs: Long = 0L,
        val beforeClose: suspend () -> Unit = {},
    ) {
        var opens = 0
        var warms = 0
        var cancels = 0
        var closes = 0

        val option = VoiceAuditionModel(id, id, "", null, open = {
            opens++
            object : LamiResidentPcmSession {
                override suspend fun prewarm() {
                    warms++
                    delay(warmMs)
                }

                override suspend fun synthesize(text: String): FloatArray {
                    delay(10)
                    return floatArrayOf(0.25f)
                }

                override fun cancel() {
                    cancels++
                }

                override suspend fun close() {
                    withContext(NonCancellable) {
                        beforeClose()
                        closes++
                    }
                }
            }
        })
    }
}
