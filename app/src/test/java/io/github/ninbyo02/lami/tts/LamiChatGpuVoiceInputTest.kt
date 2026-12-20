package io.github.ninbyo02.lami.tts

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalCoroutinesApi::class)
class LamiChatGpuVoiceInputTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setMain() = Dispatchers.setMain(dispatcher)
    @After fun resetMain() = Dispatchers.resetMain()

    @Test fun repeatedMicrophonePreparationKeepsTheGpuSessionUntilIdleRelease() = runTest(dispatcher) {
        val modelId = LamiSupertonicGpuBundle.MODEL_ID
        var opened = 0
        var closed = 0
        val voice = LamiSelectedVoiceEngine(MutableStateFlow(modelId), create = {
            LamiChatModelVoiceEngine(
                RuntimeEnvironment.getApplication(), modelId,
                fallback = { error("The GPU test voice is available") },
                resolveModel = {
                    VoiceAuditionModel(modelId, "Fixture", "", null, open = {
                        opened++
                        object : LamiResidentPcmSession, LamiGpuExperimentSession {
                            override val gpuPreparationState = 1
                            override suspend fun refreshGpuPreparation() = Unit
                            override suspend fun releaseGpuMemory() = Unit
                            override suspend fun synthesize(text: String): FloatArray =
                                error("Microphone preparation must not synthesize audio")
                            override suspend fun close() { closed++ }
                        }
                    })
                },
                idleRetentionMillis = chatVoiceIdleRetentionMillis(modelId),
                playPcm = { _, _ -> error("Microphone preparation must not play audio") },
                captureFactory = { _, _ -> null },
            )
        }, dispatcher = dispatcher)
        try {
            voice.prepareForReply()
            runCurrent()
            assertEquals(1, opened)

            repeat(3) {
                voice.stopForNewReply()
                voice.stopForVoiceInput()
                assertFalse(voice.isSpeaking.value)
                assertEquals("Voice input must retain the prepared GPU model", 0, closed)

                voice.prepareForReply()
                runCurrent()
                assertEquals("The next reply must reuse the same GPU session", 1, opened)
            }

            voice.releaseIdlePreparedModel()
            runCurrent()
            assertEquals("Idle release must still close the GPU model", 1, closed)
        } finally {
            voice.shutdownAndAwait()
        }
    }
}
