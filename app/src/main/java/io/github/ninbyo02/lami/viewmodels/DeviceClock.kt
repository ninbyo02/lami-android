package io.github.ninbyo02.lami.viewmodels

import java.time.Clock
import java.time.ZonedDateTime

internal fun readDeviceClock(clock: Clock? = null): ZonedDateTime =
    ZonedDateTime.now(clock ?: Clock.systemDefaultZone()).withNano(0)
