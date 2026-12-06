package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.os.SystemClock
import android.util.Log
import io.github.ninbyo02.lami.laya.LayaChatTrial
import io.github.ninbyo02.lami.laya.LayaWeatherTrialMode

internal data class LayaWeatherTurn(
    val chatId: Int?,
    val draft: String,
    val prompt: String,
    val previousReplyId: Int?,
    val legacyRequest: LocalWeatherRequest?,
    val validatedRequest: LocalWeatherRequest?,
)

internal data class LayaWeatherTurnDecision(val turn: LayaWeatherTurn, val wantsForecast: Boolean?)

internal fun eligibleLayaWeatherRequest(request: LocalWeatherRequest?): Boolean =
    request?.place != null && request.dayOffset in 0..2

internal fun confirmedLayaWeatherRequest(
    legacyRequest: LocalWeatherRequest?,
    validatedRequest: LocalWeatherRequest?,
    wantsForecast: Boolean?,
): LocalWeatherRequest? = when {
    validatedRequest == null -> null
    wantsForecast == true -> validatedRequest
    wantsForecast == false -> null
    else -> legacyRequest
}

internal suspend fun observeLayaWeatherTurn(
    context: Context,
    turn: LayaWeatherTurn,
    mode: LayaWeatherTrialMode,
): LayaWeatherTurnDecision {
    val start = SystemClock.elapsedRealtime()
    val wantsForecast = LayaChatTrial.classifyWeather(context, turn.prompt)
    val eligible = eligibleLayaWeatherRequest(turn.validatedRequest)
    val result = if (eligible) {
        confirmedLayaWeatherRequest(turn.legacyRequest, turn.validatedRequest, wantsForecast)
    } else {
        turn.legacyRequest.takeIf { turn.validatedRequest != null }
    }
    Log.i(
        "LayaWeatherTrial",
        "mode=$mode weather=$wantsForecast legacy=${turn.legacyRequest != null} " +
            "arguments=${turn.validatedRequest != null} named_trial_eligible=$eligible " +
            "would_lookup=${result != null && result.dayOffset >= 0} " +
            "elapsed_ms=${SystemClock.elapsedRealtime() - start}",
    )
    return LayaWeatherTurnDecision(turn, wantsForecast)
}
