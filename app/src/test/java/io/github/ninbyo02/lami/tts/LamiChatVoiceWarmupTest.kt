package io.github.ninbyo02.lami.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LamiChatVoiceWarmupTest {
    @Test
    fun idleForegroundRealtimePreparesOnceWithoutAPlaybackRequest() {
        val fixture = Fixture()
        val state = ready()
        fixture.update(state)
        repeat(3) { fixture.update(state.copy()) }
        fixture.update(state.copy(speaking = true))
        fixture.update(state.copy(speaking = false))
        assertEquals(listOf("prepare:$QWEN_LAMI_REALTIME_VOICE_MODEL_ID"), fixture.events)
    }

    @Test
    fun fastLocalVoicesPrepareBeforeInferenceAndRetentionStaysScoped() {
        val eligibleOtherVoices = listOf(
            LamiSupertonicNpuBundle.CPU_MODEL_ID,
            LamiSupertonicNpuBundle.MODEL_ID,
        )
        val legacyVoices = listOf(
            ANDROID_VOICE_MODEL_ID,
            QWEN_LAMI_VOICE_MODEL_ID,
            QWEN_LAMI_GPU_VOICE_MODEL_ID,
            "unknown-voice",
        )
        for (voice in eligibleOtherVoices + legacyVoices) {
            val fixture = Fixture()
            val idle = ready().copy(selectedVoice = voice)
            fixture.update(idle)
            assertEquals(if (voice in eligibleOtherVoices) listOf("prepare:$voice") else emptyList<String>(), fixture.events)
            fixture.update(idle.copy(inferenceRunning = true))
            val expected = if (voice in eligibleOtherVoices) listOf("prepare:$voice", "prepare:$voice") else emptyList()
            assertEquals(expected, fixture.events)
            assertEquals(if (voice in eligibleOtherVoices) 120_000L else 0L, chatVoiceIdleRetentionMillis(voice))
        }
        assertEquals(120_000L, chatVoiceIdleRetentionMillis(QWEN_LAMI_REALTIME_VOICE_MODEL_ID))
    }

    @Test
    fun changingTheSelectedVoiceReleasesTheOldIntentAndPreparesTheNewVoice() {
        val fixture = Fixture()
        val initial = ready().copy(
            selectedVoice = LamiSupertonicNpuBundle.CPU_MODEL_ID,
            inferenceRunning = true,
        )
        fixture.update(initial)
        fixture.update(initial.copy(selectedVoice = QWEN_LAMI_REALTIME_VOICE_MODEL_ID))
        fixture.update(initial.copy(selectedVoice = QWEN_LAMI_VOICE_MODEL_ID))
        assertEquals(
            listOf(
                "prepare:${LamiSupertonicNpuBundle.CPU_MODEL_ID}",
                "release-idle",
                "prepare:$QWEN_LAMI_REALTIME_VOICE_MODEL_ID",
                "release-idle",
            ),
            fixture.events,
        )
    }

    @Test
    fun stoppedScreenReleasesAndResumeStartsFreshPreparation() {
        val fixture = Fixture()
        val state = ready()
        fixture.update(state)
        fixture.coordinator.onStopped()
        fixture.update(state.copy(resumed = false))
        assertEquals(listOf("prepare:$QWEN_LAMI_REALTIME_VOICE_MODEL_ID", "release-background"), fixture.events)
        fixture.update(state)
        assertEquals(
            listOf("prepare:$QWEN_LAMI_REALTIME_VOICE_MODEL_ID", "release-background",
                "prepare:$QWEN_LAMI_REALTIME_VOICE_MODEL_ID"),
            fixture.events,
        )
    }

    @Test
    fun disablingTtsOrEnteringLiveConversationReleasesUntilTheUserReturns() {
        val fixture = Fixture()
        val state = ready()
        fixture.update(state)
        fixture.update(state.copy(enabled = false))
        fixture.update(state.copy(enabled = false))
        fixture.update(state)
        fixture.update(state.copy(ordinaryChat = false))
        fixture.update(state.copy(ordinaryChat = false))
        fixture.update(state)
        assertEquals(
            listOf("prepare:$QWEN_LAMI_REALTIME_VOICE_MODEL_ID", "release-idle",
                "prepare:$QWEN_LAMI_REALTIME_VOICE_MODEL_ID", "release-idle",
                "prepare:$QWEN_LAMI_REALTIME_VOICE_MODEL_ID"),
            fixture.events,
        )
    }

    @Test
    fun speakingDefersPreparationAndIdleRetriesThePendingIntent() {
        val fixture = Fixture()
        val busy = ready().copy(speaking = true)
        fixture.update(busy)
        fixture.update(busy.copy(inferenceRunning = true))
        assertTrue(fixture.events.isEmpty())
        val idle = busy.copy(speaking = false, inferenceRunning = true)
        fixture.update(idle)
        fixture.update(idle)
        assertEquals(listOf("prepare:$QWEN_LAMI_REALTIME_VOICE_MODEL_ID"), fixture.events)
    }

    @Test
    fun memoryPressureBlocksAutomaticRewarmIncludingInitialPreferenceUntilSendOrResume() {
        // Includes pressure before the first composition and before its asynchronous preference.
        for (initialSelection in listOf<String?>(null, QWEN_LAMI_REALTIME_VOICE_MODEL_ID)) {
            val fixture = Fixture()
            fixture.coordinator.onMemoryPressure()
            val initial = ready().copy(selectedVoice = initialSelection)
            fixture.update(initial)
            val resolved = initial.copy(selectedVoice = QWEN_LAMI_REALTIME_VOICE_MODEL_ID)
            fixture.update(resolved)
            fixture.update(resolved.copy(speaking = true))
            fixture.update(resolved)
            assertEquals(0, fixture.prepareCount())
            assertTrue(fixture.events.first() == "release-idle")

            val sent = resolved.copy(inferenceRunning = true)
            fixture.update(sent)
            assertEquals(1, fixture.prepareCount())
            fixture.coordinator.onMemoryPressure()
            fixture.update(sent)
            fixture.update(sent.copy(speaking = true))
            fixture.update(sent.copy(speaking = false))
            assertEquals(1, fixture.prepareCount())

            fixture.coordinator.onStopped()
            fixture.update(sent.copy(resumed = false))
            fixture.update(sent.copy(resumed = true))
            assertEquals(2, fixture.prepareCount())
            assertTrue(fixture.events.contains("release-background"))
        }

        val deferred = Fixture()
        deferred.update(ready().copy(speaking = true))
        deferred.coordinator.onMemoryPressure()
        deferred.update(ready())
        assertEquals(0, deferred.prepareCount())
        deferred.update(ready().copy(inferenceRunning = true))
        assertEquals(1, deferred.prepareCount())

        // A normal initial null preference is readiness, and should still warm once it resolves.
        val unblocked = Fixture()
        unblocked.update(ready().copy(selectedVoice = null))
        unblocked.update(ready())
        assertEquals(1, unblocked.prepareCount())
    }

    @Test
    fun memoryPressureSurvivesInitialEnabledAndVoicePreferencesInEitherOrder() {
        for (arriveTogether in listOf(true, false)) {
            val fixture = Fixture()
            fixture.coordinator.onMemoryPressure()
            fixture.update(ready().copy(enabled = false, selectedVoice = null))
            if (!arriveTogether) {
                fixture.update(ready().copy(selectedVoice = null))
                assertEquals(0, fixture.prepareCount())
            }
            fixture.update(ready())
            fixture.update(ready().copy(speaking = true))
            fixture.update(ready())
            assertEquals(0, fixture.prepareCount())

            if (arriveTogether) {
                fixture.update(ready().copy(inferenceRunning = true))
            } else {
                fixture.coordinator.onStopped()
                fixture.update(ready().copy(resumed = false))
                fixture.update(ready())
            }
            assertEquals(1, fixture.prepareCount())
        }
    }

    @Test
    fun disposalPreventsFurtherPreparationReleaseAndLifecycleCallbacks() {
        val fixture = Fixture()
        fixture.update(ready())
        val before = fixture.events.toList()
        fixture.coordinator.dispose()
        fixture.coordinator.dispose()
        fixture.coordinator.onMemoryPressure()
        fixture.coordinator.onStopped()
        fixture.update(ready().copy(selectedVoice = ANDROID_VOICE_MODEL_ID, enabled = false))
        fixture.update(ready().copy(inferenceRunning = true))
        assertEquals(before, fixture.events)
    }

    private class Fixture {
        val events = mutableListOf<String>()
        private var selection: String? = null
        val coordinator = ChatVoiceWarmupCoordinator(
            prepare = { events += "prepare:$selection" },
            releaseIdle = { events += "release-idle" },
            releaseForBackground = { events += "release-background" },
        )
        fun update(state: ChatVoiceWarmupState) {
            selection = state.selectedVoice
            coordinator.update(state)
        }
        fun prepareCount() = events.count { it.startsWith("prepare:") }
    }

    private fun ready() = ChatVoiceWarmupState(
        enabled = true,
        selectedVoice = QWEN_LAMI_REALTIME_VOICE_MODEL_ID,
        ordinaryChat = true,
        resumed = true,
        inferenceRunning = false,
        speaking = false,
    )
}
