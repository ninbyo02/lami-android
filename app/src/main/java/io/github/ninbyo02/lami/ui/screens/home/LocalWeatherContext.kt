package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import androidx.compose.runtime.staticCompositionLocalOf
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal val LocalWeatherRequest?.needsWeatherLocation: Boolean
    get() = this != null && !publicationOnly && place == null && dayOffset in 0..2

internal fun interface LocalWeatherLookup {
    suspend fun forecast(request: LocalWeatherRequest): LocalWeatherToolResult
}

internal val LocalWeatherLookupOverride = staticCompositionLocalOf<LocalWeatherLookup?> { null }

internal class LocalWeatherContext(
    private val request: LocalWeatherRequest,
    private val userPrompt: String,
    private val receivedAt: Instant = Instant.now(),
    private val deviceTimeZone: ZoneId = ZoneId.systemDefault(),
    private val now: () -> Instant = Instant::now,
    private val lookup: suspend () -> LocalWeatherToolResult,
) {
    constructor(context: Context, request: LocalWeatherRequest, userPrompt: String, lookupOverride: LocalWeatherLookup?) : this(
        request, userPrompt, lookup = {
            lookupOverride?.forecast(request) ?: LocalWeatherTool.execute(
                request = request,
                location = { localWeatherLocation(context) },
                isNetworkAvailable = { hasWeatherNetwork(context) },
            )
        },
    )

    private val mutex = Mutex()
    private data class CheckedForecast(val outcome: LocalWeatherToolResult, val checkedAt: Instant)
    @Volatile private var result: CheckedForecast? = null

    suspend fun note(): String {
        if (request.publicationOnly) return previousPublicationReply()
        val checked = mutex.withLock { result ?: CheckedForecast(lookup(), now()).also { result = it } }
        val outcome = checked.outcome
        return if (outcome is LocalWeatherToolResult.Success) {
            val forecast = outcome.forecast
            buildString {
                appendLine("天気ツール ${LocalWeatherTool.NAME} が取得した予報です。ユーザーの質問と希望する文体に合わせて自然に答えてください。")
                append(localWeatherPromptInstructions(forecast, userPrompt))
                appendLine("今回の予報の出典は${forecast.sourceLabel}です。")
                forecast.publicationTimes.label(forecast.timeZone)?.let { appendLine("今回の予報の発表時刻は${it}です。") }
                appendLine("出典、発表時刻、確認時刻と鮮度の判定はアプリが表示します。本文では予報の鮮度を推測しないでください。")
            }
        } else {
            "天気ツール ${LocalWeatherTool.NAME} は予報を取得していません。\n" +
                localWeatherFailureModelInstruction(checkNotNull(outcome.failureKind))
        }
    }

    fun finalReply(reply: String): String {
        if (request.publicationOnly) return previousPublicationReply()
        val checked = result ?: return reply
        val outcome = checked.outcome
        if (outcome !is LocalWeatherToolResult.Success) {
            val previous = request.previousForecast
            val priorTime = previous?.publicationTimes?.label(previous.timeZone)
            val failure = localWeatherFailureReply(checkNotNull(outcome.failureKind), reply, request)
            return if (previous == null) failure else buildString {
                append("最新の予報は確認できませんでした。")
                priorTime?.let { append("前の回答で使った予報は${it}発表です。") }
                append("\n\n")
                append(failure)
            }
        }
        val forecast = outcome.forecast
        val wording = reply.takeUnless { WEATHER_FRESHNESS_CLAIM.containsMatchIn(it) }.orEmpty()
        val corrected = groundedLocalWeatherReply(wording, forecast, request, userPrompt)
        return buildString {
            val current = forecast.jmaReports.isNotEmpty() && forecast.jmaReports.all { it.isCurrentAt(checked.checkedAt) }
            if (!current) append("最新の予報かは確認できませんでした。取得できた予報をお伝えします。\n\n")
            append(corrected)
            val publication = forecast.publicationTimes.label(forecast.timeZone)
            append(if (publication == null) "\n\n発表時刻は確認できませんでした。" else "\n\n発表時刻は${publication}です。")
            append("確認時刻は${checked.checkedAt.label(forecast.timeZone)}です。")
            if (forecast.sourceUrl !in corrected || forecast.sourceLabel !in corrected) {
                append("\n\n出典: [${forecast.sourceLabel}](${forecast.sourceUrl}) の予報を要約")
            }
            if (outcome.usedLastKnownLocation) append("\n地域の判定には端末の直近の位置情報を使用しました。")
        }
    }

    fun knownFailureReply(): String? = result?.outcome?.failureKind?.let { finalReply("") }

    fun turnMemory(): LocalWeatherTurnMemory? {
        if (request.publicationOnly) return request.previousForecast
        val checked = result ?: return null
        return when (val outcome = checked.outcome) {
            is LocalWeatherToolResult.Success -> {
                val forecast = outcome.forecast
                val place = request.place ?: forecast.place.takeUnless {
                    it == "現在地周辺" || it == "直近の取得地点周辺"
                }
                place?.let {
                    LocalWeatherTurnMemory(it, forecast.date, forecast.timeZone, publicationTimes = forecast.publicationTimes,
                        checkedAt = checked.checkedAt)
                }
            }
            LocalWeatherToolResult.NeedsLocation -> {
                val date = request.targetDate ?: receivedAt.atZone(deviceTimeZone).toLocalDate().plusDays(request.dayOffset.toLong())
                LocalWeatherTurnMemory(null, date, deviceTimeZone, awaitingPlace = true)
            }
            else -> request.previousForecast
        }
    }

    private fun previousPublicationReply(): String {
        val previous = checkNotNull(request.previousForecast)
        return buildString {
            val publication = previous.publicationTimes.label(previous.timeZone)
            append(if (publication == null) "前の回答で使った予報の発表時刻は確認できませんでした。"
                else "前の回答で使った予報は${publication}発表です。")
            previous.checkedAt?.let { append("確認時刻は${it.label(previous.timeZone)}です。") }
        }
    }
}

private val FORECAST_PUBLICATION_TIME = DateTimeFormatter.ofPattern("uuuu年M月d日H時mm分", Locale.JAPAN)
private val WEATHER_FRESHNESS_CLAIM = Regex(
    """最新|古い(?:データ|情報|予報)|(?:データ|情報|予報)(?:が|は)古い|発表時刻|\b(?:latest|stale|outdated|up[- ]to[- ]date)\b""",
    RegexOption.IGNORE_CASE,
)

private val LocalWeatherForecast.publicationTimes: List<OffsetDateTime>
    get() = (jmaReports.mapNotNull { it.issuedAt } + listOfNotNull(issuedAt))
        .distinctBy(OffsetDateTime::toInstant).sortedBy(OffsetDateTime::toInstant)

private fun List<OffsetDateTime>.label(zone: ZoneId): String? = takeIf { it.isNotEmpty() }
    ?.joinToString("、") { it.toInstant().label(zone) }

private fun Instant.label(zone: ZoneId): String = atZone(zone).format(FORECAST_PUBLICATION_TIME)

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
