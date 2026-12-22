package io.github.ninbyo02.lami.viewmodels

import io.github.ninbyo02.lami.UiState
import org.junit.Assert.assertEquals
import org.junit.Test

class LamiAnimationStatusMapperTest {

    @Test
    fun `uses speaking while TTS plays during inference`() {
        val result = mapToAnimationLamiStatus(
            lamiState = LamiState.Thinking,
            uiState = UiState.Streaming("Part of the reply"),
            selectedModel = "llama3",
            isTtsPlaying = true,
            previousStatus = LamiAnimationStatus.Thinking,
        )

        assertEquals(LamiAnimationStatus.Speaking, result)
    }

    @Test
    fun `keeps thinking while reply text arrives without playback`() {
        val result = mapToAnimationLamiStatus(
            lamiState = LamiState.Speaking(120),
            uiState = UiState.Streaming("Part of the reply"),
            selectedModel = "llama3",
            previousStatus = LamiAnimationStatus.Ready,
        )

        assertEquals(LamiAnimationStatus.Thinking, result)
    }

    @Test
    fun `returns connecting when loading`() {
        val result = mapToAnimationLamiStatus(
            lamiState = LamiState.Thinking,
            uiState = UiState.Loading,
            selectedModel = "llama3",
        )

        assertEquals(LamiStatus.CONNECTING, result)
    }

    @Test
    fun `returns thinking after Ollama reasoning tokens arrive`() {
        val result = mapToAnimationLamiStatus(
            lamiState = LamiState.Thinking,
            uiState = UiState.Thinking(receivedCharacters = 120, receivedChunks = 8),
            selectedModel = "qwen3.8:27b",
        )

        assertEquals(LamiStatus.THINKING, result)
    }

    @Test
    fun `active inference controls the avatar when the selected model disappears`() {
        assertEquals(LamiStatus.CONNECTING, mapToAnimationLamiStatus(
            lamiState = LamiState.Thinking,
            uiState = UiState.Loading,
            selectedModel = null,
        ))
        assertEquals(LamiStatus.THINKING, mapToAnimationLamiStatus(
            lamiState = LamiState.Thinking,
            uiState = UiState.Thinking(receivedCharacters = 120, receivedChunks = 8),
            selectedModel = null,
        ))
        assertEquals(LamiStatus.THINKING, mapToAnimationLamiStatus(
            lamiState = LamiState.Speaking(12),
            uiState = UiState.Streaming("Partial text"),
            selectedModel = null,
        ))
    }

    @Test
    fun `returns error when uiState has non network error`() {
        val result = mapToAnimationLamiStatus(
            lamiState = LamiState.Idle,
            uiState = UiState.Error("validation failed"),
            selectedModel = "llama3",
        )

        assertEquals(LamiStatus.ERROR, result)
    }

    @Test
    fun `returns offline when selection missing`() {
        val result = mapToAnimationLamiStatus(
            lamiState = LamiState.Idle,
            uiState = UiState.Success("ok"),
            selectedModel = null,
        )

        assertEquals(LamiStatus.OFFLINE, result)
    }

    @Test
    fun `returns ready on normal path`() {
        val result = mapToAnimationLamiStatus(
            lamiState = LamiState.Idle,
            uiState = UiState.Success("ok"),
            selectedModel = "llama3",
        )

        assertEquals(LamiStatus.READY, result)
    }
}
