package io.github.ninbyo02.lami


sealed interface UiState {

    object Initial : UiState

    object Loading : UiState

    data class Thinking(
        val receivedCharacters: Int,
        val receivedChunks: Int,
    ) : UiState

    data class Streaming(
        val partialText: String,
        val isCodex: Boolean = false,
        val codexSpeechText: String? = null,
    ) : UiState

    data class Success(
        val outputText: String,
        val codexReport: String? = null,
        val codexSpeechText: String? = null,
        val codexHtmlManifest: String? = null,
        val originalResponse: String? = null,
        val localWeatherMemory: String? = null,
        val preserveMarkdown: Boolean = false,
    ) : UiState

    data class Error(val errorMessage: String) : UiState

    data class ModelsLoaded(val models: List<String>) : UiState
}
