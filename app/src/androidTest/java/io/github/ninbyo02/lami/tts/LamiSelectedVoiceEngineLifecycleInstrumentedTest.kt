package io.github.ninbyo02.lami.tts

import androidx.test.platform.app.InstrumentationRegistry
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class LamiSelectedVoiceEngineLifecycleInstrumentedTest {
    @Test
    fun microphoneStopAndShutdownCompleteOnMainBeforeTheFirstSetting() = runBlocking {
        withContext(Dispatchers.Main.immediate) {
            val firstSelection = CompletableDeferred<String>()
            val collecting = CompletableDeferred<Unit>()
            val collectionStopped = CompletableDeferred<Unit>()
            val engine = LamiSelectedVoiceEngine(flow {
                collecting.complete(Unit)
                try {
                    emit(firstSelection.await())
                    awaitCancellation()
                } finally {
                    collectionStopped.complete(Unit)
                }
            }, create = { error("A voice must not be created while the setting is pending") })
            try {
                withTimeout(5_000) {
                    collecting.await()
                    engine.speakQueued("設定を待つ読み上げ。")
                    engine.stopForVoiceInput()
                    engine.shutdownAndAwait()
                    collectionStopped.await()
                    assertFalse(firstSelection.isCompleted)
                    assertFalse(engine.isSpeaking.value)
                }
            } finally {
                engine.shutdown()
                firstSelection.complete(ANDROID_VOICE_MODEL_ID)
                withContext(NonCancellable) { withTimeout(5_000) { engine.shutdownAndAwait() } }
            }
        }
    }

    @Test
    fun settingReadFailuresAllowTheAndroidTtsFallbackToBeReleasedOnMain() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withContext(Dispatchers.Main.immediate) {
            for (failure in listOf(IOException("settings read failed"), IllegalStateException("settings unavailable"))) {
                val created = CompletableDeferred<String>()
                val released = CompletableDeferred<Unit>()
                val engine = LamiSelectedVoiceEngine(flow { throw failure }, create = { modelId ->
                    val voice = AndroidTtsController(context)
                    created.complete(modelId)
                    object : LamiVoiceEngine by voice {
                        override suspend fun shutdownAndAwait() {
                            voice.shutdownAndAwait()
                            released.complete(Unit)
                        }
                    }
                })
                try {
                    withTimeout(5_000) {
                        assertEquals(ANDROID_VOICE_MODEL_ID, created.await())
                        engine.stopForVoiceInput()
                        released.await()
                        engine.shutdownAndAwait()
                        assertFalse(engine.isSpeaking.value)
                    }
                } finally {
                    withContext(NonCancellable) { withTimeout(5_000) { engine.shutdownAndAwait() } }
                }
            }
        }
    }
}
