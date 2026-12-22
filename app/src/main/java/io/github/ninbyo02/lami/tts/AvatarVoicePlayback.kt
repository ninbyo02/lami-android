package io.github.ninbyo02.lami.tts

import android.content.Context
import android.util.Log
import io.github.ninbyo02.lami.sprite.LamiSpriteSheetRepository

/** Enable acoustic vowel analysis for an applied sheet with confirmed vowel shapes and permitted frames. */
internal fun createAvatarVoicePlayback(context: Context): LiveVoicePlayback {
    val app = context.applicationContext
    val model by lazy {
        runCatching { JapaneseVowelModel.read(app.assets.open(JapaneseVowelModel.ASSET_PATH)) }
            .onFailure { Log.w("AvatarVoicePlayback", "Vowel classifier unavailable", it) }
            .getOrNull()
    }
    return LiveVoicePlayback {
        val sheet = LamiSpriteSheetRepository.cachedData()
        val frames = sheet?.config?.effectiveMouthFrames(sheet.isOverride)
        if (frames?.activeVowels != null && !frames.permittedFrames.isNullOrEmpty()) model else null
    }
}
