package io.github.ninbyo02.lami.ui.screens.home

internal data class CountdownStatusResult(val outcome: ChatTimerOutcome, val lightingId: String? = null)

/** Read saved deadlines, never infer from chat text or send/reschedule a lighting command. */
internal fun countdownStatus(
    target: CountdownTarget,
    timers: ChatTimers?,
    lighting: ScheduledLightingOff?,
    nowMs: Long = System.currentTimeMillis(),
    lightingOperation: ScheduledLightingOperation? = null,
): CountdownStatusResult = runCatching {
    check(timers != null || lighting != null)
    if (target == CountdownTarget.TIMERS) checkNotNull(timers)
    if (target == CountdownTarget.LIGHTING) checkNotNull(lighting)
    val timerStatus = timers?.takeIf { target != CountdownTarget.LIGHTING }?.status(includeReminders = target == CountdownTarget.ALL)
    check(timerStatus?.success != false)
    val lightingRecords = lighting?.takeIf { target != CountdownTarget.TIMERS }?.records().orEmpty()
        .filter { lightingOperation == null || it.operation == lightingOperation }
    val activeLighting = lightingRecords.filter {
        it.status in listOf(ScheduledLightingOffStatus.SCHEDULED, ScheduledLightingOffStatus.SENDING)
    }.sortedBy { lighting!!.remaining(it) }
    val timerActive = timerStatus?.status == "計測中"
    val messages = buildList {
        if (timerActive) add(checkNotNull(timerStatus).message.replace('\n', ' '))
        for (record in activeLighting) {
            val left = checkNotNull(lighting).remaining(record)
            add(when {
                record.status == ScheduledLightingOffStatus.SENDING -> "「${record.deviceName}」の${record.operation.label}信号を送信中です。"
                left == 0L -> "「${record.deviceName}」の${record.operation.label}予約は予定時刻です。送信結果を確認中です。"
                else -> "「${record.deviceName}」の${record.operation.label}まで、残り${countdownRemainingLabel(left)}です。"
            })
        }
    }
    if (messages.isEmpty()) {
        val last = lightingRecords.firstOrNull().takeIf { target == CountdownTarget.LIGHTING }
        if (last != null) return@runCatching CountdownStatusResult(
            ChatTimerOutcome(true, "予約の状態", "「${last.deviceName}」の${last.operation.label}予約：${last.detail}"), last.id)
        val message = when (target) {
            CountdownTarget.ALL -> "動作中のタイマーや照明の予約はありません。"
            CountdownTarget.TIMERS -> "動作中のタイマーはありません。"
            CountdownTarget.LIGHTING -> "動作中の${lightingOperation?.label ?: "照明の"}予約はありません。"
        }
        return@runCatching CountdownStatusResult(ChatTimerOutcome(true, "動作中なし", message))
    }
    val lightingId = activeLighting.singleOrNull()?.id.takeIf { !timerActive }
    val timerId = timerStatus?.timerId.takeIf { activeLighting.isEmpty() }
    val message = messages.joinToString(" ") + "\n確認時刻：" + android.text.format.DateFormat.format("M/d HH:mm:ss", nowMs)
    CountdownStatusResult(ChatTimerOutcome(true, if (lightingId != null) "予約済み" else "計測中", message, timerId), lightingId)
}.getOrElse {
    CountdownStatusResult(ChatTimerOutcome(false, "確認できませんでした", "保存されたタイマーや照明予約の残り時間を確認できませんでした。"))
}
