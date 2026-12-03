package io.github.ninbyo02.lami.ui.screens.home

internal enum class LocalWeatherFailureKind(
    val statusText: String,
    val reason: String,
    val fallbackMessage: String,
    val suggestedAction: String,
) {
    OFFLINE(
        "取得状況　オフライン",
        "端末がオフラインのため、天気予報を取得できませんでした。",
        "インターネット接続を確認して、もう一度お試しください。",
        "インターネット接続を確認して再試行するよう案内してください",
    ),
    LOCATION_REQUIRED(
        "取得状況　地域の指定が必要",
        "地域が未指定で、端末の現在地を取得できませんでした。",
        "天気を知りたい市区町村名を教えてください。",
        "予報を知りたい市区町村名を尋ねてください",
    ),
    FORECAST_UNAVAILABLE(
        "取得状況　取得できず",
        "指定された地域・日の天気予報を取得できませんでした。",
        "地域名を確認して、もう一度お試しください。",
        "地域を確認するか、時間をおいて再試行するよう案内してください",
    ),
    UNSUPPORTED_DATE(
        "取得状況　指定日は対象外",
        "指定日の天気予報は取得対象外です。",
        "今日・明日・明後日から選んでください。",
        "今日・明日・明後日から選ぶよう案内してください",
    ),
}

internal fun localWeatherFailureModelInstruction(kind: LocalWeatherFailureKind): String =
    "${kind.reason}\n取得状況はアプリが表示します。${kind.suggestedAction}。" +
        "次にできることだけを、会話と同じ言語・口調で一文にしてください。" +
        "天気の予想、気温、降水確率、原因の推測、リンクは含めないでください。"

internal fun localWeatherFailureReply(
    kind: LocalWeatherFailureKind,
    modelReply: String,
    request: LocalWeatherRequest? = null,
): String {
    val modelText = modelReply.trim()
    val body = kind.acceptedBody(modelText, request) ?: "${kind.reason}${kind.fallbackMessage}"
    return "${kind.statusText}\n\n$body"
}

private fun LocalWeatherFailureKind.acceptedBody(text: String, request: LocalWeatherRequest?): String? {
    if (text.length !in 1..180) return null
    val sentences = SENTENCE_SEPARATOR.split(text).map(String::trim).filter(String::isNotEmpty)
    val acknowledgment = when (this) {
        LocalWeatherFailureKind.OFFLINE -> OFFLINE_ACKNOWLEDGMENT
        LocalWeatherFailureKind.LOCATION_REQUIRED -> LOCATION_ACKNOWLEDGMENT
        LocalWeatherFailureKind.FORECAST_UNAVAILABLE -> FORECAST_ACKNOWLEDGMENT
        LocalWeatherFailureKind.UNSUPPORTED_DATE -> DATE_ACKNOWLEDGMENT
    }
    val action = when (this) {
        LocalWeatherFailureKind.OFFLINE -> OFFLINE_ACTION
        LocalWeatherFailureKind.LOCATION_REQUIRED -> LOCATION_ACTION
        LocalWeatherFailureKind.FORECAST_UNAVAILABLE -> FORECAST_ACTION
        LocalWeatherFailureKind.UNSUPPORTED_DATE -> DATE_ACTION
    }
    val first = sentences.firstOrNull() ?: return null
    val isAcknowledgment = acknowledgment.matches(first) ||
        (this == LocalWeatherFailureKind.OFFLINE && request != null && request.matchesOfflineAcknowledgment(first))
    return when {
        sentences.size == 1 && action.matches(first) -> text
        sentences.size == 1 && isAcknowledgment ->
            if (this == LocalWeatherFailureKind.LOCATION_REQUIRED) "$text\n$fallbackMessage" else text
        sentences.size == 2 && isAcknowledgment && action.matches(sentences[1]) -> text
        else -> null
    }
}

private fun LocalWeatherRequest.matchesOfflineAcknowledgment(sentence: String): Boolean {
    val detailed = REQUEST_OFFLINE_ACKNOWLEDGMENT.matchEntire(sentence)
    val day = if (detailed != null) {
        val (mentionedPlace, mentionedDay) = detailed.destructured
        if (mentionedPlace.isNotEmpty() && mentionedPlace != place) return false
        mentionedDay
    } else {
        RELATIVE_DAY_OFFLINE_ACKNOWLEDGMENT.matchEntire(sentence)?.groupValues?.get(1) ?: return false
    }
    val mentionedOffset = when (day) {
        "今日", "きょう" -> 0
        "明日", "あした" -> 1
        else -> 2
    }
    return dayOffset == mentionedOffset
}

private const val POLITE_PREFIX = "(?:お手数ですが[、, ]*|すみませんが[、, ]*)?"
private const val FAILED = "(?:できませんでした|できません|できていません|できなかった(?:よ)?)"
private const val CITY = "(?:市区町村(?:名)?|地域(?:名)?|都市(?:名)?|都道府県(?:名)?)"
private const val RETRY = "(?:もう一度|再度)?(?:お試しください|試してください|お試しいただけますか)"
private const val CASUAL_RETRY = "(?:もう一度|再度|また)(?:聞いて(?:ね|ください)|試して(?:みて)?(?:ね|ください)|試してみよう)"
private const val DAYS = "今日[・、／/と ]+明日[・、／/と ]+明後日"
private const val RELATIVE_DAY = "今日|きょう|明日|あした|明後日|あさって"
private val SENTENCE_SEPARATOR = Regex("""[。.!！？?\r\n]+""")

private val REQUEST_OFFLINE_ACKNOWLEDGMENT = Regex(
    """今は(?:通信できない|ネットにつながっていない)から[、 ]*(?:([^、,:：「」『』]+?)の)?""" +
        """($RELATIVE_DAY)の(?:天気)?予報(?:は|を)(?:確認|取得)$FAILED""",
)
private val RELATIVE_DAY_OFFLINE_ACKNOWLEDGMENT = Regex(
    """($RELATIVE_DAY)(?:は(?:天気)?予報が|の(?:天気)?予報が)(?:取れなかった|取得できなかった)""" +
        """(?:から|ので)[、 ]*(?:分からない|わからない)(?:よ|の|です)?""",
)
private val OFFLINE_ACKNOWLEDGMENT = failureSentence(
    """端末がオフライン(?:です|のため[、 ]*天気予報を取得$FAILED)""" +
        """|インターネットに接続されていません|今は(?:通信できない|ネットにつながっていない)(?:よ|です)?""",
    """(?:your |the )?device is offline|there is no internet connection""",
)
private val LOCATION_ACKNOWLEDGMENT = failureSentence(
    """(?:端末の)?現在地(?:を取得|を確認|が特定)$FAILED|地域が未指定です""",
    """(?:i )?could not (?:get|determine|find) your (?:current )?location""",
)
private val FORECAST_ACKNOWLEDGMENT = failureSentence(
    """(?:指定(?:した|された)地域(?:・日)?の)?(?:天気(?:予報)?|予報)(?:を|が)(?:取得|確認)$FAILED""",
    """i (?:could not|couldn't|cannot|can't) (?:fetch|get|retrieve|check) (?:the )?(?:weather )?forecast""",
)
private val DATE_ACKNOWLEDGMENT = failureSentence(
    """取得できる予報は${DAYS}(?:だけ)?です|指定日の(?:天気データ|予報)はありません""",
    """(?:the )?forecast is available only for today, tomorrow,? and the day after tomorrow""",
)
private val OFFLINE_ACTION = failureSentence(
    """(?:インターネット|ネットワーク)接続を(?:ご)?確認(?:ください|してください|して(?:から)?[、 ]*(?:$RETRY|$CASUAL_RETRY))""" +
        """|(?:(?:ネット|インターネット)に(?:つながったら|接続できたら)|接続が(?:戻ったら|回復したら))[、 ]*(?:$RETRY|$CASUAL_RETRY)""",
    """(?:please )?check your internet connection(?: and (?:try again|retry))?""",
)
private val LOCATION_ACTION = failureSentence(
    """(?:天気(?:予報)?を(?:知りたい|確認したい|調べたい)|お住まいの)?$CITY(?:[（(]市区町村名[）)])?""" +
        """を(?:教えてください|教えていただけますか|教えてもらえますか|教えてね|指定してください)""" +
        """|ど(?:の|ちらの)${CITY}の天気(?:予報)?(?:を(?:知りたい(?:ですか)?|お調べしましょうか)|をご希望ですか)""",
    """(?:please )?tell me (?:which|what) (?:city|town|region|area)(?: to check)?""" +
        """|(?:which|what) (?:city|town|region|area) (?:would you like the forecast for|should i check)""",
)
private val FORECAST_ACTION = failureSentence(
    """(?:(?:時間をおいて|しばらく(?:してから|待って)|${CITY}を確認して(?:から)?)[、 ]*)?$RETRY""" +
        """|時間をおいて[、 ]*また聞いてね""",
    """(?:please )?(?:check the (?:city|location|region) and )?try again(?: later)?""",
)
private val DATE_ACTION = failureSentence(
    """${DAYS}(?:の中)?から(?:選んでください|選んでいただけますか|ご指定ください)""",
    """(?:please )?choose (?:from )?today, tomorrow,? (?:or|and) the day after tomorrow""",
)

private fun failureSentence(japanese: String, english: String): Regex =
    Regex("$POLITE_PREFIX(?:$japanese)|(?:$english)", RegexOption.IGNORE_CASE)
