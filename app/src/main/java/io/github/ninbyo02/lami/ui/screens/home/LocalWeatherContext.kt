package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal val LocalWeatherRequest?.needsWeatherLocation: Boolean
    get() = this != null && place == null && dayOffset in 0..2

internal class LocalWeatherContext(
    private val request: LocalWeatherRequest,
    private val userPrompt: String,
    private val receivedAt: Instant = Instant.now(),
    private val deviceTimeZone: ZoneId = ZoneId.systemDefault(),
    private val lookup: suspend () -> LocalWeatherToolResult,
) {
    constructor(context: Context, request: LocalWeatherRequest, userPrompt: String) : this(request, userPrompt, lookup = {
        LocalWeatherTool.execute(
            request = request,
            location = { localWeatherLocation(context) },
            isNetworkAvailable = { hasWeatherNetwork(context) },
        )
    })

    private val mutex = Mutex()
    @Volatile private var result: LocalWeatherToolResult? = null

    suspend fun note(): String {
        val outcome = mutex.withLock { result ?: lookup().also { result = it } }
        return if (outcome is LocalWeatherToolResult.Success) {
            val forecast = outcome.forecast
            buildString {
                appendLine("天気ツール ${LocalWeatherTool.NAME} が取得した予報です。ユーザーの質問と希望する文体に合わせて自然に答えてください。")
                append(localWeatherPromptInstructions(forecast, userPrompt))
                appendLine("今回の予報の出典は${forecast.sourceLabel}です。")
                forecast.publicationTimeLabel?.let { appendLine("今回の予報の発表時刻は${it}です。") }
                appendLine("この回答の末尾にはアプリが出典と確認できた発表時刻を表示します。本文では繰り返さないでください。")
            }
        } else {
            "天気ツール ${LocalWeatherTool.NAME} は予報を取得していません。\n" +
                localWeatherFailureModelInstruction(checkNotNull(outcome.failureKind))
        }
    }

    fun finalReply(reply: String): String {
        val outcome = result ?: return reply
        if (outcome !is LocalWeatherToolResult.Success) {
            return localWeatherFailureReply(checkNotNull(outcome.failureKind), reply, request)
        }
        val forecast = outcome.forecast
        val corrected = groundedLocalWeatherReply(reply, forecast, request, userPrompt)
        return buildString {
            append(corrected)
            forecast.publicationTimeLabel?.let { append("\n\n最新の発表は${it}です。") }
            if (forecast.sourceUrl !in corrected || forecast.sourceLabel !in corrected) {
                append("\n\n出典: [${forecast.sourceLabel}](${forecast.sourceUrl}) の予報を要約")
            }
            if (outcome.usedLastKnownLocation) append("\n地域の判定には端末の直近の位置情報を使用しました。")
        }
    }

    fun knownFailureReply(): String? = result?.failureKind?.let { localWeatherFailureReply(it, "", request) }

    fun turnMemory(): LocalWeatherTurnMemory? = when (val outcome = result) {
        is LocalWeatherToolResult.Success -> {
            val forecast = outcome.forecast
            val place = request.place ?: forecast.place.takeUnless {
                it == "現在地周辺" || it == "直近の取得地点周辺"
            }
            place?.let { LocalWeatherTurnMemory(it, forecast.date, forecast.timeZone) }
        }
        LocalWeatherToolResult.NeedsLocation -> {
            val date = request.targetDate ?: receivedAt.atZone(deviceTimeZone).toLocalDate().plusDays(request.dayOffset.toLong())
            LocalWeatherTurnMemory(null, date, deviceTimeZone, awaitingPlace = true)
        }
        else -> null
    }
}

private val FORECAST_PUBLICATION_TIME = DateTimeFormatter.ofPattern("uuuu年M月d日H時mm分", Locale.JAPAN)

private val LocalWeatherForecast.publicationTimeLabel: String?
    get() = issuedAt?.atZoneSameInstant(timeZone)?.format(FORECAST_PUBLICATION_TIME)

private val LocalWeatherToolResult.failureKind: LocalWeatherFailureKind?
    get() = when (this) {
        is LocalWeatherToolResult.Success -> null
        LocalWeatherToolResult.Offline -> LocalWeatherFailureKind.OFFLINE
        LocalWeatherToolResult.NeedsLocation -> LocalWeatherFailureKind.LOCATION_REQUIRED
        LocalWeatherToolResult.Unavailable -> LocalWeatherFailureKind.FORECAST_UNAVAILABLE
        LocalWeatherToolResult.UnsupportedDate -> LocalWeatherFailureKind.UNSUPPORTED_DATE
    }

internal suspend fun LocalWeatherContext?.addToPrompt(prompt: String): String =
    if (this == null) prompt else "${note()}\n\n$prompt"

internal fun LocalWeatherContext?.finalWeatherReply(reply: String): String =
    this?.finalReply(reply) ?: reply

// Weather responses are displayed and read after validating the full reply.
internal fun LocalWeatherContext?.partialWeatherReply(reply: String): String =
    if (this == null) reply else ""
