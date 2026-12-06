package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.db.entity.Message

internal const val DEVICE_MOTION_MODEL_NAME = "端末の加速度センサー"

/** Server/Codex sessions do not receive native skill turns. Supply a bounded, dated follow-up. */
internal fun promptWithDeviceMotionContext(prompt: String, history: List<Message>, chatId: Int, nowMs: Long = System.currentTimeMillis()): String {
    if (!Regex("傾き|揺れ|水平|センサー|測定|計測|この結果|その結果|今の結果|さっきの|先ほどの").containsMatchIn(prompt)) return prompt
    val latest = history.filter { it.chatId == chatId && !it.isSendbyMe && it.modelName == DEVICE_MOTION_MODEL_NAME }
        .maxByOrNull { it.messageID } ?: return prompt
    if (nowMs - latest.createdAtEpochMs !in 0..600_000 || !latest.message.contains("測定日時：")) return prompt
    return """$prompt

        |[LAMI端末の直近のセンサー測定記録]
        |以下はこの会話でAndroid側が取得した過去の測定記録です。PCのセンサー値や現在値ではありません。最新の状態が必要ならLAMIで再測定するよう案内してください。
        |${latest.message.take(2_000)}
        |[測定記録ここまで]
    """.trimMargin()
}
