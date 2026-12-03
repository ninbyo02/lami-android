package io.github.ninbyo02.remotest

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** Repeatedly reads the Local API while the user points the original remote at Remo. */
object RemoSignalReceiver {
    /**
     * Call off the main thread. A result is the latest buffered signal, not proof of a new press.
     *
     * Empty responses and a confirmed Remo GET 404 are treated as waiting. By default every other
     * failure retains its original diagnosis without retry. [retryTransientFailures] is only for
     * this GET receive operation: it also waits through transport failures and one narrowly
     * identified incomplete response and unusable carrier captures from Remo firmware. It never repairs JSON or a
     * waveform, and must not wrap a POST/send operation. A deadline ending with such a failure
     * throws the latest exception instead of reporting that no infrared signal arrived.
     *
     * The monotonic deadline is checked before and after each request,
     * and a signal that arrives after it is discarded. An in-flight [receive] call must enforce
     * its own network timeout; this function cannot forcibly cancel that blocking callback.
     * Cancellation throws [InterruptedException], including when [isCancelled] becomes true.
     * [onWaiting] runs on the calling thread, once before each attempt, with elapsed milliseconds.
     * [onRecoverableError] runs before the single bounded backoff, not after an expired deadline.
     */
    @Throws(InterruptedException::class)
    fun awaitSignal(
        receive: () -> RemoSignal?,
        timeoutMillis: Long = 20_000,
        intervalMillis: Long = 500,
        isCancelled: () -> Boolean = { false },
        onWaiting: (elapsedMillis: Long) -> Unit = {},
        nanoTime: () -> Long = System::nanoTime,
        sleep: (Long) -> Unit = Thread::sleep,
        retryTransientFailures: Boolean = false,
        onRecoverableError: (RemoException) -> Unit = {},
    ): RemoSignal? {
        require(timeoutMillis in 1..Long.MAX_VALUE / NANOS_PER_MILLISECOND) {
            "受信待ち時間は正のミリ秒で指定してください。"
        }
        require(intervalMillis > 0) { "受信の確認間隔は正のミリ秒で指定してください。" }
        val timeoutNanos = timeoutMillis * NANOS_PER_MILLISECOND
        val start = nanoTime()
        var lastRecoverableError: RemoException? = null

        fun elapsedNanos(): Long = (nanoTime() - start).coerceAtLeast(0)
        fun checkCancellation() {
            if (Thread.currentThread().isInterrupted || isCancelled()) {
                throw InterruptedException("Remo の受信待ちを中止しました。")
            }
        }
        fun exhausted(): RemoSignal? {
            lastRecoverableError?.let { throw it }
            return null
        }

        while (true) {
            checkCancellation()
            val elapsed = elapsedNanos()
            if (elapsed >= timeoutNanos) return exhausted()
            onWaiting(elapsed / NANOS_PER_MILLISECOND)
            checkCancellation()
            if (elapsedNanos() >= timeoutNanos) return exhausted()

            var recoveredFailure = false
            val signal = try {
                receive().also { lastRecoverableError = null }
            } catch (error: RemoException) {
                checkCancellation()
                when {
                    error.isConfirmedRemoReceive404() -> lastRecoverableError = null
                    retryTransientFailures && error.isTransientGetFailure() -> {
                        lastRecoverableError = error
                        recoveredFailure = true
                        if (elapsedNanos() < timeoutNanos) {
                            try { onRecoverableError(error) } finally { checkCancellation() }
                        }
                    }
                    else -> throw error
                }
                null
            }
            checkCancellation()
            val remainingNanos = timeoutNanos - elapsedNanos()
            if (remainingNanos <= 0) return exhausted()
            if (signal != null) return signal

            // Round the final partial millisecond up, then recheck the deadline before another GET.
            val remainingMillis = 1 + (remainingNanos - 1) / NANOS_PER_MILLISECOND
            val interval = if (recoveredFailure) minOf(intervalMillis, MAX_RECOVERY_INTERVAL_MS) else intervalMillis
            sleep(minOf(interval, remainingMillis))
        }
    }

    private fun RemoException.isConfirmedRemoReceive404(): Boolean =
        kind == RemoErrorKind.HTTP && httpStatus == 404 && response?.let {
            it.method == "GET" && it.statusCode == 404 && it.server.orEmpty().startsWith("Remo/")
        } == true

    private fun RemoException.isTransientGetFailure(): Boolean {
        if (kind == RemoErrorKind.CONNECTION || kind == RemoErrorKind.TIMEOUT)
            return response?.method?.let { it == "GET" } ?: true
        if (kind != RemoErrorKind.INVALID_RESPONSE || httpStatus != 200) return false
        return response?.let {
            it.method == "GET" && it.statusCode == 200 && it.server.orEmpty().startsWith("Remo/") &&
                it.contentType.orEmpty().substringBefore(';').trim().equals("application/json", ignoreCase = true) &&
                (it.body.trim() == INCOMPLETE_REMO_PREFIX || hasUnsupportedCarrierCapture(it.body))
        } == true
    }

    /** Retry this GET, never accept or adjust an unsupported carrier as a learned signal. */
    private fun RemoException.hasUnsupportedCarrierCapture(body: String): Boolean {
        val parseError = cause as? RemoSignalParseException ?: return false
        if (parseError.kind != RemoSignalParseError.INVALID_FIELD || parseError.field != "freq") return false
        return runCatching {
            val tokenizer = JSONTokener(body)
            val root = tokenizer.nextValue() as? JSONObject ?: return false
            if (tokenizer.nextClean() != '\u0000' || root.keys().asSequence().toSet() != setOf("format", "freq", "data") ||
                root.opt("format") != "us") return false
            val freq = root.opt("freq")
            if (freq !is Int && freq !is Long) return false
            val value = (freq as Number).toLong()
            if (value !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() || value in 30L..80L) return false
            val data = root.opt("data") as? JSONArray ?: return false
            data.length() > 0 && (0 until data.length()).all { index ->
                val item = data.get(index)
                (item is Int || item is Long) && (item as Number).toLong() in 0L..Int.MAX_VALUE.toLong()
            }
        }.getOrDefault(false)
    }

    private const val NANOS_PER_MILLISECOND = 1_000_000L
    private const val MAX_RECOVERY_INTERVAL_MS = 500L
    // Only this observed empty-array prefix is retried. Any pulse value or other malformed body
    // remains a parsing error; no missing value, bracket, or signal is synthesized.
    private const val INCOMPLETE_REMO_PREFIX = "{\"format\":\"us\",\"freq\":38,\"data\":["
}
