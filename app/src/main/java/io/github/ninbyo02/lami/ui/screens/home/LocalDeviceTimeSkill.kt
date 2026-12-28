package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.viewmodels.readDeviceClock
import java.time.Clock
import java.time.format.TextStyle
import java.util.Locale

internal fun localPromptWithDeviceTime(prompt: String, clock: Clock? = null): String =
    localPromptWithDeviceTime(prompt, clock, requestText = prompt)

internal fun localPromptWithDeviceTime(prompt: String, clock: Clock? = null, requestText: String): String {
    if (dateTimeRequests.none { it.containsMatchIn(requestText) }) return prompt

    val now = readDeviceClock(clock)
    val weekday = now.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.JAPAN)
    val date = "${now.year}年${now.monthValue}月${now.dayOfMonth}日（$weekday）"
    val time = "${now.hour}時${now.minute}分${now.second}秒"
    val offset = now.offset.id.takeUnless { it == "Z" }.orEmpty()
    return "端末の現在日時（実測）: $date$time（${now.zone.id}、UTC$offset）\n\n$prompt"
}

private val dateTimeRequests = listOf(
    Regex(
        """(?:今|いま|現在)[\s、]*(?:は|の)?\s*(?:(?:端末|スマホ|スマートフォン)(?:本体)?では?\s*)?""" +
            """(?:何時(?!間)|何分|何曜日|何月何日|何日|時刻|日時|日付|時間(?=$|[\s、。!?！？はをが]))""" +
            """|(?:端末|スマホ|スマートフォン)(?:本体)?の(?:現在の?)?\s*(?:時刻|日時|日付|時計|タイムゾーン)""" +
            """|^\s*(?:何時|何曜日|何月何日)(?:ですか|でしょうか|なの)?\s*[？?。]?\s*$""",
    ),
    Regex(
        """(?:今日|きょう|明日|あした|あす|明後日|あさって|昨日|きのう|一昨日|おととい|今朝|けさ|今晩|今夜|昨夜|今週|来週|先週|今月|来月|先月|今年|来年|去年)""" +
            """(?=$|[\s、。！!？?はがのをにへでとやも]|から|まで|より|中|付|時点|朝|昼|夜|度)""",
    ),
    Regex(
        """\b(?:what (?:time|date|day) is it|what(?:['’]s| is) (?:the )?(?:time|date)|(?:current(?: local)?|local) (?:time|date)""" +
            """|(?:phone|device)(?:['’]s)? (?:time|date|clock)|(?:time|date) on (?:my|this|the) (?:phone|device))\b""" +
            """(?!\s+(?:complexity|format|signature)\b)""",
        RegexOption.IGNORE_CASE,
    ),
    Regex(
        """\b(?:today|tomorrow|yesterday|tonight|this (?:morning|afternoon|evening)|last night|(?:this|last|next) (?:week|month|year))\b""",
        RegexOption.IGNORE_CASE,
    ),
)
