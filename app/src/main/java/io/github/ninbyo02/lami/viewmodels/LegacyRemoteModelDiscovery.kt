package io.github.ninbyo02.lami.viewmodels

import java.io.IOException
import kotlinx.coroutines.CancellationException

data class RemoteModelsResult(
    val models: List<ModelInfo>,
    val provider: RemoteProvider,
)

internal fun remoteProviderCandidates(preferredProvider: RemoteProvider): List<RemoteProvider> =
    listOf(
        preferredProvider,
        RemoteProvider.LEMONADE,
        RemoteProvider.OLLAMA,
        RemoteProvider.OPENAI_COMPATIBLE,
    ).distinct()

internal fun discoverRemoteModels(
    preferredProvider: RemoteProvider,
    fetchModels: (RemoteProvider) -> List<ModelInfo>,
): RemoteModelsResult {
    val failures = mutableListOf<String>()
    remoteProviderCandidates(preferredProvider).forEach { candidate ->
        try {
            return RemoteModelsResult(
                models = fetchModels(candidate),
                provider = candidate,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val detail = Regex("""HTTP \d+""")
                .find(error.message.orEmpty())
                ?.value
                ?: error::class.simpleName
                ?: "unknown error"
            failures += "${candidate.displayName}: $detail"
        }
    }
    throw IOException(
        "モデルAPI形式を自動判定できませんでした (${failures.joinToString()})",
    )
}
