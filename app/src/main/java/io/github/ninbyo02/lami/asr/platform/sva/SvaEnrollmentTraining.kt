package io.github.ninbyo02.lami.asr.platform.sva

import android.content.Context
import io.github.ninbyo02.lami.asr.foundation.wake.JapaneseWakeWord
import io.github.ninbyo02.lami.assistant.WakeWordStandby
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Keep the previous enrollment active until the new model has passed hardware validation. */
internal suspend fun trainSvaEnrollment(
    context: Context,
    phrase: JapaneseWakeWord,
    recordings: List<ShortArray>,
    retain: Boolean,
    initialEnrollment: Boolean,
    source: SvaLanguageSource = SvaWakeWordStore.languageSource(context),
): Int = withContext(Dispatchers.IO) {
    val enableAfter = initialEnrollment || SvaWakeWordStore.isEnabled(context)
    WakeWordStandby.withInteractiveMicrophone {
        SvaShellConnection.use(context) { connection ->
            connection.train(context, recordings, source).use { model ->
                SvaWakeWordStore.save(context, phrase, model, recordings.takeIf { retain })
                if (enableAfter && !SvaWakeWordStore.isEnabled(context)) SvaWakeWordStore.setEnabled(context, true)
                model.matchingScore
            }
        }
    }
}
