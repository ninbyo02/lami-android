package io.github.ninbyo02.lami.tts

import android.content.Context
import java.io.File

private const val KOKORO_MODEL_PATH = "local_models/tts_audition/kokoro"
private const val DEFAULT_VARIANT = "stage17"
private const val STAGE_17_IDENTITY = "a683bb7e2b1b726ff28e04ad7b67047bf9d4e6182d5f96b3c5f32fb3608c6199"
private val KOKORO_VARIANT_ID = Regex("[a-z0-9][a-z0-9_-]{0,47}")

internal fun kokoroAuditionModels(context: Context): List<VoiceAuditionModel> {
    val directory = context.filesDir.resolve(KOKORO_MODEL_PATH).canonicalFile
    val additional = directory.listFiles().orEmpty().asSequence()
        .filter { it.name != DEFAULT_VARIANT && it.name != "stage16" && KOKORO_VARIANT_ID.matches(it.name) }
        .filter { it.isDirectory && it.canonicalFile == it && it.resolve("manifest.json").isFile }
        .sortedBy { it.name }
        .toList()
    return (listOf(directory.resolve(DEFAULT_VARIANT)) + additional).map(::kokoroAuditionModel)
}

private fun kokoroAuditionModel(directory: File): VoiceAuditionModel {
    val variant = directory.name
    val result = runCatching {
        require(directory.canonicalFile == directory) { "Kokoroの音声モデルの配置が不正です。" }
        LamiKokoroScratchBundle.read(directory)
    }
    val bundle = result.getOrNull()
    val failure = result.exceptionOrNull()
    val unavailableReason = when {
        failure != null -> (failure as? IllegalArgumentException)?.message
            ?: "Kokoroの音声モデルを確認できませんでした。"
        !LamiKokoroScratchNative.available -> "この端末でKokoroの音声エンジンを起動できません。"
        else -> null
    }
    val label = when {
        variant == DEFAULT_VARIANT -> "Kokoro 日本語・Stage 17"
        bundle?.diagnosticOnly == true -> "Kokoro 日本語・診断候補（$variant）"
        else -> "Kokoro 日本語（$variant）"
    }
    val detail = when {
        bundle?.identity == STAGE_17_IDENTITY -> "周期音を抑えた再学習版です。CPUで合成します。"
        bundle?.diagnosticOnly == true -> "発音や合成品質を評価する診断用モデルです。CPUで合成します。"
        else -> "日本語の試聴モデルです。CPUで合成します。"
    }
    return VoiceAuditionModel(
        id = "kokoro-$variant",
        label = label,
        detail = detail,
        unavailableReason = unavailableReason,
        open = { LamiKokoroScratchSession(result.getOrThrow()) },
        splitText = VoiceAuditionTextChunks::split,
    )
}
